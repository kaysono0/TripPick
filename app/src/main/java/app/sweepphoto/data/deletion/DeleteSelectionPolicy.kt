package app.sweepphoto.data.deletion

/**
 * Pure delete-first selection rules (ADR-0009 §3, DELETE_FIRST_HANDOFF §选择策略).
 *
 * The selection itself is transient UI state; this object only decides which photos the two group
 * header actions select. It never writes the database and never represents delete authorisation —
 * the S15 review + system confirmation remain the only deletion confirmation.
 */
data class SelectionPhotoFacts(
    val mediaKey: String,
    /** False for protected / unavailable / changed photos: they can never be auto-selected. */
    val deletable: Boolean
)

data class SelectionGroupFacts(
    val groupId: String,
    val photos: List<SelectionPhotoFacts>,
    /** Stable mediaKey of the recommended-keep photo; null when the group has no valid recommendation. */
    val recommendedMediaKey: String?
)

object DeleteSelectionPolicy {

    /**
     * Group "自动挑选": select deletable photos except the recommended one.
     * A group without a recommendation selects nothing — the app must not guess a delete candidate.
     * Protected/unavailable photos are never selected, even when they are not recommended.
     */
    fun autoSelect(group: SelectionGroupFacts): Set<String> {
        val recommended = group.recommendedMediaKey ?: return emptySet()
        return group.photos.asSequence()
            .filter { it.deletable && it.mediaKey != recommended }
            .map { it.mediaKey }
            .toCollection(LinkedHashSet())
    }

    /** Group "保留所有": clear the whole group selection (all photos are kept). */
    fun keepAll(): Set<String> = emptySet()

    /**
     * Global "自动挑选": apply [autoSelect] to every group. Groups without a recommendation
     * contribute nothing; a partial application is never treated as a full delete authorisation.
     */
    fun autoSelectAll(groups: List<SelectionGroupFacts>): Set<String> =
        groups.flatMapTo(LinkedHashSet()) { autoSelect(it) }
}
