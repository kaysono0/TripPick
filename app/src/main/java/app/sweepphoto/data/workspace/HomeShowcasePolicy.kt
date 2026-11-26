package app.sweepphoto.data.workspace

import kotlin.math.max
import kotlin.math.min

/**
 * Home cover showcase selection (SWP-001-20261026-29).
 *
 * The home card's photo fan rotates through photos that look good, using values that are **already
 * cached** — no additional analysis is triggered:
 *  - every similar group's recommended ("best of the group") photo gets priority, because it won a
 *    within-group comparison;
 *  - the highest cached NIMA means in scope fill the rest (single photos included);
 *  - before the first analysis (first install / cold cache) the most recent in-scope photos are
 *    used, so the home always renders.
 *
 * Screenshots, extremely tall/wide crops and very small images are not suitable for the square
 * cover and are filtered out. A per-day cap keeps three burst shots from filling the rotation.
 */
object HomeShowcasePolicy {

    const val MAX_PICKS = 8

    /** Cap per capture day so three near-identical burst shots cannot fill the whole rotation. */
    const val MAX_PER_DAY = 2

    /** The square cover is rendered at ~650 px; smaller sources would look soft. */
    private const val MIN_SHORT_EDGE_PX = 640

    /**
     * Crops must stay roughly square-ish. Photos copied/edited inside a known gallery bucket may be
     * tall (0.42); an ultra-tall image with no known bucket is usually a screenshot saved to the
     * storage root, so it needs the stricter 0.5.
     */
    private const val MIN_ASPECT_KNOWN_BUCKET = 0.42f
    private const val MIN_ASPECT_UNKNOWN_BUCKET = 0.5f

    private val SCREENSHOT_BUCKET_MARKERS = listOf("screenshot", "screen_shot", "截屏", "截图")

    /**
     * @param candidates cached aesthetic / group-winner candidates (any order; ranked here).
     * @param excludedMediaKeys staged-for-deletion photos must never appear on the home cover.
     * @param fallbackUris recent in-scope photos used when fewer than [maxPicks] candidates exist.
     */
    fun pick(
        candidates: List<HomeShowcaseCandidate>,
        excludedMediaKeys: Set<String>,
        fallbackUris: List<String>,
        maxPicks: Int = MAX_PICKS
    ): List<String> {
        if (maxPicks <= 0) return emptyList()
        val ordered = candidates
            .asSequence()
            .filter { it.mediaKey !in excludedMediaKeys }
            .filter { isCoverSuitable(it) }
            .distinctBy { it.mediaKey }
            .sortedWith(
                compareByDescending<HomeShowcaseCandidate> { it.groupWinner }
                    .thenByDescending { it.score }
                    .thenByDescending { it.dateKey }
            )
            .toList()
        val picked = ArrayList<String>(maxPicks)
        val pickedUris = HashSet<String>()
        val perDay = HashMap<String, Int>()
        for (candidate in ordered) {
            if (picked.size >= maxPicks) break
            if (candidate.uri in pickedUris) continue
            val dayCount = perDay[candidate.dateKey] ?: 0
            if (dayCount >= MAX_PER_DAY) continue
            picked += candidate.uri
            pickedUris += candidate.uri
            perDay[candidate.dateKey] = dayCount + 1
        }
        for (uri in fallbackUris) {
            if (picked.size >= maxPicks) break
            if (uri in pickedUris) continue
            picked += uri
            pickedUris += uri
        }
        return picked
    }

    /** Screenshots / panoramas / tiny images crop badly in the square fan; skip them. */
    fun isCoverSuitable(candidate: HomeShowcaseCandidate): Boolean {
        val bucket = candidate.bucketName?.lowercase()
        if (bucket != null && SCREENSHOT_BUCKET_MARKERS.any { bucket.contains(it) }) return false
        if (candidate.width <= 0 || candidate.height <= 0) return false
        val shortEdge = min(candidate.width, candidate.height)
        val longEdge = max(candidate.width, candidate.height)
        if (shortEdge < MIN_SHORT_EDGE_PX) return false
        val aspect = shortEdge.toFloat() / longEdge.toFloat()
        val minAspect = if (candidate.bucketName == null) {
            MIN_ASPECT_UNKNOWN_BUCKET
        } else {
            MIN_ASPECT_KNOWN_BUCKET
        }
        return aspect >= minAspect
    }

    /**
     * Keep the rotation stable within one calendar day: the same picks/scope always start from the
     * same photo, while a new day rotates the starting photo. Stops the cover from reshuffling on
     * every summary refresh yet still feels fresh day to day.
     */
    fun rotateForDay(picks: List<String>, dayKey: String, scopeKey: String): List<String> {
        if (picks.size <= 1) return picks
        val offset = (("$scopeKey|$dayKey").hashCode() and Int.MAX_VALUE) % picks.size
        if (offset == 0) return picks
        return picks.drop(offset) + picks.take(offset)
    }
}

/** One cover candidate: cached NIMA score and/or a similar-group recommendation winner. */
data class HomeShowcaseCandidate(
    val mediaKey: String,
    val uri: String,
    val dateKey: String,
    /** Cached NIMA mean; 0 when the photo was not in the fetched score window. */
    val score: Float,
    val bucketName: String? = null,
    val width: Int = 1600,
    val height: Int = 1200,
    /** True when the photo is the recommended (best-of-group) photo of a similar group. */
    val groupWinner: Boolean = false
)
