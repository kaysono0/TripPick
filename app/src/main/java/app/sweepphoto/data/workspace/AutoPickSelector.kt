package app.sweepphoto.data.workspace

/**
 * D4 auto-pick semantics (INTERACTION_SPEC §1.1): take the first N groups of K in list order,
 * never touch R/T/P, never cover single-photo groups, never fabricate a recommendation, and apply
 * everything when K < N.
 *
 * Pure: the caller writes the returned groups into the in-memory draft only (no DB, no decode).
 */
internal object AutoPickSelector {

    data class Selection(
        val groupIds: List<String>,
        /** K before this call. */
        val available: Int,
        val message: String?
    )

    fun select(
        groups: List<WorkspaceGroup>,
        draft: Map<String, Set<Long>>,
        analyzingGroups: Int,
        requested: Int
    ): Selection {
        val candidates = groups.filter { group ->
            group.photos.size > 1 &&
                group.state == WorkspaceGroupState.PENDING &&
                group.recommendedMediaId != null &&
                group.groupId !in draft
        }
        val available = candidates.size
        val take = requested.coerceIn(0, available)
        val picked = candidates.take(take).map { it.groupId }
        val message = when {
            picked.isEmpty() && available == 0 -> when {
                analyzingGroups > 0 -> "暂无可自动挑选的组，剩余 $analyzingGroups 组分析中"
                else -> "没有可自动挑选的组"
            }
            picked.size < requested -> buildString {
                append("已采用 ${picked.size} 组（可挑选仅 $available 组）")
                if (analyzingGroups > 0) append("，剩余 $analyzingGroups 组分析中")
            }
            else -> null
        }
        return Selection(picked, available, message)
    }
}
