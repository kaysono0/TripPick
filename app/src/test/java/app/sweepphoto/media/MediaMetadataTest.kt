package app.sweepphoto.media

import app.sweepphoto.data.db.DateSource
import app.sweepphoto.data.db.FormatSafety
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class MediaMetadataTest {

    private val zone = ZoneId.of("Asia/Shanghai")

    @Test
    fun cameraDateTakenWins() {
        val taken = Instant.parse("2026-10-23T08:30:00Z").toEpochMilli()
        val added = Instant.parse("2026-10-25T01:00:00Z").epochSecond

        val date = MediaMetadata.deriveDate(taken, added, zone)

        assertEquals(DateSource.TAKEN, date.dateSource)
        assertEquals(taken, date.effectiveAtMs)
        assertEquals("2026-10-23", date.dateKey)
    }

    @Test
    fun invalidTakenFallsBackToDateAdded() {
        val added = Instant.parse("2026-10-24T20:00:00Z").epochSecond // 2026-10-25 04:00 +08

        val date = MediaMetadata.deriveDate(0L, added, zone)

        assertEquals(DateSource.ADDED_ESTIMATED, date.dateSource)
        assertEquals("2026-10-25", date.dateKey)
    }

    @Test
    fun nullTakenFallsBackToDateAdded() {
        val added = Instant.parse("2026-01-01T00:30:00Z").epochSecond // 2026-01-01 08:30 +08

        val date = MediaMetadata.deriveDate(null, added, zone)

        assertEquals(DateSource.ADDED_ESTIMATED, date.dateSource)
        assertEquals("2026-01-01", date.dateKey)
    }

    @Test
    fun noUsableTimestampIsMarkedUnknown() {
        val date = MediaMetadata.deriveDate(null, null, zone)

        assertEquals(DateSource.UNKNOWN, date.dateSource)
        assertEquals("1970-01-01", date.dateKey)
    }

    @Test
    fun onlyJpegAndPngAreStaticAtIndexTime() {
        assertEquals(FormatSafety.STATIC_VERIFIED, MediaMetadata.classifyFormat("image/jpeg"))
        assertEquals(FormatSafety.STATIC_VERIFIED, MediaMetadata.classifyFormat("IMAGE/PNG"))
        // D6 protection fix: unverified HEIF/HEIC containers are no longer static.
        assertEquals(FormatSafety.SPECIAL, MediaMetadata.classifyFormat("image/heif"))
        assertEquals(FormatSafety.SPECIAL, MediaMetadata.classifyFormat("image/heic"))
    }

    @Test
    fun specialAndUnknownFormatsStayProtected() {
        assertEquals(FormatSafety.SPECIAL, MediaMetadata.classifyFormat("image/gif"))
        assertEquals(FormatSafety.SPECIAL, MediaMetadata.classifyFormat("image/webp"))
        assertEquals(FormatSafety.SPECIAL, MediaMetadata.classifyFormat("image/avif"))
        assertEquals(FormatSafety.SPECIAL, MediaMetadata.classifyFormat("image/x-adobe-dng"))
        assertEquals(FormatSafety.UNKNOWN, MediaMetadata.classifyFormat(null))
        assertEquals(FormatSafety.UNKNOWN, MediaMetadata.classifyFormat("image/unknown-vendor"))
    }
}
