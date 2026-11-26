package app.sweepphoto.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Non-destructive v1 -> v2 migration (D6_HANDOFF §5, ADR-0008 §5): only creates the deletion log
 * tables. Existing media index, analysis cache and user `photo_decisions` are untouched.
 * Destructive fallback is never allowed for this database.
 */
val MIGRATION_1_2: Migration = object : Migration(1, 2) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS `deletion_batches` (" +
                "`batchId` TEXT NOT NULL, " +
                "`state` TEXT NOT NULL, " +
                "`createdAtMs` INTEGER NOT NULL, " +
                "`updatedAtMs` INTEGER NOT NULL, " +
                "`permissionEpoch` INTEGER NOT NULL, " +
                "`totalCount` INTEGER NOT NULL, " +
                "`deletedCount` INTEGER NOT NULL, " +
                "`remainedCount` INTEGER NOT NULL, " +
                "`unverifiedCount` INTEGER NOT NULL, " +
                "`cancelled` INTEGER NOT NULL, " +
                "PRIMARY KEY(`batchId`))"
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_deletion_batches_state` " +
                "ON `deletion_batches` (`state`)"
        )
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS `deletion_items` (" +
                "`batchId` TEXT NOT NULL, " +
                "`volumeName` TEXT NOT NULL, " +
                "`mediaId` INTEGER NOT NULL, " +
                "`uri` TEXT NOT NULL, " +
                "`sourceRevision` TEXT NOT NULL, " +
                "`state` TEXT NOT NULL, " +
                "`resultAtMs` INTEGER, " +
                "`error` TEXT, " +
                "PRIMARY KEY(`batchId`, `volumeName`, `mediaId`))"
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_deletion_items_batchId` " +
                "ON `deletion_items` (`batchId`)"
        )
        database.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_deletion_items_state` " +
                "ON `deletion_items` (`state`)"
        )
        // §7.1 M4: pre-D6 index rows classified as static from MIME only. HEIF/HEIC/AVIF/WebP/GIF/
        // BMP/RAW were never header-verified, so the conservative migration re-protects them.
        // Idempotent and data-only; the schema/identityHash is unchanged.
        database.execSQL(
            "UPDATE `media_items` SET `formatSafety` = 'SPECIAL' " +
                "WHERE `formatSafety` = 'STATIC_VERIFIED' AND LOWER(`mimeType`) IN (" +
                "'image/heif', 'image/heic', 'image/avif', 'image/webp', 'image/gif', 'image/bmp', " +
                "'image/x-adobe-dng', 'image/x-canon-cr2', 'image/x-canon-cr3', " +
                "'image/x-nikon-nef', 'image/x-sony-arw', 'image/x-fuji-raf', " +
                "'image/x-olympus-orf', 'image/x-panasonic-rw2', 'image/x-pentax-pef', " +
                "'image/x-samsung-srw')"
        )
    }
}

/**
 * Non-destructive v2 -> v3 migration (ADR-0009): every pre-existing deletion batch was created by
 * the legacy PENDING path, so the new `origin` column defaults to `LEGACY_PENDING`. No other table
 * changes. Destructive fallback is never allowed for this database.
 */
val MIGRATION_2_3: Migration = object : Migration(2, 3) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
            "ALTER TABLE `deletion_batches` ADD COLUMN `origin` TEXT NOT NULL " +
                "DEFAULT 'LEGACY_PENDING'"
        )
    }
}
