package app.sweepphoto.analysis

/**
 * Stable reference to a photo. [uri] is the production content URI; [localFile] is used only by
 * the local golden harness so the same pipeline can run on probe fixtures.
 */
data class PhotoRef(
    val volumeName: String,
    val mediaId: Long,
    val uri: String,
    val sourceRevision: String,
    val localFile: String? = null
) {
    val mediaKey: String get() = "$volumeName:$mediaId"
}

/** Cache unit for analysis; the Room entity is written in D5. */
data class PhotoFeature(
    val photo: PhotoRef,
    val largeWidth: Int,
    val largeHeight: Int,
    val embedding: FloatArray,
    val nimaDistribution: FloatArray,
    val nimaMean: Double,
    val modelVersion: String,
    val analysisVersion: Int,
    val decodeMs: Double,
    val preprocessMs: Double,
    val embedMs: Double,
    val nimaMs: Double,
    /** S5 internal Phase A exposure statistics; never used for ranking/recommendation/UI. */
    val exposure: ExposureEvidence? = null
)

/**
 * Intermediate values kept for golden verification and diagnostics. They are deliberately not
 * persisted as analysis cache: only [PhotoFeature] is a cache unit (D5).
 */
data class AnalysisDiagnostics(
    /** Source EXIF orientation (1–8); ImageDecoder already applied it before the native transform. */
    val sourceOrientation: Int,
    /** Bounds-reported source dimensions. */
    val sourceWidth: Int,
    val sourceHeight: Int,
    /** Decoded (already oriented, 1536-bounded) bitmap dimensions. */
    val decodedWidth: Int,
    val decodedHeight: Int,
    val sourceColorSpace: String,
    val sourceIccSha256: String?,
    val decodePath: String,
    val largeInputSha256: String,
    val nimaInputSha256: String
)

sealed interface AnalysisFailure {
    data object PermissionLost : AnalysisFailure
    data object SourceMissing : AnalysisFailure
    data object SourceChanged : AnalysisFailure
    data object UnsupportedFormat : AnalysisFailure
    data class DecodeFailed(val message: String) : AnalysisFailure
    data class ModelUnavailable(val message: String) : AnalysisFailure
    data class Unexpected(val message: String) : AnalysisFailure
}

sealed interface AnalysisResult {
    data class Success(
        val feature: PhotoFeature,
        val diagnostics: AnalysisDiagnostics
    ) : AnalysisResult

    data class Failure(val photo: PhotoRef, val error: AnalysisFailure) : AnalysisResult
}

/** One similar group; [photoKeys] are stable `PhotoRef.mediaKey` values (fixture IDs in harness). */
data class SimilarGroup(
    val groupId: String,
    val photoKeys: List<String>
)
