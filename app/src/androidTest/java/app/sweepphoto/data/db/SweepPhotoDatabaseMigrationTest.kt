package app.sweepphoto.data.db

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Migration tests for the app database. v2 only adds the D6 deletion log tables; the v1 media
 * index, analysis cache and user `photo_decisions` must survive the upgrade
 * (DEVELOPMENT §6; destructive fallback is not allowed).
 */
@RunWith(AndroidJUnit4::class)
class SweepPhotoDatabaseMigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        SweepPhotoDatabase::class.java
    )

    @Before
    fun setUp() {
        context().deleteDatabase(TEST_DB)
    }

    @After
    fun tearDown() {
        context().deleteDatabase(TEST_DB)
    }

    @Test
    fun exportedV1SchemaCanBeUpgradedAndReopened() = runBlocking {
        helper.createDatabase(TEST_DB, 1).close()

        val db = Room.databaseBuilder(context(), SweepPhotoDatabase::class.java, TEST_DB)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
            .build()
        try {
            assertEquals(0, db.mediaItemDao().observePhotoCount(Availability.AVAILABLE).first())
            assertEquals(0, db.deletionDao().pendingRows(PhotoDecision.PENDING).size)
        } finally {
            db.close()
        }
    }

    @Test
    fun migration1To2ValidatesAndPreservesUserDecisions() = runBlocking {
        helper.createDatabase(TEST_DB, 1).apply {
            execSQL(
                "INSERT INTO media_items (volumeName, mediaId, uri, providerVersion, " +
                    "generationModified, sizeBytes, mimeType, width, height, takenAtMs, dateKey, " +
                    "dateSource, utcOffsetSeconds, bucketId, bucketName, formatSafety, availability, " +
                    "indexedAtMs) VALUES ('external_primary', 7, " +
                    "'content://media/external_primary/images/media/7', 'prov', 'gen-7', 1024, " +
                    "'image/jpeg', 100, 100, 1700000007000, '2026-10-22', 'TAKEN', NULL, NULL, " +
                    "NULL, 'STATIC_VERIFIED', 'AVAILABLE', 1)"
            )
            execSQL(
                "INSERT INTO photo_decisions (volumeName, mediaId, sourceRevision, decision, " +
                    "decidedAtMs, decisionRevision, originGroupId) VALUES ('external_primary', 7, " +
                    "'gen-7', 'PENDING', 1, 4, 'g:7')"
            )
            // Pre-D6 index rows that were classified static from MIME only (M4 fix candidates).
            execSQL(
                "INSERT INTO media_items (volumeName, mediaId, uri, providerVersion, " +
                    "generationModified, sizeBytes, mimeType, width, height, takenAtMs, dateKey, " +
                    "dateSource, utcOffsetSeconds, bucketId, bucketName, formatSafety, availability, " +
                    "indexedAtMs) VALUES ('external_primary', 8, " +
                    "'content://media/external_primary/images/media/8', 'prov', 'gen-8', 1024, " +
                    "'image/heic', 100, 100, 1700000008000, '2026-10-22', 'TAKEN', NULL, NULL, " +
                    "NULL, 'STATIC_VERIFIED', 'AVAILABLE', 1)"
            )
            execSQL(
                "INSERT INTO media_items (volumeName, mediaId, uri, providerVersion, " +
                    "generationModified, sizeBytes, mimeType, width, height, takenAtMs, dateKey, " +
                    "dateSource, utcOffsetSeconds, bucketId, bucketName, formatSafety, availability, " +
                    "indexedAtMs) VALUES ('external_primary', 9, " +
                    "'content://media/external_primary/images/media/9', 'prov', 'gen-9', 1024, " +
                    "'image/x-adobe-dng', 100, 100, 1700000009000, '2026-10-22', 'TAKEN', NULL, NULL, " +
                    "NULL, 'STATIC_VERIFIED', 'AVAILABLE', 1)"
            )
            close()
        }

        // Schema validation: v1 -> v2 must match the exported v2 schema exactly.
        helper.runMigrationsAndValidate(TEST_DB, 2, true, MIGRATION_1_2).close()

        val db = Room.databaseBuilder(context(), SweepPhotoDatabase::class.java, TEST_DB)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
            .build()
        try {
            val decision = db.photoDecisionDao().find("external_primary", 7L)
            assertNotNull(decision)
            assertEquals(PhotoDecision.PENDING, decision!!.decision)
            assertEquals(4, decision.decisionRevision)
            assertEquals("g:7", decision.originGroupId)

            val pending = db.deletionDao().pendingRows(PhotoDecision.PENDING)
            assertEquals(1, pending.size)
            assertEquals(7L, pending.single().mediaId)

            // M4: pre-D6 HEIF/RAW rows are re-protected by the migration; JPEG stays static.
            val migrated = db.mediaItemDao().photosByMediaIds(listOf(7L, 8L, 9L)).associateBy { it.mediaId }
            assertEquals(FormatSafety.STATIC_VERIFIED, migrated.getValue(7L).formatSafety)
            assertEquals(FormatSafety.SPECIAL, migrated.getValue(8L).formatSafety)
            assertEquals(FormatSafety.SPECIAL, migrated.getValue(9L).formatSafety)

            // The new deletion log is usable after the migration.
            assertTrue(db.deletionDao().batchesInStates(
                listOf(DeletionBatchState.SYSTEM_PENDING, DeletionBatchState.RECONCILING)
            ).isEmpty())
            db.deletionDao().upsertBatch(
                DeletionBatchEntity(
                    batchId = "batch-test",
                    state = DeletionBatchState.PREPARED,
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                    permissionEpoch = 2,
                    totalCount = 1,
                    deletedCount = 0,
                    remainedCount = 0,
                    unverifiedCount = 0,
                    cancelled = false
                )
            )
            assertEquals(DeletionBatchState.PREPARED, db.deletionDao().batch("batch-test")!!.state)
            // v3: batches created without an explicit origin default to the legacy workflow.
            assertEquals(
                DeletionBatchOrigin.LEGACY_PENDING,
                db.deletionDao().batch("batch-test")!!.origin
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun migration2To3AddsLegacyOriginDefaultAndKeepsBatchRows() = runBlocking {
        helper.createDatabase(TEST_DB, 2).apply {
            execSQL(
                "INSERT INTO deletion_batches (batchId, state, createdAtMs, updatedAtMs, " +
                    "permissionEpoch, totalCount, deletedCount, remainedCount, unverifiedCount, " +
                    "cancelled) VALUES ('v2-batch', 'PREPARED', 1, 1, 2, 1, 0, 0, 0, 0)"
            )
            execSQL(
                "INSERT INTO deletion_items (batchId, volumeName, mediaId, uri, sourceRevision, " +
                    "state, resultAtMs, error) VALUES ('v2-batch', 'external_primary', 42, " +
                    "'content://media/external_primary/images/media/42', 'gen-42', 'PREPARED', " +
                    "NULL, NULL)"
            )
            close()
        }

        // Schema validation: v2 -> v3 must match the exported v3 schema exactly.
        helper.runMigrationsAndValidate(TEST_DB, 3, true, MIGRATION_2_3).close()

        val db = Room.databaseBuilder(context(), SweepPhotoDatabase::class.java, TEST_DB)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
            .build()
        try {
            val migrated = db.deletionDao().batch("v2-batch")
            assertNotNull(migrated)
            assertEquals(DeletionBatchState.PREPARED, migrated!!.state)
            assertEquals(DeletionBatchOrigin.LEGACY_PENDING, migrated.origin)
            assertEquals(1, db.deletionDao().items("v2-batch").size)

            // New rows can persist the delete-first origin.
            db.deletionDao().upsertBatch(
                DeletionBatchEntity(
                    batchId = "selection-batch",
                    state = DeletionBatchState.PREPARED,
                    origin = DeletionBatchOrigin.SELECTION,
                    createdAtMs = 2L,
                    updatedAtMs = 2L,
                    permissionEpoch = 2,
                    totalCount = 0,
                    deletedCount = 0,
                    remainedCount = 0,
                    unverifiedCount = 0,
                    cancelled = false
                )
            )
            assertEquals(
                DeletionBatchOrigin.SELECTION,
                db.deletionDao().batch("selection-batch")!!.origin
            )
            assertEquals(
                DeletionBatchOrigin.LEGACY_PENDING,
                db.deletionDao().batch("v2-batch")!!.origin
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun migration1To3ValidatesFullChain() = runBlocking {
        helper.createDatabase(TEST_DB, 1).apply {
            execSQL(
                "INSERT INTO photo_decisions (volumeName, mediaId, sourceRevision, decision, " +
                    "decidedAtMs, decisionRevision, originGroupId) VALUES ('external_primary', 11, " +
                    "'gen-11', 'KEEP', 1, 2, NULL)"
            )
            close()
        }

        // Full chain 1 -> 2 -> 3 must validate against the exported v3 schema.
        helper.runMigrationsAndValidate(TEST_DB, 3, true, MIGRATION_1_2, MIGRATION_2_3).close()

        val db = Room.databaseBuilder(context(), SweepPhotoDatabase::class.java, TEST_DB)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
            .build()
        try {
            val decision = db.photoDecisionDao().find("external_primary", 11L)
            assertNotNull(decision)
            assertEquals(PhotoDecision.KEEP, decision!!.decision)
            assertEquals(2, decision.decisionRevision)
            assertTrue(db.deletionDao().latestBatch() == null)
        } finally {
            db.close()
        }
    }

    @Test
    fun migration3To4AddsDefectColumnsAndPreservesGroupsAndDecisions() = runBlocking {
        helper.createDatabase(TEST_DB, 3).apply {
            execSQL(
                "INSERT INTO similar_groups (groupId, scopeKey, day, revision, algorithmVersion, " +
                    "recommendedVolumeName, recommendedMediaId, confidence, createdAtMs) VALUES " +
                    "('g:7', 'scope', '2026-10-22', 1, 1, 'external_primary', 7, 6.2, 1)"
            )
            execSQL(
                "INSERT INTO photo_decisions (volumeName, mediaId, sourceRevision, decision, " +
                    "decidedAtMs, decisionRevision, originGroupId) VALUES ('external_primary', 7, " +
                    "'gen-7', 'KEEP', 1, 3, 'g:7')"
            )
            close()
        }

        // Schema validation: v3 -> v4 must match the exported v4 schema exactly.
        helper.runMigrationsAndValidate(TEST_DB, 4, true, MIGRATION_3_4).close()

        val db = Room.databaseBuilder(context(), SweepPhotoDatabase::class.java, TEST_DB)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
            .build()
        try {
            val group = db.similarGroupDao().groupsForScope("scope").single()
            assertEquals(0, group.defectRuleVersion)
            assertEquals(null, group.qualitySummary)
            assertEquals(7L, group.recommendedMediaId)

            val decision = db.photoDecisionDao().find("external_primary", 7L)
            assertNotNull(decision)
            assertEquals(PhotoDecision.KEEP, decision!!.decision)
            assertEquals(3, decision.decisionRevision)

            db.similarGroupDao().upsertGroups(
                listOf(
                    group.copy(
                        defectRuleVersion = 1,
                        qualitySummary = "{\"eye\":\"CLOSED\",\"ruleVersion\":1}"
                    )
                )
            )
            val updated = db.similarGroupDao().groupsForScope("scope").single()
            assertEquals(1, updated.defectRuleVersion)
            assertTrue(updated.qualitySummary!!.contains("CLOSED"))
        } finally {
            db.close()
        }
    }

    private fun context() = InstrumentationRegistry.getInstrumentation().targetContext

    private companion object {
        const val TEST_DB = "sweepphoto-migration-test.db"
    }
}
