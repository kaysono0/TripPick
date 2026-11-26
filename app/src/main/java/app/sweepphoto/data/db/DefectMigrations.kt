package app.sweepphoto.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Non-destructive v3 -> v4 migration (ADR-0019): store the eye/defect rule version and an internal
 * quality summary on similar groups. Existing groups default to "never checked" (0/null); user
 * decisions, cached groups and deletion logs are untouched. Destructive fallback is never allowed.
 */
val MIGRATION_3_4: Migration = object : Migration(3, 4) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            "ALTER TABLE `similar_groups` ADD COLUMN `defectRuleVersion` INTEGER NOT NULL DEFAULT 0"
        )
        database.execSQL(
            "ALTER TABLE `similar_groups` ADD COLUMN `qualitySummary` TEXT"
        )
    }
}
