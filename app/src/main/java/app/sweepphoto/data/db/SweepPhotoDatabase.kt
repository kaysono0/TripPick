package app.sweepphoto.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

/**
 * App database. Schema is exported to `app/schemas` and every upgrade must add a migration test
 * (DEVELOPMENT §6: migrations must preserve user decisions; destructive fallback is not allowed).
 *
 * v2 adds the D6 deletion batch/item log ([MIGRATION_1_2]); v3 adds `deletion_batches.origin`
 * ([MIGRATION_2_3]) so delete-first selection batches can be validated separately from legacy
 * PENDING batches. v4 adds `similar_groups.defectRuleVersion` and `qualitySummary` for the eye
 * defect signal (ADR-0019). All earlier tables keep their meaning.
 */
@Database(
    entities = [
        MediaItemEntity::class,
        PhotoFeatureEntity::class,
        SimilarGroupEntity::class,
        SimilarGroupMemberEntity::class,
        AnalysisJobEntity::class,
        PhotoDecisionEntity::class,
        DeletionBatchEntity::class,
        DeletionItemEntity::class
    ],
    version = 4,
    exportSchema = true
)
@TypeConverters(SweepPhotoConverters::class)
abstract class SweepPhotoDatabase : RoomDatabase() {

    abstract fun mediaItemDao(): MediaItemDao

    abstract fun photoFeatureDao(): PhotoFeatureDao

    abstract fun similarGroupDao(): SimilarGroupDao

    abstract fun analysisJobDao(): AnalysisJobDao

    abstract fun photoDecisionDao(): PhotoDecisionDao

    abstract fun deletionDao(): DeletionDao

    companion object {
        const val NAME = "sweepphoto.db"

        fun build(context: Context): SweepPhotoDatabase =
            Room.databaseBuilder(context.applicationContext, SweepPhotoDatabase::class.java, NAME)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                .build()
    }
}
