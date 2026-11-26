package app.sweepphoto.analysis

/**
 * Analysis contract constants. Bump [ANALYSIS_VERSION] whenever decoding/preprocessing,
 * embeddings, NIMA or grouping change in a way that invalidates cached features.
 *
 * Version 2 (ADR-0026): NIMA samples full-resolution sRGB strips via [app.sweepphoto.media.FullResNimaSampler]
 * instead of the 1536 pre-scaled bitmap.
 */
object AnalysisVersions {
    const val ANALYSIS_VERSION = 2

    /** Encoder long edge used before the fixed 1024 analysis image (ADR-0001). */
    const val DECODE_TARGET_EDGE = 1536

    /** Max edge of the sRGB analysis image consumed by the embedding model. */
    const val ANALYSIS_EDGE = 1024

    const val NIMA_SIDE = 224

    /** Cosine similarity for complete-link grouping (probe B baseline). */
    const val SIMILARITY_THRESHOLD = 0.60f

    const val EMBEDDING_MODEL = "mediapipe-mobilenet-v3-large-11af3c56"
    const val NIMA_MODEL = "litert-nima-2b840d61"
    const val MODEL_VERSION = "$EMBEDDING_MODEL+$NIMA_MODEL"

    const val LARGE_MODEL_ASSET = "models/mobilenet_v3_large.tflite"
    const val NIMA_MODEL_ASSET = "models/nima.tflite"
    const val FACE_LANDMARKER_ASSET = "models/face_landmarker.task"
    const val BLAZEFACE_FULL_RANGE_ASSET = "models/blaze_face_full_range.tflite"
    const val BLAZEFACE_MODEL = "mediapipe-blazeface-full-range-3698b18f"
    const val SRGB_PROFILE_ASSET = "analysis/srgb.icc"
}
