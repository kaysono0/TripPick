package app.sweepphoto.data.workspace

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Little-endian float32 BLOB codec for `photo_features.embedding` / `nimaDistribution`
 * (D5_HANDOFF §4). The encoding is the platform's canonical float32 layout and never changes
 * numerically: it only converts between Room BLOBs and the pipeline's FloatArray values.
 */
internal object FeatureCodec {

    fun encode(values: FloatArray): ByteArray {
        val buffer = ByteBuffer.allocate(values.size * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.asFloatBuffer().put(values)
        return buffer.array()
    }

    /** Returns null for null/empty/misaligned BLOBs so a corrupted cache row is re-analysed. */
    fun decode(bytes: ByteArray?): FloatArray? {
        if (bytes == null || bytes.isEmpty() || bytes.size % Float.SIZE_BYTES != 0) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val values = FloatArray(bytes.size / Float.SIZE_BYTES)
        buffer.asFloatBuffer().get(values)
        return values
    }
}
