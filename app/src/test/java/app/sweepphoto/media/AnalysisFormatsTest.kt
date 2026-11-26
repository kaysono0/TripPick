package app.sweepphoto.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression guard for the analysis format scope (ADR-0018): a PNG signature must still be accepted
 * (the first HEIF version accidentally required a 16-byte buffer to equal the 8-byte PNG signature
 * and silently rejected every PNG in the harness path), while unverified containers stay out.
 */
class AnalysisFormatsTest {

    private fun header(vararg bytes: Int): ByteArray = ByteArray(bytes.size) { bytes[it].toByte() }

    private fun heifHeader(brand: String): ByteArray =
        header(0x00, 0x00, 0x00, 0x18, 'f'.code, 't'.code, 'y'.code, 'p'.code) +
            brand.toByteArray(Charsets.US_ASCII) +
            "mif1".toByteArray(Charsets.US_ASCII)

    @Test
    fun pngSignatureIsAcceptedWithLongerHeaderBuffers() {
        val png = header(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(20)
        assertTrue(AnalysisFormats.isSupportedFileHeader(png))
        assertTrue(AnalysisFormats.isSupportedFileHeader(png.copyOf(8)))
    }

    @Test
    fun jpegSignatureIsAccepted() {
        assertTrue(AnalysisFormats.isSupportedFileHeader(header(0xFF, 0xD8, 0xFF) + ByteArray(13)))
    }

    @Test
    fun stillHeifBrandsAreAccepted() {
        for (brand in listOf("heic", "heix", "hevc", "hevx", "heim", "heis", "mif1", "msf1")) {
            assertTrue("brand $brand", AnalysisFormats.isSupportedFileHeader(heifHeader(brand)))
        }
    }

    @Test
    fun avifRawAndUnknownContainersAreRejected() {
        assertFalse(AnalysisFormats.isSupportedFileHeader(heifHeader("avif")))
        assertFalse(
            AnalysisFormats.isSupportedFileHeader(
                header(0x49, 0x49, 0x2A, 0x00) + ByteArray(12) // TIFF/RAW
            )
        )
        assertFalse(AnalysisFormats.isSupportedFileHeader(header(0x00, 0x01, 0x02)))
        assertFalse(AnalysisFormats.isSupportedFileHeader(ByteArray(0)))
    }

    @Test
    fun analysisMimeScope() {
        assertTrue(AnalysisFormats.isSupportedMime("image/jpeg"))
        assertTrue(AnalysisFormats.isSupportedMime("image/png"))
        assertTrue(AnalysisFormats.isSupportedMime("image/heif"))
        assertTrue(AnalysisFormats.isSupportedMime("IMAGE/HEIC"))
        assertFalse(AnalysisFormats.isSupportedMime("image/avif"))
        assertFalse(AnalysisFormats.isSupportedMime("image/webp"))
        assertFalse(AnalysisFormats.isSupportedMime("image/gif"))
        assertFalse(AnalysisFormats.isSupportedMime("image/heif-sequence"))
        assertFalse(AnalysisFormats.isSupportedMime(null))
    }
}
