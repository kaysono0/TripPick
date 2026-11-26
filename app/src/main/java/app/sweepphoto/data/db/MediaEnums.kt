package app.sweepphoto.data.db

import androidx.room.TypeConverter

/** Where the effective date came from (DEVELOPMENT §3.3). */
enum class DateSource {
    /** MediaStore DATE_TAKEN, the camera-recorded local capture time. */
    TAKEN,

    /** Fallback to MediaStore DATE_ADDED; user-facing date is an estimate. */
    ADDED_ESTIMATED,

    /** No usable timestamp; indexed but not silently included in future ranges. */
    UNKNOWN
}

/**
 * Format protection classification (DEVELOPMENT §3.5). This slice only classifies by MIME;
 * motion-photo/RAW/compound detection must be verified before deletion exists (D6/D7).
 */
enum class FormatSafety {
    STATIC_VERIFIED,
    SPECIAL,
    UNKNOWN
}

enum class Availability {
    AVAILABLE,
    /** Not visible under the current permission selection; no evidence of deletion. */
    INACCESSIBLE,
    MISSING
}

enum class PhotoDecision {
    KEEP,
    PENDING,
    NONE
}

enum class AnalysisJobState {
    RUNNING,
    PAUSED,
    DONE,
    ERROR
}

/**
 * Deletion batch lifecycle (D6_HANDOFF §3, ADR-0008 §4). Only [SYSTEM_PENDING] and [RECONCILING]
 * lock decision edits; [PREPARED] is an unstarted plan that can be superseded/cancelled.
 * [USER_CONFIRMED] is kept for the ADR state diagram but is not persisted in D6
 * (`markSystemPending` performs the PREPARED -> SYSTEM_PENDING transition).
 */
enum class DeletionBatchState {
    PREPARED,
    USER_CONFIRMED,
    SYSTEM_PENDING,
    RECONCILING,
    COMPLETED,
    PARTIAL,
    CANCELLED,
    UNVERIFIED
}

/**
 * Which workflow created a deletion batch (D6 vs ADR-0009 delete-first). Old rows default to
 * [LEGACY_PENDING]; `markSystemPending` revalidates each origin with its own rules.
 */
enum class DeletionBatchOrigin {
    /** D6 legacy path: prepared from existing PENDING `photo_decisions` (upgrade/leftover recovery). */
    LEGACY_PENDING,

    /** ADR-0009 delete-first path: prepared from a transient workspace selection (no PENDING required). */
    SELECTION
}

/** Per-item deletion result; never used as a product-level claim beyond what was verified. */
enum class DeletionItemState {
    PREPARED,
    SYSTEM_PENDING,

    /** System-approved and verified missing while permission/volume were normal. */
    DELETED,

    /** Re-checked after system approval and the item still exists. */
    REMAINED,

    /** Permission lost/query failed, or the callback was lost: never claims DELETED. */
    UNVERIFIED,

    /** Batch cancelled before or by the system dialog; the PENDING mark is preserved. */
    CANCELLED
}

class SweepPhotoConverters {
    @TypeConverter
    fun dateSourceToString(value: DateSource): String = value.name

    @TypeConverter
    fun stringToDateSource(value: String): DateSource = DateSource.valueOf(value)

    @TypeConverter
    fun formatSafetyToString(value: FormatSafety): String = value.name

    @TypeConverter
    fun stringToFormatSafety(value: String): FormatSafety = FormatSafety.valueOf(value)

    @TypeConverter
    fun availabilityToString(value: Availability): String = value.name

    @TypeConverter
    fun stringToAvailability(value: String): Availability = Availability.valueOf(value)

    @TypeConverter
    fun decisionToString(value: PhotoDecision): String = value.name

    @TypeConverter
    fun stringToDecision(value: String): PhotoDecision = PhotoDecision.valueOf(value)

    @TypeConverter
    fun jobStateToString(value: AnalysisJobState): String = value.name

    @TypeConverter
    fun stringToJobState(value: String): AnalysisJobState = AnalysisJobState.valueOf(value)

    @TypeConverter
    fun deletionBatchStateToString(value: DeletionBatchState): String = value.name

    @TypeConverter
    fun stringToDeletionBatchState(value: String): DeletionBatchState = DeletionBatchState.valueOf(value)

    @TypeConverter
    fun deletionBatchOriginToString(value: DeletionBatchOrigin): String = value.name

    @TypeConverter
    fun stringToDeletionBatchOrigin(value: String): DeletionBatchOrigin = DeletionBatchOrigin.valueOf(value)

    @TypeConverter
    fun deletionItemStateToString(value: DeletionItemState): String = value.name

    @TypeConverter
    fun stringToDeletionItemState(value: String): DeletionItemState = DeletionItemState.valueOf(value)
}
