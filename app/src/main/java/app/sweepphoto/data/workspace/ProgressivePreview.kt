package app.sweepphoto.data.workspace

import app.sweepphoto.analysis.GroupingEngine
import app.sweepphoto.analysis.SimilarGroup
import app.sweepphoto.data.db.MediaItemEntity

/**
 * One photo's grouping/scoring facts while the scope analysis is still running (analysis order kept
 * by the caller's map). The final persistence path reuses the same values.
 */
internal data class AnalysedPhoto(val embedding: FloatArray, val nimaMean: Double?)

/**
 * ADR-0016 progressive preview: publishes the similar groups formed by the photos analysed so far,
 * so the workspace fills in while the scope is still being processed instead of waiting for the
 * whole range.
 *
 * The grouping input is exactly the final one: all successfully analysed photos, keys sorted, the
 * same [GroupingEngine] and threshold. The last preview therefore equals the persisted grouping for
 * the same photo set, so switching to Ready does not reshuffle or re-key the list. Only the display
 * mapping (multi-photo filter, pending-deletion filter, recommendation, sort order) is preview
 * specific; it mirrors `WorkspaceRepository.buildGroupRows` + `WorkspaceAssembly.buildGroups`.
 */
internal object ProgressivePreview {

    /** Newest capture day first, stable within a day by groupId (same order as WorkspaceAssembly). */
    private val groupOrder: Comparator<WorkspaceGroup> =
        compareByDescending<WorkspaceGroup> { it.day }.thenBy { it.groupId }

    /**
     * @param analysed successfully analysed photos of the current run, in analysis order.
     * @param itemsByKey scope photos (MediaStore metadata) used to build the tiles.
     * @param pendingKeys ADR-0010 staged-for-deletion photos; they leave the preview immediately as
     *   soon as they are visible, matching the persisted-group assembly.
     */
    fun buildGroups(
        analysed: Map<String, AnalysedPhoto>,
        itemsByKey: Map<String, MediaItemEntity>,
        pendingKeys: Set<String>,
        threshold: Float
    ): List<WorkspaceGroup> {
        if (analysed.size < 2) return emptyList()
        val keys = analysed.keys.sorted()
        return fromRecords(
            records = GroupingEngine.group(keys, keys.map { analysed.getValue(it).embedding }, threshold),
            analysed = analysed,
            itemsByKey = itemsByKey,
            pendingKeys = pendingKeys
        )
    }

    /**
     * The same display mapping applied to an already computed grouping. The controller uses this to
     * show the exact final membership while the eye/blur pass runs, without paying for a second full
     * regrouping of the scope.
     */
    fun fromRecords(
        records: List<SimilarGroup>,
        analysed: Map<String, AnalysedPhoto>,
        itemsByKey: Map<String, MediaItemEntity>,
        pendingKeys: Set<String>
    ): List<WorkspaceGroup> {
        val groups = ArrayList<WorkspaceGroup>()
        for (record in records) {
            if (record.photoKeys.size < 2) continue
            val photos = record.photoKeys.mapNotNull { key ->
                if (key in pendingKeys) return@mapNotNull null
                itemsByKey[key]?.let { item ->
                    WorkspacePhoto(
                        volumeName = item.volumeName,
                        mediaId = item.mediaId,
                        uri = item.uri,
                        sourceRevision = WorkspaceKeys.sourceRevision(item),
                        dateKey = item.dateKey
                    )
                }
            }
            // A group can only be shown while at least two of its members are still visible.
            if (photos.size < 2) continue
            val visibleMediaIds = photos.mapTo(HashSet()) { it.mediaId }
            // Same recommendation rule as the persisted buildGroupRows: highest NIMA mean within the
            // group, ties by stable key; a staged member never becomes the visible recommendation.
            val recommendation = record.photoKeys.mapNotNull { key ->
                analysed[key]?.nimaMean?.let { mean -> key to mean }
            }.sortedWith(
                compareByDescending<Pair<String, Double>> { it.second }.thenBy { it.first }
            ).firstOrNull()
            val recommendedMediaId = recommendation
                ?.first
                ?.let { itemsByKey[it]?.mediaId }
                ?.takeIf { id -> id in visibleMediaIds }
            groups += WorkspaceGroup(
                groupId = record.groupId,
                day = photos.maxOf { it.dateKey },
                photos = photos,
                recommendedMediaId = recommendedMediaId,
                confidence = recommendation?.second?.toFloat(),
                state = WorkspaceGroupState.PENDING
            )
        }
        return groups.sortedWith(groupOrder)
    }
}

/**
 * ADR-0016 publish cadence. The controller re-groups the whole analysed prefix on every publish, so
 * the interval grows geometrically with the analysed count and is then stretched by the measured
 * cost of the previous publish. A publish that would eat too much of the analysis wall-clock stops
 * progressive publishing for the run: the already visible groups stay and the final grouping fills
 * the rest.
 */
internal object ProgressivePublishPolicy {

    /** Publish the first two analysed photos (the smallest possible group). */
    const val FIRST_PUBLISH_AT = 2

    /** Below this many analysable photos a progressive preview is not worth its overhead. */
    const val MIN_PROGRESSIVE_ANALYSIS_PHOTOS = 8

    /** The analysable set must also cover at least this share (1/N) of the scope photos. */
    const val PROGRESSIVE_TAIL_SHARE_DIVISOR = 5

    /**
     * ADR-0016/ADR-0024: arm the progressive preview when the photos that can already be grouped
     * (cached features) plus the ones still to decode are a meaningful share of the scope. Keying the
     * gate on the decode tail alone hid the cached-prefix case: a re-entered, fully cached scope went
     * straight to the eye/blur pass with an empty list and only a spinner until Ready.
     */
    fun shouldArm(expectedTotalCount: Int, analysedCount: Int, pendingCount: Int): Boolean =
        analysedCount + pendingCount >= maxOf(
            MIN_PROGRESSIVE_ANALYSIS_PHOTOS,
            expectedTotalCount / PROGRESSIVE_TAIL_SHARE_DIVISOR
        )

    /** Never publish more often than this while the cost is negligible. */
    const val MIN_PUBLISH_GAP = 3

    /** Progressive grouping may use at most ~8% of the analysis wall-clock in total. */
    const val COST_BUDGET_FRACTION = 0.08

    /** One publish may use at most ~5% of the analysis wall-clock. */
    const val SINGLE_PUBLISH_BUDGET_FRACTION = 0.05

    const val MAX_SINGLE_PUBLISH_COST_MS = 2_500L
    const val MIN_SINGLE_PUBLISH_BUDGET_MS = 800L

    fun isDue(analysedCount: Int, nextAt: Int, disabled: Boolean): Boolean =
        !disabled && analysedCount >= nextAt

    /**
     * @return analysed-photo gap before the next publish, or null when this run stops publishing
     *   progressively (a single regroup would be too expensive relative to the whole analysis).
     */
    fun nextGap(
        analysedCount: Int,
        costMs: Long,
        expectedTotalCount: Int,
        expectedTotalMs: Long
    ): Int? {
        if (expectedTotalCount <= 0 || expectedTotalMs <= 0) {
            return maxOf(MIN_PUBLISH_GAP, analysedCount / 2)
        }
        val singleBudget = maxOf(
            MIN_SINGLE_PUBLISH_BUDGET_MS,
            (expectedTotalMs * SINGLE_PUBLISH_BUDGET_FRACTION).toLong()
        )
        if (costMs > minOf(MAX_SINGLE_PUBLISH_COST_MS, singleBudget)) return null
        val ratioGap = maxOf(MIN_PUBLISH_GAP, analysedCount / 2)
        // Rough budget guard: with `cost(N)` regrouping, publishing every `gap` photos costs about
        // cost(N) * N / gap over the run; keep that under COST_BUDGET_FRACTION of the wall-clock.
        val budgetGap = (costMs.toDouble() * expectedTotalCount /
            (COST_BUDGET_FRACTION * expectedTotalMs)).toInt()
        return maxOf(ratioGap, budgetGap)
    }
}
