package app.sweepphoto.data.deletion

/**
 * ADR-0010 S15 restore semantics, corrected with the user on 2026-10-26: a checked tile is a delete
 * target (the × mark), so restore applies to the **unchecked** tiles that are still restorable — the
 * inverse of the old "restore selected" behaviour, which restored the photos the user had marked
 * for deletion.
 */
object PendingRestorePolicy {

    /** Restore targets = staged items that are not checked and can still be restored (KEEP). */
    fun targets(
        items: List<PendingDeletionItem>,
        selectedKeys: Set<String>
    ): List<PendingDeletionItem> =
        items.filter { it.restorable && it.mediaKey !in selectedKeys }
}
