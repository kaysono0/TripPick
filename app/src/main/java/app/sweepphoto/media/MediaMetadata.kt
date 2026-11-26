package app.sweepphoto.media

import app.sweepphoto.data.db.DateSource
import app.sweepphoto.data.db.FormatSafety
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/**
 * Pure metadata mapping rules shared by the indexer and tests.
 *
 * Date rules follow DEVELOPMENT §3.3: prefer a valid camera DATE_TAKEN; otherwise fall back to
 * DATE_ADDED as an estimated date. A missing offset is stored as null instead of being invented.
 */
object MediaMetadata {

    /** MediaStore DATE_TAKEN values before 2000 are treated as invalid camera clocks. */
    const val MIN_VALID_TAKEN_MS = 946_684_800_000L // 2000-01-01T00:00:00Z

    data class DateFields(
        val effectiveAtMs: Long,
        val dateKey: String,
        val dateSource: DateSource
    )

    fun deriveDate(
        takenAtMs: Long?,
        addedAtSeconds: Long?,
        zone: ZoneId = ZoneId.systemDefault()
    ): DateFields {
        val validTaken = takenAtMs?.takeIf { it >= MIN_VALID_TAKEN_MS }
        if (validTaken != null) {
            return DateFields(validTaken, dateKeyOf(validTaken, zone), DateSource.TAKEN)
        }
        val addedMs = addedAtSeconds?.takeIf { it > 0 }?.let { it * 1000 }
        if (addedMs != null) {
            return DateFields(addedMs, dateKeyOf(addedMs, zone), DateSource.ADDED_ESTIMATED)
        }
        return DateFields(0L, dateKeyOf(0L, zone), DateSource.UNKNOWN)
    }

    fun dateKeyOf(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate().toString()

    /**
     * MIME-level **index-time** classification only (D6_HANDOFF §4). Deletion never trusts it: the
     * plan re-inspects the bounded file header with [FormatInspector]. Only JPEG/PNG are static
     * here; HEIF/HEIC/AVIF/WebP/GIF/BMP and RAW containers stay protected because their headers are
     * not verified static image data yet.
     */
    fun classifyFormat(mimeType: String?): FormatSafety =
        when (mimeType?.lowercase(Locale.ROOT)) {
            "image/jpeg", "image/png" -> FormatSafety.STATIC_VERIFIED
            "image/heif", "image/heic", "image/avif", "image/webp", "image/gif", "image/bmp",
            "image/x-adobe-dng", "image/x-canon-cr2", "image/x-canon-cr3",
            "image/x-nikon-nef", "image/x-sony-arw", "image/x-fuji-raf",
            "image/x-olympus-orf", "image/x-panasonic-rw2", "image/x-pentax-pef",
            "image/x-samsung-srw" -> FormatSafety.SPECIAL
            else -> FormatSafety.UNKNOWN
        }
}
