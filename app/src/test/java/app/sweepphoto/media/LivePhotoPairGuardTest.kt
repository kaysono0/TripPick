package app.sweepphoto.media

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * HarmonyOS live photos are a cover `IMG_yyyyMMdd_HHmmss.jpg` plus a separate
 * `lv_<id>_<yyyyMMddHHmmss>.mp4`; the delete flow must keep the cover protected so the companion
 * video is never orphaned. Parsing and matching are pure (no MediaStore), so they stay JVM-tested.
 */
class LivePhotoPairGuardTest {

    private val zone = ZoneId.of("Asia/Shanghai")

    private fun stamp(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): Long =
        LocalDateTime.of(year, month, day, hour, minute, second).atZone(zone).toEpochSecond()

    @Test
    fun cameraCoverNameStampIsParsed() {
        assertEquals(
            stamp(2024, 12, 2, 23, 18, 19),
            LivePhotoCaptureClock.imageCapturedAtSeconds("IMG_20241202_231819.jpg", zone)
        )
        assertEquals(
            stamp(2026, 10, 25, 23, 16, 16),
            LivePhotoCaptureClock.imageCapturedAtSeconds("IMG_20261025_231616.jpg", zone)
        )
    }

    @Test
    fun nonCameraImagesAreNotCoverCandidates() {
        assertNull(LivePhotoCaptureClock.imageCapturedAtSeconds("Screenshot_20261026_121308.jpg", zone))
        assertNull(LivePhotoCaptureClock.imageCapturedAtSeconds("IMG_1234.jpg", zone))
        assertNull(LivePhotoCaptureClock.imageCapturedAtSeconds("mmexport1792407137504.jpg", zone))
        assertNull(LivePhotoCaptureClock.imageCapturedAtSeconds(null, zone))
    }

    @Test
    fun companionVideoStampIsParsed() {
        assertEquals(
            stamp(2024, 12, 2, 23, 18, 19),
            LivePhotoCaptureClock.videoCapturedAtSeconds("lv_0_20241202231819.mp4", zone)
        )
        assertEquals(
            stamp(2026, 2, 23, 22, 4, 11),
            LivePhotoCaptureClock.videoCapturedAtSeconds("lv_7603698135910747417_20260223220411.mp4", zone)
        )
        assertNull(LivePhotoCaptureClock.videoCapturedAtSeconds("VID_20261025_231616.mp4", zone))
        assertNull(LivePhotoCaptureClock.videoCapturedAtSeconds(null, zone))
    }

    @Test
    fun guardedInspectionProtectsOnlyLivePhotoCovers() = runBlocking {
        val staticJpeg = FormatInspection(DetectedImageFormat.STATIC_JPEG)
        val trailerJpeg = FormatInspection(DetectedImageFormat.STATIC_JPEG_TRAILER)
        val png = FormatInspection(DetectedImageFormat.STATIC_PNG)

        assertEquals(
            DetectedImageFormat.MOTION_JPEG,
            guardedFormatInspection(staticJpeg, "uri", { true }).format
        )
        assertEquals(
            DetectedImageFormat.MOTION_JPEG,
            guardedFormatInspection(trailerJpeg, "uri", { true }).format
        )
        assertEquals(
            DetectedImageFormat.STATIC_JPEG,
            guardedFormatInspection(staticJpeg, "uri", { false }).format
        )
        assertEquals(
            DetectedImageFormat.STATIC_PNG,
            guardedFormatInspection(png, "uri", { true }).format
        )
    }

    @Test
    fun transientCompanionScanFailureIsRetriedInsteadOfCached() = runBlocking {
        // A MediaStore hiccup must not permanently unlock the cover: the negative verdict is not
        // cached and the next call retries the scan.
        var scans = 0
        val guard = LivePhotoPairGuard(
            imageInfo = {
                LivePhotoImageInfo("IMG_20241202_231819.jpg", "DCIM/Camera/", stamp(2024, 12, 2, 23, 18, 19))
            },
            liveVideoInfos = {
                scans++
                if (scans == 1) throw IllegalStateException("transient provider failure")
                listOf(LivePhotoVideoInfo("DCIM/Camera/", stamp(2024, 12, 2, 23, 18, 19)))
            }
        )

        assertFalse(guard.isLivePhotoCover("uri-a"))
        assertTrue(guard.isLivePhotoCover("uri-b"))
        assertEquals(2, scans)
    }

    @Test
    fun missingImageInfoIsNotCachedAsNotACover() = runBlocking {
        var imageQueries = 0
        val guard = LivePhotoPairGuard(
            imageInfo = {
                imageQueries++
                if (imageQueries == 1) {
                    null
                } else {
                    LivePhotoImageInfo(
                        "IMG_20241202_231819.jpg",
                        "DCIM/Camera/",
                        stamp(2024, 12, 2, 23, 18, 19)
                    )
                }
            },
            liveVideoInfos = {
                listOf(LivePhotoVideoInfo("DCIM/Camera/", stamp(2024, 12, 2, 23, 18, 19)))
            }
        )

        assertFalse(guard.isLivePhotoCover("uri-a"))
        assertTrue(guard.isLivePhotoCover("uri-a"))
        assertEquals(2, imageQueries)
    }

    @Test
    fun cancellationIsNotSwallowed() = runBlocking {
        val guard = LivePhotoPairGuard(
            imageInfo = { null },
            liveVideoInfos = { throw CancellationException("scope cancelled") }
        )

        val thrown = try {
            guard.isLivePhotoCover("uri-a")
            null
        } catch (cancellation: CancellationException) {
            cancellation
        }

        assertNotNull(thrown)
    }

    @Test
    fun matchingCoverInSameFolderIsProtected() = runBlocking {
        val cover = LivePhotoImageInfo(
            "IMG_20241202_231819.jpg",
            "DCIM/Camera/",
            stamp(2024, 12, 2, 23, 18, 19)
        )
        val companion = LivePhotoVideoInfo("DCIM/Camera/", stamp(2024, 12, 2, 23, 18, 19))
        val guard = LivePhotoPairGuard(
            imageInfo = { cover },
            liveVideoInfos = { listOf(companion) }
        )

        assertTrue(guard.isLivePhotoCover("content://media/external_primary/images/media/1"))
    }

    @Test
    fun companionWithinToleranceStillMatches() = runBlocking {
        val cover = LivePhotoImageInfo(
            "IMG_20241202_231819.jpg",
            "DCIM/Camera/",
            stamp(2024, 12, 2, 23, 18, 19)
        )
        val guard = LivePhotoPairGuard(
            imageInfo = { cover },
            liveVideoInfos = { listOf(LivePhotoVideoInfo("DCIM/Camera/", stamp(2024, 12, 2, 23, 18, 21))) }
        )

        assertTrue(guard.isLivePhotoCover("content://media/external_primary/images/media/1"))
    }

    @Test
    fun companionOutsideToleranceDoesNotMatch() = runBlocking {
        val cover = LivePhotoImageInfo(
            "IMG_20241202_231819.jpg",
            "DCIM/Camera/",
            stamp(2024, 12, 2, 23, 18, 19)
        )
        val guard = LivePhotoPairGuard(
            imageInfo = { cover },
            liveVideoInfos = { listOf(LivePhotoVideoInfo("DCIM/Camera/", stamp(2024, 12, 2, 23, 18, 23))) }
        )

        assertFalse(guard.isLivePhotoCover("content://media/external_primary/images/media/1"))
    }

    @Test
    fun companionInAnotherFolderDoesNotMatch() = runBlocking {
        val cover = LivePhotoImageInfo(
            "IMG_20241202_231819.jpg",
            "DCIM/Camera/",
            stamp(2024, 12, 2, 23, 18, 19)
        )
        val guard = LivePhotoPairGuard(
            imageInfo = { cover },
            liveVideoInfos = {
                listOf(LivePhotoVideoInfo("Movies/", stamp(2024, 12, 2, 23, 18, 19)))
            }
        )

        assertFalse(guard.isLivePhotoCover("content://media/external_primary/images/media/1"))
    }

    @Test
    fun unknownFoldersStillMatch() = runBlocking {
        val cover = LivePhotoImageInfo("IMG_20241202_231819.jpg", null, stamp(2024, 12, 2, 23, 18, 19))
        val guard = LivePhotoPairGuard(
            imageInfo = { cover },
            liveVideoInfos = { listOf(LivePhotoVideoInfo(null, stamp(2024, 12, 2, 23, 18, 19))) }
        )

        assertTrue(guard.isLivePhotoCover("content://media/external_primary/images/media/1"))
    }

    @Test
    fun nonCameraPhotoIsNeverAcover() = runBlocking {
        val guard = LivePhotoPairGuard(
            imageInfo = {
                LivePhotoImageInfo(
                    "Screenshot_20261026_121308.jpg",
                    "Pictures/Screenshots/",
                    stamp(2024, 12, 2, 23, 18, 19)
                )
            },
            liveVideoInfos = { listOf(LivePhotoVideoInfo("Pictures/Screenshots/", stamp(2024, 12, 2, 23, 18, 19))) }
        )

        assertFalse(guard.isLivePhotoCover("content://media/external_primary/images/media/2"))
    }

    @Test
    fun noCompanionsMeansNotACover() = runBlocking {
        val guard = LivePhotoPairGuard(imageInfo = { null }, liveVideoInfos = { emptyList() })

        assertFalse(guard.isLivePhotoCover("content://media/external_primary/images/media/3"))
    }

    @Test
    fun companionQueryFailureDegradesToNotACover() = runBlocking {
        val guard = LivePhotoPairGuard(
            imageInfo = {
                LivePhotoImageInfo("IMG_20241202_231819.jpg", "DCIM/Camera/", stamp(2024, 12, 2, 23, 18, 19))
            },
            liveVideoInfos = { throw SecurityException("no video access") }
        )

        assertFalse(guard.isLivePhotoCover("content://media/external_primary/images/media/4"))
    }

    @Test
    fun companionListIsCachedForTheTtl() = runBlocking {
        var now = 1_000L
        var videoQueries = 0
        val guard = LivePhotoPairGuard(
            imageInfo = {
                LivePhotoImageInfo("IMG_20241202_231819.jpg", "DCIM/Camera/", stamp(2024, 12, 2, 23, 18, 19))
            },
            liveVideoInfos = {
                videoQueries++
                listOf(LivePhotoVideoInfo("DCIM/Camera/", stamp(2024, 12, 2, 23, 18, 19)))
            },
            clock = { now }
        )

        assertTrue(guard.isLivePhotoCover("uri-a"))
        assertTrue(guard.isLivePhotoCover("uri-b"))
        assertEquals(1, videoQueries)

        now += 30_001
        assertTrue(guard.isLivePhotoCover("uri-c"))
        assertEquals(2, videoQueries)
    }

    @Test
    fun coverVerdictIsCachedPerUri() = runBlocking {
        var imageQueries = 0
        val guard = LivePhotoPairGuard(
            imageInfo = {
                imageQueries++
                LivePhotoImageInfo("IMG_20241202_231819.jpg", "DCIM/Camera/", stamp(2024, 12, 2, 23, 18, 19))
            },
            liveVideoInfos = { listOf(LivePhotoVideoInfo("DCIM/Camera/", stamp(2024, 12, 2, 23, 18, 19))) }
        )

        assertTrue(guard.isLivePhotoCover("uri-a"))
        assertTrue(guard.isLivePhotoCover("uri-a"))
        assertEquals(1, imageQueries)
    }
}
