package app.sweepphoto.media

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Huawei/HarmonyOS 4.x stores a "动态照片" (live photo) as a **cover JPEG + separate companion
 * video**: `DCIM/Camera/IMG_yyyyMMdd_HHmmss.jpg` plus `lv_<id>_<yyyyMMddHHmmss>.mp4` in the same
 * folder. The deletion flow only handles images, so deleting such a cover would leave the motion
 * video behind (and silently lose the live photo). This guard detects the pair so the cover can be
 * kept protected instead.
 *
 * Parsing is separated from MediaStore access: [LivePhotoCaptureClock] converts the known filename
 * stamps to local wall-clock epoch seconds and [LivePhotoPairGuard] matches them against the cover's
 * capture time; the caller supplies the two bounded queries.
 */
internal data class LivePhotoImageInfo(
    val displayName: String?,
    val relativePath: String?,
    val capturedAtSeconds: Long?
)

internal data class LivePhotoVideoInfo(
    val relativePath: String?,
    val capturedAtSeconds: Long
)

/** Filename timestamp parsing shared by the MediaStore queries (pure, unit-tested). */
internal object LivePhotoCaptureClock {

    /** Camera covers are named `IMG_20241202_231819.jpg` (local wall clock). */
    private val IMAGE_NAME = Regex("""^IMG_(\d{8})_(\d{6})""")

    /** HarmonyOS companions are named `lv_<id>_20241202231819.mp4`. */
    private val VIDEO_NAME = Regex("""_(\d{14})\.\w+$""")

    fun imageCapturedAtSeconds(
        displayName: String?,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Long? = parse(IMAGE_NAME.find(displayName.orEmpty()), zoneId)

    fun videoCapturedAtSeconds(
        displayName: String?,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Long? = parse(VIDEO_NAME.find(displayName.orEmpty()), zoneId)

    private fun parse(match: MatchResult?, zoneId: ZoneId): Long? {
        val digits = match?.groupValues?.drop(1)?.joinToString("") ?: return null
        if (digits.length != 14) return null
        return runCatching {
            LocalDateTime.of(
                digits.substring(0, 4).toInt(),
                digits.substring(4, 6).toInt(),
                digits.substring(6, 8).toInt(),
                digits.substring(8, 10).toInt(),
                digits.substring(10, 12).toInt(),
                digits.substring(12, 14).toInt()
            ).atZone(zoneId).toEpochSecond()
        }.getOrNull()
    }
}

/**
 * Matches a candidate cover image against known HarmonyOS live-photo companion videos.
 *
 * A photo is treated as a live-photo cover only when all of these hold: its name looks like a
 * camera cover (`IMG_...`), its capture time is known, and a companion video in the same folder has
 * a capture stamp within [TOLERANCE_SECONDS]. Failing closed (returning false) keeps normal camera
 * photos deletable; the caller combines this with the format inspection. The companion list is
 * cached for [cacheTtlMs] because the video table is scanned instead of queried per photo.
 */
internal class LivePhotoPairGuard(
    private val imageInfo: suspend (uri: String) -> LivePhotoImageInfo?,
    private val liveVideoInfos: suspend () -> List<LivePhotoVideoInfo>?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val cacheTtlMs: Long = 30_000
) {
    private enum class Verdict { COVER, NOT_COVER, UNKNOWN }

    private val mutex = Mutex()
    private val knownCovers = HashMap<String, Verdict>()
    private var videosCachedAt: Long? = null
    private var cachedVideos: List<LivePhotoVideoInfo> = emptyList()

    suspend fun isLivePhotoCover(uri: String): Boolean = mutex.withLock {
        knownCovers[uri]?.let { return@withLock it == Verdict.COVER }
        val verdict = resolve(uri)
        // Only verified verdicts are cached; an unreadable table/row must be retried next time so
        // a transient MediaStore/query failure can never permanently unlock a live-photo cover.
        if (verdict != Verdict.UNKNOWN) {
            if (knownCovers.size >= MAX_CACHED_VERDICTS) knownCovers.clear()
            knownCovers[uri] = verdict
        }
        verdict == Verdict.COVER
    }

    private suspend fun resolve(uri: String): Verdict {
        // Check the companion list first: without live photos there is nothing to protect and the
        // per-image MediaStore query can be skipped entirely. A failed scan stays UNKNOWN.
        val videos = videos() ?: return Verdict.UNKNOWN
        if (videos.isEmpty()) return Verdict.NOT_COVER
        val image = try {
            imageInfo(uri)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            return Verdict.UNKNOWN
        } ?: return Verdict.UNKNOWN
        val name = image.displayName
        if (name == null || !name.startsWith("IMG_")) return Verdict.NOT_COVER
        val capturedSeconds = image.capturedAtSeconds ?: return Verdict.NOT_COVER
        val matched = videos.any { video ->
            video.capturedAtSeconds in (capturedSeconds - TOLERANCE_SECONDS)..
                (capturedSeconds + TOLERANCE_SECONDS) &&
                sameFolder(image.relativePath, video.relativePath)
        }
        return if (matched) Verdict.COVER else Verdict.NOT_COVER
    }

    /**
     * Companion videos, or null when the query failed this time (the caller must not cache a
     * negative result). Cancellation is never swallowed.
     */
    private suspend fun videos(): List<LivePhotoVideoInfo>? {
        val now = clock()
        val cachedAt = videosCachedAt
        if (cachedAt != null && now - cachedAt in 0 until cacheTtlMs) return cachedVideos
        val fetched = try {
            liveVideoInfos()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            null
        }
        if (fetched == null) return null
        cachedVideos = fetched
        videosCachedAt = now
        return fetched
    }

    private fun sameFolder(imagePath: String?, videoPath: String?): Boolean =
        imagePath == null || videoPath == null || imagePath == videoPath

    private companion object {
        /** Cover key frame and companion video start can differ by a couple of seconds. */
        const val TOLERANCE_SECONDS = 2L

        /** Bounded verdict cache (a library is thousands of photos; keep memory flat). */
        const val MAX_CACHED_VERDICTS = 4096
    }
}

/**
 * Deletion-gate combination used by `AppContainer`: a static camera JPEG that is the cover of a
 * HarmonyOS live photo is reported as a motion photo (protected), so the companion `lv_*.mp4` can
 * never be orphaned. Non-camera formats and already-protected verdicts are returned unchanged.
 */
internal suspend fun guardedFormatInspection(
    inspection: FormatInspection,
    uri: String,
    isLivePhotoCover: suspend (uri: String) -> Boolean
): FormatInspection {
    val coverCandidate = inspection.format == DetectedImageFormat.STATIC_JPEG ||
        inspection.format == DetectedImageFormat.STATIC_JPEG_TRAILER
    return if (coverCandidate && isLivePhotoCover(uri)) {
        FormatInspection(DetectedImageFormat.MOTION_JPEG)
    } else {
        inspection
    }
}
