package app.sweepphoto.data.workspace

import app.sweepphoto.analysis.AnalysisVersions
import app.sweepphoto.data.db.MediaItemEntity
import java.util.Locale

/**
 * Stable keys shared by the data/controller layer (D5_HANDOFF §3/§4).
 *
 * [scopeKey] invalidates cached groups when the date range, similarity, algorithm or model
 * version changes; [sourceRevision] detects a changed source file before a save is committed.
 */
internal object WorkspaceKeys {

    fun scopeKey(scope: AnalysisScope): String = buildString {
        append("range:")
        append(scope.startDateKey)
        append("..")
        append(scope.endDateKey)
        append("|sim:")
        append(String.format(Locale.ROOT, "%.2f", scope.similarity))
        append("|analysis:")
        append(AnalysisVersions.ANALYSIS_VERSION)
        append("|model:")
        append(AnalysisVersions.MODEL_VERSION)
    }

    /**
     * `generationModified ?: providerVersion` (HANDOFF §3); when both are absent, fall back to
     * values that still change if the file changes (size/taken timestamp).
     */
    fun sourceRevision(item: MediaItemEntity): String =
        item.generationModified ?: item.providerVersion ?: "size:${item.sizeBytes};taken:${item.takenAtMs}"

    fun mediaKey(volumeName: String, mediaId: Long): String = "$volumeName:$mediaId"
}
