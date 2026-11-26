package app.sweepphoto.analysis

import android.content.Context
import com.google.mediapipe.framework.image.ByteBufferImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imageembedder.ImageEmbedder
import java.nio.ByteBuffer

/**
 * MobileNetV3-large image embedder via MediaPipe tasks-vision 1.0.0 (CPU, IMAGE mode, L2-normalized,
 * non-quantized). Input is the packed RGB8 1024 image produced by the native transform.
 *
 * The MediaPipe SDK logger creates its own local DataTransport client; the app does not request
 * network access and D4 verifies offline startup/inference separately.
 */
class EmbeddingEngine(context: Context) : AutoCloseable {

    private val embedder: ImageEmbedder = ImageEmbedder.createFromOptions(
        context,
        ImageEmbedder.ImageEmbedderOptions.builder()
            .setBaseOptions(
                BaseOptions.builder()
                    .setModelAssetBuffer(AssetModels.map(context, AnalysisVersions.LARGE_MODEL_ASSET))
                    .setDelegate(Delegate.CPU)
                    .build()
            )
            .setRunningMode(RunningMode.IMAGE)
            .setL2Normalize(true)
            .setQuantize(false)
            .build()
    )

    fun embed(rgb: ByteArray, width: Int, height: Int): FloatArray {
        val packedRowBytes = width * 3
        val stride = (packedRowBytes + 3) and 3.inv()
        val buffer = ByteBuffer.allocateDirect(stride * height)
        for (y in 0 until height) {
            buffer.put(rgb, y * packedRowBytes, packedRowBytes)
            for (pad in packedRowBytes until stride) buffer.put(0)
        }
        buffer.rewind()
        val prepared = ByteBufferImageBuilder(buffer, width, height, MPImage.IMAGE_FORMAT_RGB).build()
        prepared.use { image ->
            val result = embedder.embed(image)
            val vector = result.embeddingResult().embeddings()[0].floatEmbedding()
            check(vector.size == EMBEDDING_SIZE) { "Unexpected embedding size ${vector.size}" }
            for (value in vector) check(value.isFinite()) { "Non-finite embedding" }
            return vector
        }
    }

    override fun close() = embedder.close()

    private companion object {
        const val EMBEDDING_SIZE = 1280
    }
}
