package app.sweepphoto.data.deletion

import app.sweepphoto.data.db.FormatSafety

/**
 * Pure deletion preparation/restore rules (D6_HANDOFF §3, ADR-0008).
 *
 * Hard rule agreed with the Lead: `prepare` aborts with an affected-key error instead of silently
 * shrinking the user's selection — the system dialog must show exactly the selected set.
 */
internal object DeletionPlanner {

    const val MAX_BATCH_SIZE = 50

    sealed interface PrepareEvaluation {
        data class Ready(val items: List<PendingItemFacts>) : PrepareEvaluation
        data class Blocked(val error: DeletionError) : PrepareEvaluation
    }

    sealed interface RestoreEvaluation {
        data class Ready(val items: List<PendingItemFacts>) : RestoreEvaluation
        data class Blocked(val error: DeletionError) : RestoreEvaluation
    }

    /**
     * Validation order: empty/no-permission/lock abort the whole call; a protected item takes
     * precedence over a changed/not-PENDING item. Every path returns without a usable plan and the
     * repository writes nothing.
     */
    fun evaluatePrepare(
        keys: List<MediaKey>,
        factsByKey: Map<String, PendingItemFacts>,
        lockedKeys: Set<String>,
        permissionLost: Boolean
    ): PrepareEvaluation {
        if (keys.isEmpty()) return PrepareEvaluation.Blocked(DeletionError.NoSelection)
        if (keys.size > MAX_BATCH_SIZE) return PrepareEvaluation.Blocked(DeletionError.TooMany(keys.size))
        if (permissionLost) return PrepareEvaluation.Blocked(DeletionError.PermissionLost)
        if (keys.any { it.mediaKey in lockedKeys }) {
            return PrepareEvaluation.Blocked(DeletionError.AlreadyInProgress)
        }
        val missing = keys.filter { it.mediaKey !in factsByKey }
        if (missing.isNotEmpty()) {
            return PrepareEvaluation.Blocked(DeletionError.SourceChanged(missing.map { it.mediaKey }))
        }
        val resolved = keys.map { factsByKey.getValue(it.mediaKey) }
        val protected = resolved.filter { it.headerFormatSafety != FormatSafety.STATIC_VERIFIED }
        if (protected.isNotEmpty()) {
            return PrepareEvaluation.Blocked(DeletionError.Protected(protected.map { it.mediaKey }))
        }
        val notEligible = resolved.filter {
            !it.isPending || !it.isAvailable || it.isSourceRevisionStale
        }
        if (notEligible.isNotEmpty()) {
            return PrepareEvaluation.Blocked(DeletionError.SourceChanged(notEligible.map { it.mediaKey }))
        }
        return PrepareEvaluation.Ready(resolved)
    }

    /**
     * ADR-0009 delete-first selection validation. Unlike [evaluatePrepare] it does NOT require a
     * PENDING decision: the selection is transient UI state and no decision is written. Current
     * media must exist and be AVAILABLE, and the header must be verified static. Any problem aborts
     * the entire batch (all-or-nothing), never a silently smaller delete.
     */
    fun evaluatePrepareSelection(
        keys: List<MediaKey>,
        factsByKey: Map<String, PendingItemFacts>,
        lockedKeys: Set<String>,
        permissionLost: Boolean,
        allowStaleStagedRefresh: Boolean = false
    ): PrepareEvaluation {
        if (keys.isEmpty()) return PrepareEvaluation.Blocked(DeletionError.NoSelection)
        if (keys.size > MAX_BATCH_SIZE) return PrepareEvaluation.Blocked(DeletionError.TooMany(keys.size))
        if (permissionLost) return PrepareEvaluation.Blocked(DeletionError.PermissionLost)
        if (keys.any { it.mediaKey in lockedKeys }) {
            return PrepareEvaluation.Blocked(DeletionError.AlreadyInProgress)
        }
        val missing = keys.filter { it.mediaKey !in factsByKey }
        if (missing.isNotEmpty()) {
            return PrepareEvaluation.Blocked(DeletionError.SourceChanged(missing.map { it.mediaKey }))
        }
        val resolved = keys.map { factsByKey.getValue(it.mediaKey) }
        val protected = resolved.filter { it.headerFormatSafety != FormatSafety.STATIC_VERIFIED }
        if (protected.isNotEmpty()) {
            return PrepareEvaluation.Blocked(DeletionError.Protected(protected.map { it.mediaKey }))
        }
        val unavailable = resolved.filter { !it.isAvailable }
        if (unavailable.isNotEmpty()) {
            return PrepareEvaluation.Blocked(DeletionError.SourceChanged(unavailable.map { it.mediaKey }))
        }
        // ADR-0010: when the selection entry was staged as PENDING, its frozen sourceRevision is the
        // staged baseline. A photo changed after staging must be refreshed before deleting, even if
        // the caller passed the current revision as its reviewed snapshot. Re-staging IS the refresh,
        // so the staging path passes allowStaleStagedRefresh=true to write the new baseline.
        if (!allowStaleStagedRefresh) {
            val staleStaged = resolved.filter {
                it.isPending && it.decisionSourceRevision != null && it.decisionSourceRevision != it.sourceRevision
            }
            if (staleStaged.isNotEmpty()) {
                return PrepareEvaluation.Blocked(DeletionError.SourceChanged(staleStaged.map { it.mediaKey }))
            }
        }
        return PrepareEvaluation.Ready(resolved)
    }

    /**
     * ADR-0009 reviewed-snapshot check: returns the media keys whose current sourceRevision differs
     * from the reviewed value (or whose row disappeared). An empty expected map means "no snapshot
     * check" and returns empty.
     */
    fun sourceRevisionMismatches(
        keys: List<MediaKey>,
        factsByKey: Map<String, PendingItemFacts>,
        expectedSourceRevisions: Map<MediaKey, String>
    ): List<String> {
        if (expectedSourceRevisions.isEmpty()) return emptyList()
        return keys.filter { key ->
            val expected = expectedSourceRevisions[key] ?: return@filter false
            factsByKey[key.mediaKey]?.sourceRevision != expected
        }.distinct().map { it.mediaKey }
    }

    /** Restore = explicit keep: only still-PENDING, available, unlocked items may be restored. */
    fun evaluateRestore(
        keys: List<MediaKey>,
        factsByKey: Map<String, PendingItemFacts>,
        lockedKeys: Set<String>,
        permissionLost: Boolean
    ): RestoreEvaluation {
        if (keys.isEmpty()) return RestoreEvaluation.Blocked(DeletionError.NoSelection)
        if (permissionLost) return RestoreEvaluation.Blocked(DeletionError.PermissionLost)
        if (keys.any { it.mediaKey in lockedKeys }) {
            return RestoreEvaluation.Blocked(DeletionError.AlreadyInProgress)
        }
        val missing = keys.filter { it.mediaKey !in factsByKey }
        if (missing.isNotEmpty()) {
            return RestoreEvaluation.Blocked(DeletionError.SourceChanged(missing.map { it.mediaKey }))
        }
        val resolved = keys.map { factsByKey.getValue(it.mediaKey) }
        val notEligible = resolved.filter { !it.isPending || !it.isAvailable }
        if (notEligible.isNotEmpty()) {
            return RestoreEvaluation.Blocked(DeletionError.SourceChanged(notEligible.map { it.mediaKey }))
        }
        return RestoreEvaluation.Ready(resolved)
    }
}
