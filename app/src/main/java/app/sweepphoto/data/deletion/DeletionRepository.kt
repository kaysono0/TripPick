package app.sweepphoto.data.deletion

import androidx.room.withTransaction
import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.DeletionBatchEntity
import app.sweepphoto.data.db.DeletionBatchOrigin
import app.sweepphoto.data.db.DeletionBatchState
import app.sweepphoto.data.db.DeletionItemEntity
import app.sweepphoto.data.db.DeletionItemState
import app.sweepphoto.data.db.FormatSafety
import app.sweepphoto.data.db.MediaItemEntity
import app.sweepphoto.data.db.PendingDeletionRow
import app.sweepphoto.data.db.PhotoDecision
import app.sweepphoto.data.db.PhotoDecisionEntity
import app.sweepphoto.data.db.SweepPhotoDatabase
import app.sweepphoto.data.workspace.PermissionStateProvider
import app.sweepphoto.media.DetectedImageFormat
import app.sweepphoto.media.FormatInspection
import app.sweepphoto.media.MediaPermissionState
import kotlinx.coroutines.CancellationException
import java.util.UUID

/** Bounded head+tail format inspection used by the deletion gate; production wraps FormatInspector. */
fun interface FormatInspectionSource {
    suspend fun inspect(uri: String): FormatInspection
}

/**
 * Room-backed D6 deletion coordinator core (D6_HANDOFF §3/§5 + §7.1 Review amendments).
 *
 * Safety rules encoded here:
 * - `prepare` re-inspects head+tail for every item and aborts the whole selection when anything is
 *   protected, not PENDING, unavailable, source-changed/stale or locked; nothing is written.
 * - only `SYSTEM_PENDING`/`RECONCILING` batches lock decisions; a `PREPARED` plan is superseded by a
 *   new prepare or invalidated by a restore, and startup recovery cancels stale PREPARED plans.
 * - `markSystemPending` re-validates the batch/items/permission/source and reports ok/error; the UI
 *   may only launch the system delete request when it is ok.
 * - `reconcile(approved=true)` only runs from SYSTEM_PENDING/RECONCILING (persisted RECONCILING
 *   first), requires FULL permission + a known volume + a successful absent query for DELETED, and
 *   never claims a lost callback as deleted.
 */
internal class DeletionRepository(
    private val database: SweepPhotoDatabase,
    private val permissionState: PermissionStateProvider,
    private val formatInspector: FormatInspectionSource,
    private val presenceChecker: MediaPresenceChecker,
    private val clock: () -> Long = System::currentTimeMillis,
    private val batchIdGenerator: () -> String = { "batch-" + UUID.randomUUID() }
) {

    private val deletionDao = database.deletionDao()
    private val decisionDao = database.photoDecisionDao()
    private val mediaItemDao = database.mediaItemDao()

    // ---------------------------------------------------------------- queries

    suspend fun loadPending(): PendingDeletionPage {
        val rows = deletionDao.pendingRows(PhotoDecision.PENDING)
        val items = rows.map { row ->
            val currentRevision = sourceRevisionOf(row)
            val inspection = formatInspector.inspect(row.uri)
            val available = row.availability == Availability.AVAILABLE
            // ADR-0010/M1: a staged item whose photo changed after staging (frozen decision
            // sourceRevision != current) must not stay deletable/selected across refreshes, or the
            // page loops on prepareSelection's SourceChanged. Restore stays available.
            val sourceStale = row.decisionSourceRevision != null &&
                row.decisionSourceRevision != currentRevision
            val deletable = inspection.isSafeForDeletion && available && !sourceStale
            PendingDeletionItem(
                volumeName = row.volumeName,
                mediaId = row.mediaId,
                uri = row.uri,
                dateKey = row.dateKey,
                sizeBytes = row.sizeBytes,
                sourceRevision = currentRevision,
                formatSafety = inspection.formatSafety,
                deletable = deletable,
                protectionReason = if (deletable) {
                    null
                } else {
                    when {
                        !available -> "原件当前不可访问"
                        sourceStale -> "照片已变化，请刷新"
                        else -> protectionReason(inspection)
                    }
                },
                restorable = available
            )
        }
        return PendingDeletionPage(
            items = items,
            totalBytes = items.sumOf { it.sizeBytes },
            activeBatch = activeBatch()
        )
    }

    /** §7.1 M5: only locking batches are exposed as an active batch. */
    suspend fun activeBatch(): ActiveDeletionBatch? {
        val batch = deletionDao.batchesInStates(LOCKING_STATES).firstOrNull() ?: return null
        return ActiveDeletionBatch(
            batchId = batch.batchId,
            state = batch.state,
            targetCount = batch.totalCount,
            message = messageFor(batch.state)
        )
    }

    // ---------------------------------------------------------------- restore

    suspend fun restore(keys: List<MediaKey>): RestoreResult {
        val distinct = keys.distinctBy { it.mediaKey }
        if (distinct.isEmpty()) return RestoreResult(0, DeletionError.NoSelection)
        val permissionLost = permissionState.current() == MediaPermissionState.NONE
        if (permissionLost) return RestoreResult(0, DeletionError.PermissionLost)
        return database.withTransaction {
            val facts = readFacts(distinct)
            when (
                val evaluation = DeletionPlanner.evaluateRestore(
                    keys = distinct,
                    factsByKey = facts,
                    lockedKeys = lockedKeys(),
                    permissionLost = permissionLost
                )
            ) {
                is DeletionPlanner.RestoreEvaluation.Blocked ->
                    RestoreResult(0, evaluation.error)

                is DeletionPlanner.RestoreEvaluation.Ready -> {
                    // An unstarted plan covering these items becomes invalid: restore wins.
                    cancelPreparedBatchesCovering(distinct.mapTo(HashSet()) { it.mediaKey })
                    val now = clock()
                    val writes = evaluation.items.map { fact ->
                        PhotoDecisionEntity(
                            volumeName = fact.volumeName,
                            mediaId = fact.mediaId,
                            sourceRevision = fact.sourceRevision,
                            decision = PhotoDecision.KEEP,
                            decidedAtMs = now,
                            decisionRevision = fact.decisionRevision + 1,
                            originGroupId = fact.originGroupId
                        )
                    }
                    decisionDao.upsertAll(writes)
                    RestoreResult(writes.size)
                }
            }
        }
    }

    // ---------------------------------------------------------------- ADR-0010 staged deletion

    /**
     * ADR-0010: move the current workspace selection into the pending list. Writes/updates
     * `photo_decisions` to PENDING with the current sourceRevision and decisionRevision+1; never
     * writes a deletion batch, never moves/deletes an original. All-or-nothing: any protected,
     * unavailable, changed or locked photo aborts with 0 writes.
     */
    suspend fun stageSelection(keys: List<MediaKey>): StageResult {
        val distinct = keys.distinctBy { it.mediaKey }
        if (distinct.isEmpty()) return StageResult(0, DeletionError.NoSelection)
        if (distinct.size > DeletionPlanner.MAX_BATCH_SIZE) {
            return StageResult(0, DeletionError.TooMany(distinct.size))
        }
        if (permissionState.current() != MediaPermissionState.FULL) {
            return StageResult(0, DeletionError.PermissionLost)
        }
        if (deletionDao.batchesInStates(LOCKING_STATES).isNotEmpty()) {
            return StageResult(0, DeletionError.AlreadyInProgress)
        }

        // Same protection gate as the deletion plan: bounded header inspection outside the
        // transaction, then a full re-validation inside it.
        val headerSafety = HashMap<String, FormatSafety>(distinct.size)
        val inspectedRevision = HashMap<String, String>(distinct.size)
        val initialFacts = readFacts(distinct)
        val initialFactsWithHeaders = HashMap<String, PendingItemFacts>(initialFacts.size)
        for ((key, fact) in initialFacts) {
            val inspection = formatInspector.inspect(fact.uri)
            headerSafety[key] = inspection.formatSafety
            inspectedRevision[key] = fact.sourceRevision
            initialFactsWithHeaders[key] = fact.copy(headerFormatSafety = inspection.formatSafety)
        }
        when (
            val evaluation = DeletionPlanner.evaluatePrepareSelection(
                distinct, initialFactsWithHeaders, lockedKeys(), permissionLost = false,
                allowStaleStagedRefresh = true
            )
        ) {
            is DeletionPlanner.PrepareEvaluation.Blocked -> return StageResult(0, evaluation.error)
            is DeletionPlanner.PrepareEvaluation.Ready -> Unit
        }

        return database.withTransaction {
            if (deletionDao.batchesInStates(LOCKING_STATES).isNotEmpty()) {
                return@withTransaction StageResult(0, DeletionError.AlreadyInProgress)
            }
            val factsNow = readFacts(distinct, headerSafety)
            val permissionLost = permissionState.current() != MediaPermissionState.FULL
            when (
                val evaluation = DeletionPlanner.evaluatePrepareSelection(
                    distinct, factsNow, lockedKeys(), permissionLost,
                    allowStaleStagedRefresh = true
                )
            ) {
                is DeletionPlanner.PrepareEvaluation.Blocked ->
                    StageResult(0, evaluation.error)

                is DeletionPlanner.PrepareEvaluation.Ready -> {
                    val stale = evaluation.items.filter { inspectedRevision[it.mediaKey] != it.sourceRevision }
                    if (stale.isNotEmpty()) {
                        StageResult(0, DeletionError.SourceChanged(stale.map { it.mediaKey }))
                    } else {
                        val now = clock()
                        val writes = evaluation.items.map { fact ->
                            val existing = decisionDao.find(fact.volumeName, fact.mediaId)
                            PhotoDecisionEntity(
                                volumeName = fact.volumeName,
                                mediaId = fact.mediaId,
                                sourceRevision = fact.sourceRevision,
                                decision = PhotoDecision.PENDING,
                                decidedAtMs = now,
                                decisionRevision = (existing?.decisionRevision ?: 0) + 1,
                                originGroupId = existing?.originGroupId
                            )
                        }
                        decisionDao.upsertAll(writes)
                        StageResult(writes.size)
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- ADR-0010 pending cleanup

    /**
     * ADR-0010: convert inert PENDING entries (media row missing or no longer AVAILABLE) back to KEEP
     * with decisionRevision+1, so they stop being undeletable/unrestorable pending items and the
     * pending count clears. Available PENDING entries and items covered by an active deletion batch
     * are untouched; no original file or media availability row is changed.
     */
    suspend fun cleanupUnavailablePending(): CleanupResult {
        return try {
            database.withTransaction {
                val pending = decisionDao.allPending()
                if (pending.isEmpty()) return@withTransaction CleanupResult(0)
                val mediaIds = pending.map { it.mediaId }.distinct()
                val mediaByKey = mediaIds.chunked(SQL_CHUNK)
                    .flatMap { mediaItemDao.photosByMediaIdsIncludingMissing(it) }
                    .associateBy { mediaKeyOf(it.volumeName, it.mediaId) }
                val unavailable = PendingCleanupRules.selectUnavailable(pending, mediaByKey, lockedKeys())
                if (unavailable.isEmpty()) {
                    CleanupResult(0)
                } else {
                    val now = clock()
                    decisionDao.upsertAll(
                        unavailable.map { stale ->
                            stale.copy(
                                decision = PhotoDecision.KEEP,
                                decidedAtMs = now,
                                decisionRevision = stale.decisionRevision + 1
                            )
                        }
                    )
                    CleanupResult(unavailable.size)
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            CleanupResult(0, DeletionError.Unexpected(error.message ?: "清理失效待删除项失败"))
        }
    }

    // ---------------------------------------------------------------- prepare

    /** Legacy D6 path: prepare from existing PENDING decisions (upgrade/leftover recovery only). */
    suspend fun prepare(keys: List<MediaKey>): DeletionPlan =
        prepareBatch(
            keys = keys,
            origin = DeletionBatchOrigin.LEGACY_PENDING
        ) { distinct, facts, lockedKeys, permissionLost ->
            DeletionPlanner.evaluatePrepare(distinct, facts, lockedKeys, permissionLost)
        }

    /**
     * ADR-0009 delete-first path: build a PREPARED batch directly from the current selection.
     * It does not require or write `photo_decisions`; the D6 markSystemPending/reconcile/recover
     * state machine continues from here.
     */
    suspend fun prepareSelection(
        keys: List<MediaKey>,
        expectedSourceRevisions: Map<MediaKey, String>
    ): DeletionPlan =
        prepareBatch(
            keys = keys,
            expectedSourceRevisions = expectedSourceRevisions,
            origin = DeletionBatchOrigin.SELECTION
        ) { distinct, facts, lockedKeys, permissionLost ->
            DeletionPlanner.evaluatePrepareSelection(distinct, facts, lockedKeys, permissionLost)
        }

    /**
     * Shared two-phase prepare: content/header inspection outside the DB transaction, then a full
     * re-validation inside it so a restore/edit/source change during IO cannot slip into the batch.
     * All-or-nothing: any problem returns an error plan and writes nothing.
     */
    private suspend fun prepareBatch(
        keys: List<MediaKey>,
        expectedSourceRevisions: Map<MediaKey, String> = emptyMap(),
        origin: DeletionBatchOrigin,
        evaluate: (
            distinct: List<MediaKey>,
            facts: Map<String, PendingItemFacts>,
            lockedKeys: Set<String>,
            permissionLost: Boolean
        ) -> DeletionPlanner.PrepareEvaluation
    ): DeletionPlan {
        val distinct = keys.distinctBy { it.mediaKey }
        if (distinct.isEmpty()) return emptyPlan(DeletionError.NoSelection)
        if (distinct.size > DeletionPlanner.MAX_BATCH_SIZE) {
            return emptyPlan(DeletionError.TooMany(distinct.size))
        }
        // §7.1 B2/Major-4: deletion needs the complete photo permission; PARTIAL is not enough.
        if (permissionState.current() != MediaPermissionState.FULL) {
            return emptyPlan(DeletionError.PermissionLost)
        }
        // §7.1 M6: one active deletion batch at a time (PREPARED may be superseded).
        if (deletionDao.batchesInStates(LOCKING_STATES).isNotEmpty()) {
            return emptyPlan(DeletionError.AlreadyInProgress)
        }

        // Header inspection is content IO, deliberately outside the DB transaction; every eligible
        // item is re-read inside the transaction below and the inspection is discarded if its
        // sourceRevision changed in between.
        val headerSafety = HashMap<String, FormatSafety>(distinct.size)
        val inspectedRevision = HashMap<String, String>(distinct.size)
        val initialFacts = readFacts(distinct)
        // ADR-0009: the reviewed sourceRevision snapshot is the delete baseline. A changed/missing
        // photo aborts the whole batch before any header IO or write.
        val snapshotMismatch = DeletionPlanner.sourceRevisionMismatches(
            distinct, initialFacts, expectedSourceRevisions
        )
        if (snapshotMismatch.isNotEmpty()) {
            return emptyPlan(DeletionError.SourceChanged(snapshotMismatch))
        }
        val initialFactsWithHeaders = HashMap<String, PendingItemFacts>(initialFacts.size)
        for ((key, fact) in initialFacts) {
            val inspection = formatInspector.inspect(fact.uri)
            headerSafety[key] = inspection.formatSafety
            inspectedRevision[key] = fact.sourceRevision
            initialFactsWithHeaders[key] = fact.copy(headerFormatSafety = inspection.formatSafety)
        }
        when (val evaluation = evaluate(distinct, initialFactsWithHeaders, lockedKeys(), false)) {
            is DeletionPlanner.PrepareEvaluation.Blocked -> return emptyPlan(evaluation.error)
            is DeletionPlanner.PrepareEvaluation.Ready -> Unit
        }

        val batchId = batchIdGenerator()
        data class Prepared(val error: DeletionError?, val items: List<PendingItemFacts>)

        val result: Prepared = database.withTransaction {
            if (deletionDao.batchesInStates(LOCKING_STATES).isNotEmpty()) {
                return@withTransaction Prepared(DeletionError.AlreadyInProgress, emptyList())
            }
            val factsNow = readFacts(distinct, headerSafety)
            val snapshotMismatchNow = DeletionPlanner.sourceRevisionMismatches(
                distinct, factsNow, expectedSourceRevisions
            )
            if (snapshotMismatchNow.isNotEmpty()) {
                return@withTransaction Prepared(DeletionError.SourceChanged(snapshotMismatchNow), emptyList())
            }
            val permissionAtWrite = permissionState.current()
            when (
                val evaluation = evaluate(
                    distinct,
                    factsNow,
                    lockedKeys(),
                    permissionAtWrite != MediaPermissionState.FULL
                )
            ) {
                is DeletionPlanner.PrepareEvaluation.Blocked ->
                    Prepared(evaluation.error, emptyList())

                is DeletionPlanner.PrepareEvaluation.Ready -> {
                    val stale = evaluation.items.filter { inspectedRevision[it.mediaKey] != it.sourceRevision }
                    if (stale.isNotEmpty()) {
                        Prepared(DeletionError.SourceChanged(stale.map { it.mediaKey }), emptyList())
                    } else {
                        persistPreparedBatch(batchId, evaluation.items, permissionAtWrite.ordinal, origin)
                        Prepared(null, evaluation.items)
                    }
                }
            }
        }
        if (result.error != null) return emptyPlan(result.error)
        val planItems = result.items.map { it.toPendingDeletionItem() }
        return DeletionPlan(
            batchId = batchId,
            items = planItems,
            totalBytes = planItems.sumOf { it.sizeBytes },
            excludedCount = 0
        )
    }

    /** Shared batch write: an unstarted older plan is superseded so only one PREPARED plan exists. */
    private suspend fun persistPreparedBatch(
        batchId: String,
        items: List<PendingItemFacts>,
        permissionEpoch: Int,
        origin: DeletionBatchOrigin
    ) {
        supersedePreparedBatches()
        val now = clock()
        deletionDao.upsertBatch(
            DeletionBatchEntity(
                batchId = batchId,
                state = DeletionBatchState.PREPARED,
                origin = origin,
                createdAtMs = now,
                updatedAtMs = now,
                permissionEpoch = permissionEpoch,
                totalCount = items.size,
                deletedCount = 0,
                remainedCount = 0,
                unverifiedCount = 0,
                cancelled = false
            )
        )
        deletionDao.upsertItems(
            items.map { fact ->
                DeletionItemEntity(
                    batchId = batchId,
                    volumeName = fact.volumeName,
                    mediaId = fact.mediaId,
                    uri = fact.uri,
                    sourceRevision = fact.sourceRevision,
                    state = DeletionItemState.PREPARED,
                    resultAtMs = null,
                    error = null
                )
            }
        )
    }

    // ---------------------------------------------------------------- ADR-0009 selection review

    /**
     * ADR-0009: read-only S15 review of the current workspace selection. Unlike [loadPending] it
     * does not require (or create) PENDING decisions and writes nothing. Items are returned in the
     * requested order; photos that became unavailable/other-format stay in the list as
     * non-deletable so the review is honest about what the user selected.
     */
    suspend fun reviewSelection(mediaKeys: List<MediaKey>): SelectionReview {
        val distinct = mediaKeys.distinctBy { it.mediaKey }
        val mediaIds = distinct.map { it.mediaId }
        val rows = if (mediaIds.isEmpty()) {
            emptyList()
        } else {
            mediaIds.chunked(SQL_CHUNK)
                .flatMap { mediaItemDao.photosByMediaIdsIncludingMissing(it) }
        }
        val rowsByKey = rows.associateBy { mediaKeyOf(it.volumeName, it.mediaId) }
        val items = distinct.mapNotNull { key ->
            val row = rowsByKey[key.mediaKey] ?: return@mapNotNull null
            val inspection = formatInspector.inspect(row.uri)
            val available = row.availability == Availability.AVAILABLE
            val deletable = available && inspection.isSafeForDeletion
            PendingDeletionItem(
                volumeName = row.volumeName,
                mediaId = row.mediaId,
                uri = row.uri,
                dateKey = row.dateKey,
                sizeBytes = row.sizeBytes,
                sourceRevision = sourceRevisionOf(row),
                formatSafety = inspection.formatSafety,
                deletable = deletable,
                protectionReason = when {
                    deletable -> null
                    !available -> "原件当前不可访问"
                    else -> protectionReason(inspection)
                },
                restorable = available
            )
        }
        return SelectionReview(
            items = items,
            totalBytes = items.sumOf { it.sizeBytes },
            activeBatch = activeBatch()
        )
    }

    /**
     * §7.1 B3: persist SYSTEM_PENDING only after re-validating that the prepared batch is still the
     * one the UI is about to hand to the system, its items are still PENDING/unchanged and the
     * permission state has not changed. Failures cancel the unstarted plan and report an error.
     */
    suspend fun markSystemPending(batchId: String): MarkPendingResult = database.withTransaction {
        val batch = deletionDao.batch(batchId)
            ?: return@withTransaction MarkPendingResult(
                ok = false,
                batchId = batchId,
                error = DeletionError.Unsupported("删除批次不存在")
            )
        if (batch.state in LOCKING_STATES) {
            // Another batch already owns the deletion lock; this one must not start.
            return@withTransaction MarkPendingResult(
                ok = false,
                batchId = batchId,
                error = DeletionError.AlreadyInProgress
            )
        }
        if (batch.state != DeletionBatchState.PREPARED) {
            return@withTransaction MarkPendingResult(
                ok = false,
                batchId = batchId,
                error = DeletionError.Unsupported("删除批次状态已变化，请重新选择")
            )
        }
        if (deletionDao.batchesInStates(LOCKING_STATES).any { it.batchId != batchId }) {
            return@withTransaction MarkPendingResult(
                ok = false,
                batchId = batchId,
                error = DeletionError.AlreadyInProgress
            )
        }
        val items = deletionDao.items(batchId)
        if (items.isEmpty() || items.any { it.state != DeletionItemState.PREPARED }) {
            cancelPreparedBatchLocked(batch)
            return@withTransaction MarkPendingResult(
                ok = false,
                batchId = batchId,
                error = DeletionError.Unsupported("删除计划已失效，请重新选择")
            )
        }
        val permissionNow = permissionState.current()
        // §7.1 B2/Major-4: never start a system delete request without the complete permission.
        if (permissionNow != MediaPermissionState.FULL ||
            permissionNow.ordinal != batch.permissionEpoch
        ) {
            cancelPreparedBatchLocked(batch)
            return@withTransaction MarkPendingResult(false, batchId, DeletionError.PermissionLost)
        }
        val facts = readFacts(items.map { MediaKey(it.volumeName, it.mediaId) })
        val invalid = when (batch.origin) {
            // D6 legacy batches were prepared from PENDING decisions: those facts must still hold.
            DeletionBatchOrigin.LEGACY_PENDING -> items.filter { item ->
                val fact = facts[item.mediaKey]
                fact == null ||
                    !fact.isPending ||
                    !fact.isAvailable ||
                    fact.isSourceRevisionStale ||
                    fact.sourceRevision != item.sourceRevision
            }

            // ADR-0009 delete-first batches are built from a transient selection and never required
            // (nor write) a PENDING decision. Old KEEP/PENDING decisions on selected photos are
            // allowed; reconcile clears them only when the deletion is verified. Current media must
            // still be AVAILABLE and unchanged since the batch snapshot.
            DeletionBatchOrigin.SELECTION -> items.filter { item ->
                val fact = facts[item.mediaKey]
                fact == null ||
                    !fact.isAvailable ||
                    fact.sourceRevision != item.sourceRevision
            }
        }
        if (invalid.isNotEmpty()) {
            cancelPreparedBatchLocked(batch)
            return@withTransaction MarkPendingResult(
                ok = false,
                batchId = batchId,
                error = DeletionError.SourceChanged(invalid.map { it.mediaKey })
            )
        }
        val now = clock()
        deletionDao.upsertBatch(batch.copy(state = DeletionBatchState.SYSTEM_PENDING, updatedAtMs = now))
        deletionDao.upsertItems(items.map { it.copy(state = DeletionItemState.SYSTEM_PENDING) })
        MarkPendingResult(ok = true, batchId = batchId)
    }

    // ---------------------------------------------------------------- reconcile / recovery

    suspend fun reconcile(batchId: String, approved: Boolean): ReconcileResult =
        reconcileInternal(batchId, approved = approved, callbackReceived = true)

    /** §7.1 M5/M7: cancel stale PREPARED plans, then verify interrupted batches without re-asking. */
    suspend fun recoverInterrupted(): ReconcileResult? {
        for (batch in deletionDao.batchesInStates(listOf(DeletionBatchState.PREPARED))) {
            cancelPreparedBatchLocked(batch)
        }
        val batches = deletionDao.batchesInStates(LOCKING_STATES)
        if (batches.isEmpty()) return null
        var deleted = 0
        var remained = 0
        var unverified = 0
        for (batch in batches) {
            val result = reconcileInternal(batch.batchId, approved = true, callbackReceived = false)
            deleted += result.deleted
            remained += result.remained
            unverified += result.unverified
        }
        return ReconcileResult(
            deleted = deleted,
            remained = remained,
            unverified = unverified,
            cancelled = false,
            message = "上次删除未完成，已逐项核对；无法核实的照片仍保留待删除"
        )
    }

    suspend fun cancelPrepared(batchId: String) = database.withTransaction {
        val batch = deletionDao.batch(batchId) ?: return@withTransaction
        if (batch.state == DeletionBatchState.PREPARED) cancelPreparedBatchLocked(batch)
    }

    private suspend fun reconcileInternal(
        batchId: String,
        approved: Boolean,
        callbackReceived: Boolean
    ): ReconcileResult {
        val batch = deletionDao.batch(batchId)
            ?: return ReconcileResult(
                deleted = 0,
                remained = 0,
                unverified = 0,
                cancelled = false,
                message = "删除批次不存在",
                error = DeletionError.Unsupported("删除批次不存在")
            )
        if (batch.state in TERMINAL_STATES) return summaryOf(batch)
        if (!approved) return cancelBatch(batch)
        if (batch.state !in LOCKING_STATES) {
            // §7.1 B2: a PREPARED batch was never handed to the system; refuse and write nothing.
            return ReconcileResult(
                deleted = 0,
                remained = 0,
                unverified = 0,
                cancelled = false,
                message = "删除批次尚未进入系统确认，已忽略",
                error = DeletionError.Unsupported("批次未处于 SYSTEM_PENDING/RECONCILING")
            )
        }

        // §7.1 M7: persist the verifying state before the (slow) per-item checks so a crash during
        // reconciliation is visible to recovery instead of looking like an unstarted plan.
        database.withTransaction {
            deletionDao.upsertBatch(
                batch.copy(state = DeletionBatchState.RECONCILING, updatedAtMs = clock())
            )
        }

        val items = deletionDao.items(batchId)
        val permissionNow = permissionState.current()
        val permissionLost = permissionNow != MediaPermissionState.FULL ||
            permissionNow.ordinal != batch.permissionEpoch

        // One batched presence lookup: the Android checker resolves permission + external volumes
        // once for the whole reconcile instead of once per item.
        val presences = if (permissionLost) {
            emptyList()
        } else {
            presenceChecker.checkAll(items.map { it.uri })
        }
        val outcomes = items.mapIndexed { index, item ->
            item to when {
                permissionLost -> DeletionItemState.UNVERIFIED
                else -> when (presences[index]) {
                    MediaPresence.PRESENT -> DeletionItemState.REMAINED
                    MediaPresence.MISSING -> if (callbackReceived) {
                        DeletionItemState.DELETED
                    } else {
                        // Callback lost (process death): "missing now" is not proof this app deleted it.
                        DeletionItemState.UNVERIFIED
                    }

                    MediaPresence.UNVERIFIABLE -> DeletionItemState.UNVERIFIED
                }
            }
        }

        return database.withTransaction {
            val now = clock()
            val unverifiedReason = when {
                permissionLost -> "照片访问权限已变更或并非完整授权"
                callbackReceived -> "无法核实照片是否已删除"
                else -> "上次删除回调丢失，无法核实是否由本应用删除"
            }
            deletionDao.upsertItems(
                outcomes.map { (item, state) ->
                    item.copy(
                        state = state,
                        resultAtMs = now,
                        error = if (state == DeletionItemState.UNVERIFIED) unverifiedReason else null
                    )
                }
            )
            val deleted = outcomes.count { it.second == DeletionItemState.DELETED }
            val remained = outcomes.count { it.second == DeletionItemState.REMAINED }
            val unverified = outcomes.count { it.second == DeletionItemState.UNVERIFIED }
            // ADR-0009: a verified deletion clears any legacy decision for the photo (old D5 KEEP or
            // PENDING) — it no longer exists, so no in-app keep/pending fact may survive. The deletion
            // log keeps the audit trail; cancel/partial/unverified paths never write a decision.
            outcomes.filter { it.second == DeletionItemState.DELETED }.forEach { (item, _) ->
                decisionDao.delete(item.volumeName, item.mediaId)
                // §7.1 M2: verified-missing fact; the D5 group/pending assembly drops the photo so a
                // stale cache cannot re-introduce it. A later full rescan reconciles the row.
                mediaItemDao.updateAvailability(
                    volumeName = item.volumeName,
                    mediaId = item.mediaId,
                    availability = Availability.MISSING,
                    indexedAtMs = now
                )
            }
            val finalState = when {
                deleted == batch.totalCount -> DeletionBatchState.COMPLETED
                deleted == 0 -> DeletionBatchState.UNVERIFIED
                else -> DeletionBatchState.PARTIAL
            }
            deletionDao.upsertBatch(
                batch.copy(
                    state = finalState,
                    updatedAtMs = now,
                    deletedCount = deleted,
                    remainedCount = remained,
                    unverifiedCount = unverified,
                    cancelled = false
                )
            )
            ReconcileResult(
                deleted = deleted,
                remained = remained,
                unverified = unverified,
                cancelled = false,
                message = reconcileMessage(deleted, remained, unverified, permissionLost)
            )
        }
    }

    // ---------------------------------------------------------------- helpers

    private suspend fun lockedKeys(): Set<String> =
        deletionDao.lockedItems(LOCKING_STATES).mapTo(HashSet()) { it.mediaKey }

    private suspend fun supersedePreparedBatches() {
        deletionDao.batchesInStates(listOf(DeletionBatchState.PREPARED)).forEach { batch ->
            cancelPreparedBatchLocked(batch)
        }
    }

    private suspend fun cancelPreparedBatchesCovering(keys: Set<String>) {
        for (batch in deletionDao.batchesInStates(listOf(DeletionBatchState.PREPARED))) {
            val covered = deletionDao.items(batch.batchId).any { it.mediaKey in keys }
            if (covered) cancelPreparedBatchLocked(batch)
        }
    }

    private suspend fun cancelPreparedBatchLocked(batch: DeletionBatchEntity) {
        val now = clock()
        deletionDao.upsertItems(
            deletionDao.items(batch.batchId).map {
                it.copy(state = DeletionItemState.CANCELLED, resultAtMs = now)
            }
        )
        deletionDao.upsertBatch(batch.copy(state = DeletionBatchState.CANCELLED, updatedAtMs = now, cancelled = true))
    }

    private suspend fun cancelBatch(batch: DeletionBatchEntity): ReconcileResult = database.withTransaction {
        val now = clock()
        deletionDao.upsertItems(
            deletionDao.items(batch.batchId).map {
                it.copy(state = DeletionItemState.CANCELLED, resultAtMs = now)
            }
        )
        deletionDao.upsertBatch(batch.copy(state = DeletionBatchState.CANCELLED, updatedAtMs = now, cancelled = true))
        ReconcileResult(
            deleted = 0,
            remained = 0,
            unverified = 0,
            cancelled = true,
            message = "已取消，照片仍在待删除中"
        )
    }

    private fun summaryOf(batch: DeletionBatchEntity) = ReconcileResult(
        deleted = batch.deletedCount,
        remained = batch.remainedCount,
        unverified = batch.unverifiedCount,
        cancelled = batch.cancelled || batch.state == DeletionBatchState.CANCELLED,
        message = null
    )

    /**
     * Loads PENDING decisions plus their indexed media facts for the given keys. Header safety is
     * only set when already inspected.
     */
    private suspend fun readFacts(
        keys: List<MediaKey>,
        headerSafety: Map<String, FormatSafety> = emptyMap()
    ): Map<String, PendingItemFacts> {
        val mediaIds = keys.map { it.mediaId }.distinct()
        if (mediaIds.isEmpty()) return emptyMap()
        val items = mediaIds.chunked(SQL_CHUNK)
            .flatMap { mediaItemDao.photosByMediaIds(it) }
            .associateBy { mediaKeyOf(it.volumeName, it.mediaId) }
        val decisions = mediaIds.chunked(SQL_CHUNK)
            .flatMap { decisionDao.forMediaIds(it) }
            .associateBy { mediaKeyOf(it.volumeName, it.mediaId) }
        return keys.mapNotNull { key ->
            val item = items[key.mediaKey] ?: return@mapNotNull null
            val decision = decisions[key.mediaKey]
            key.mediaKey to PendingItemFacts(
                volumeName = item.volumeName,
                mediaId = item.mediaId,
                uri = item.uri,
                dateKey = item.dateKey,
                sizeBytes = item.sizeBytes,
                sourceRevision = sourceRevisionOf(item),
                decisionSourceRevision = decision?.sourceRevision,
                availability = item.availability,
                decision = decision?.decision ?: PhotoDecision.NONE,
                decisionRevision = decision?.decisionRevision ?: 0,
                originGroupId = decision?.originGroupId,
                headerFormatSafety = headerSafety[key.mediaKey] ?: FormatSafety.UNKNOWN
            )
        }.toMap()
    }

    private fun PendingItemFacts.toPendingDeletionItem() = PendingDeletionItem(
        volumeName = volumeName,
        mediaId = mediaId,
        uri = uri,
        dateKey = dateKey,
        sizeBytes = sizeBytes,
        sourceRevision = sourceRevision,
        formatSafety = headerFormatSafety,
        deletable = headerFormatSafety == FormatSafety.STATIC_VERIFIED,
        protectionReason = null
    )

    private fun emptyPlan(error: DeletionError) = DeletionPlan(
        batchId = "",
        items = emptyList(),
        totalBytes = 0,
        excludedCount = 0,
        error = error
    )

    private fun messageFor(state: DeletionBatchState): String? = when (state) {
        DeletionBatchState.SYSTEM_PENDING,
        DeletionBatchState.RECONCILING -> "删除处理中，核对后可修改"

        else -> null
    }

    private fun protectionReason(inspection: FormatInspection): String? = when (inspection.format) {
        DetectedImageFormat.MOTION_JPEG -> "动态照片，暂不参与清理"
        DetectedImageFormat.COMPOUND_JPEG -> "复合/动态图片，暂不参与清理"
        DetectedImageFormat.ANIMATED_PNG -> "动态图片，暂不参与清理"
        DetectedImageFormat.HEIF,
        DetectedImageFormat.AVIF -> "未验证的图片格式，暂不参与清理"

        DetectedImageFormat.WEBP,
        DetectedImageFormat.GIF,
        DetectedImageFormat.BMP,
        DetectedImageFormat.RAW -> "特殊格式，暂不参与清理"

        DetectedImageFormat.UNKNOWN -> "无法确认格式，暂不参与清理"
        DetectedImageFormat.STATIC_JPEG,
        DetectedImageFormat.STATIC_JPEG_TRAILER,
        DetectedImageFormat.STATIC_PNG -> null
    }

    private fun reconcileMessage(
        deleted: Int,
        remained: Int,
        unverified: Int,
        permissionLost: Boolean
    ): String = buildString {
        if (permissionLost) {
            append("照片访问权限已变更，无法核实是否删除")
        } else if (deleted > 0 && remained == 0 && unverified == 0) {
            append("已核实删除 ").append(deleted).append(" 张")
        } else {
            if (deleted > 0) append("已核实删除 ").append(deleted).append(" 张")
            if (remained > 0) {
                if (isNotEmpty()) append("，")
                append("已核实仍存在 ").append(remained).append(" 张")
            }
            if (unverified > 0) {
                if (isNotEmpty()) append("，")
                append("无法核实 ").append(unverified).append(" 张")
            }
            if (deleted == 0) append("；照片仍保留待删除")
        }
    }

    private fun sourceRevisionOf(item: MediaItemEntity): String =
        item.generationModified ?: item.providerVersion
            ?: "size:${item.sizeBytes};taken:${item.takenAtMs}"

    private fun sourceRevisionOf(row: PendingDeletionRow): String =
        row.generationModified ?: row.providerVersion
            ?: "size:${row.sizeBytes};taken:${row.takenAtMs}"

    private fun mediaKeyOf(volumeName: String, mediaId: Long) = "$volumeName:$mediaId"

    private companion object {
        const val SQL_CHUNK = 500

        val LOCKING_STATES = listOf(
            DeletionBatchState.SYSTEM_PENDING,
            DeletionBatchState.RECONCILING
        )

        val TERMINAL_STATES = listOf(
            DeletionBatchState.COMPLETED,
            DeletionBatchState.PARTIAL,
            DeletionBatchState.CANCELLED,
            DeletionBatchState.UNVERIFIED
        )
    }
}
