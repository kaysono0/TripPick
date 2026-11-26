package app.sweepphoto.data.workspace

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FeatureCodecTest {

    @Test
    fun roundTripsFloatArrays() {
        val values = floatArrayOf(0f, 1f, -1.5f, 0.60f, Float.MAX_VALUE, Float.MIN_VALUE)

        val decoded = FeatureCodec.decode(FeatureCodec.encode(values))

        assertArrayEquals(values, decoded!!, 0f)
    }

    @Test
    fun encodesLittleEndianFloat32() {
        // 1.0f = 0x3F800000, 0.60f = 0x3F19999A -> little-endian byte order.
        val bytes = FeatureCodec.encode(floatArrayOf(1.0f, 0.60f))

        assertEquals(8, bytes.size)
        assertEquals(listOf<Byte>(0x00, 0x00, 0x80.toByte(), 0x3F, 0x9A.toByte(), 0x99.toByte(), 0x19, 0x3F), bytes.toList())
    }

    @Test
    fun rejectsNullEmptyAndMisalignedBlobs() {
        assertNull(FeatureCodec.decode(null))
        assertNull(FeatureCodec.decode(ByteArray(0)))
        assertNull(FeatureCodec.decode(ByteArray(3)))
        assertNull(FeatureCodec.decode(ByteArray(6)))
    }
}
