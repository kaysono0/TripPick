package app.sweepphoto.media

import app.sweepphoto.data.db.FormatSafety
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

/**
 * Format protection is the deletion front gate (D6_HANDOFF §4/§7.1): only head+tail-verified static
 * JPEG/PNG may be deleted. Dynamic/compound/HEIF/AVIF/WebP/GIF/BMP/RAW/unknown stay protected.
 * All fixtures are synthetic byte arrays; no real photo is read or touched.
 */
class FormatInspectorTest {

    @Test
    fun staticJpegIsSafeForDeletion() {
        val inspection = FormatInspector.inspect(jpeg(segment(0xE0, "JFIF\u0000dummy".toByteArray()), segment(0xDB, ByteArray(8))))

        assertEquals(DetectedImageFormat.STATIC_JPEG, inspection.format)
        assertEquals(FormatSafety.STATIC_VERIFIED, inspection.formatSafety)
        assertTrue(inspection.isSafeForDeletion)
    }

    @Test
    fun motionPhotoJpegIsProtected() {
        val xmp = "<x:xmpmeta GCamera:MotionPhoto=\"1\" MotionPhoto_Data=\"...\"/>".toByteArray()

        val inspection = FormatInspector.inspect(jpeg(segment(0xE1, xmp)))

        assertEquals(DetectedImageFormat.MOTION_JPEG, inspection.format)
        assertEquals(FormatSafety.SPECIAL, inspection.formatSafety)
        assertFalse(inspection.isSafeForDeletion)
    }

    @Test
    fun microVideoJpegIsProtected() {
        val xmp = "<x:xmpmeta GCamera:MicroVideo=\"1\" MicroVideoOffset=\"123\"/>".toByteArray()

        assertEquals(DetectedImageFormat.MOTION_JPEG, FormatInspector.inspect(jpeg(segment(0xE1, xmp))).format)
    }

    @Test
    fun motionMarkerInTailIsProtected() {
        val xmp = "<x:xmpmeta GCamera:MotionPhoto=\"1\"/>".toByteArray()

        val inspection = FormatInspector.inspect(staticJpegHead(), tail(xmp))

        assertEquals(DetectedImageFormat.MOTION_JPEG, inspection.format)
        assertFalse(inspection.isSafeForDeletion)
    }

    @Test
    fun appendedMp4TailIsProtectedAsCompoundJpeg() {
        val appendedMp4 = tail(mp4Box("ftyp", "isom".toByteArray()), mp4Box("moov", ByteArray(24)), mp4Box("mdat", ByteArray(32)))

        val inspection = FormatInspector.inspect(staticJpegHead(), appendedMp4)

        assertEquals(DetectedImageFormat.COMPOUND_JPEG, inspection.format)
        assertEquals(FormatSafety.SPECIAL, inspection.formatSafety)
        assertFalse(inspection.isSafeForDeletion)
    }

    @Test
    fun mdatOnlyTailIsAlsoProtected() {
        val inspection = FormatInspector.inspect(staticJpegHead(), tail(mp4Box("mdat", ByteArray(24))))

        assertEquals(DetectedImageFormat.COMPOUND_JPEG, inspection.format)
    }

    @Test
    fun mpfMultiPictureJpegIsProtected() {
        val mpfApp2 = segment(0xE2, "MPF\u0000".toByteArray() + ByteArray(32))

        val inspection = FormatInspector.inspect(jpeg(mpfApp2))

        assertEquals(DetectedImageFormat.COMPOUND_JPEG, inspection.format)
        assertFalse(inspection.isSafeForDeletion)
    }

    @Test
    fun ultraHdrGainMapJpegIsProtected() {
        val xmp = "<x:xmpmeta hdr-gain-map:Version=\"1.0\"/>".toByteArray()

        val inspection = FormatInspector.inspect(jpeg(segment(0xE1, xmp)))

        assertEquals(DetectedImageFormat.COMPOUND_JPEG, inspection.format)
    }

    @Test
    fun largeIccApp2DoesNotHideAStaticJpeg() {
        // Camera JPEGs commonly carry a full ICC profile in APP2 (~65 KiB); it must not make the
        // head window look truncated. The larger bounded head still reaches the scan.
        val icc = segment(0xE2, "ICC_PROFILE\u0000".toByteArray() + ByteArray(65_000))
        val inspection = FormatInspector.inspect(jpeg(icc, segment(0xDB, ByteArray(8))))

        assertEquals(DetectedImageFormat.STATIC_JPEG, inspection.format)
        assertTrue(inspection.isSafeForDeletion)
    }


    @Test
    fun largeVendorMetadataChainIsStatic() {
        // Huawei camera JPEGs can carry 4+ full ~65,406-byte APPn segments (>260 KiB total metadata)
        // before SOS. A fixed head window would end mid-segment; the segment walker must not.
        val bytes = jpeg(
            segment(0xE5, "VENDOR\u0000".toByteArray() + ByteArray(65_406)),
            segment(0xE6, ByteArray(65_406)),
            segment(0xE7, ByteArray(65_406)),
            segment(0xE8, ByteArray(65_406))
        )
        val file = File.createTempFile("d6-large-meta", ".jpg")
        try {
            file.writeBytes(bytes)
            val inspection = FormatInspector.inspect(file)
            assertEquals(DetectedImageFormat.STATIC_JPEG, inspection.format)
            assertTrue(inspection.isSafeForDeletion)
        } finally {
            file.delete()
        }
    }

    @Test
    fun motionMarkerInsideLargeMetadataIsProtected() {
        val payload = ByteArray(65_406).also {
            "GCamera:MotionPhoto=\"1\"".toByteArray().copyInto(it, 100)
        }
        val file = File.createTempFile("d6-large-motion", ".jpg")
        try {
            file.writeBytes(jpeg(segment(0xE6, payload)))
            assertEquals(DetectedImageFormat.MOTION_JPEG, FormatInspector.inspect(file).format)
        } finally {
            file.delete()
        }
    }

    @Test
    fun mpfInsideLargeApp2IsCompound() {
        val payload = ByteArray(65_406).also {
            "MPF\u0000".toByteArray().copyInto(it, 0)
        }
        val file = File.createTempFile("d6-large-mpf", ".jpg")
        try {
            file.writeBytes(jpeg(segment(0xE2, payload)))
            assertEquals(DetectedImageFormat.COMPOUND_JPEG, FormatInspector.inspect(file).format)
        } finally {
            file.delete()
        }
    }

    @Test
    fun unreadableJpegAppSegmentIsNeverTrustedAsStatic() {
        // Header window ends before an APP1 segment could be fully read: absence of motion markers
        // is unproven, so the item must stay protected instead of becoming STATIC_JPEG.
        val truncated = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte(), 0x40, 0x00, 1, 2, 3)

        val inspection = FormatInspector.inspect(truncated)

        assertEquals(DetectedImageFormat.UNKNOWN, inspection.format)
        assertFalse(inspection.isSafeForDeletion)
    }

    @Test
    fun jpegWithoutEoiAtTheReadableEndIsNotStatic() {
        val withEoi = jpeg(segment(0xE0, "JFIF\u0000dummy".toByteArray()))
        val truncated = withEoi.copyOf(withEoi.size - 3) // drop EOI (and its leading 0xFF)

        assertEquals(DetectedImageFormat.UNKNOWN, FormatInspector.inspect(truncated).format)
    }

    @Test
    fun malformedJpegIsUnknown() {
        val malformed = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x00, 0x01, 0x02, 0x03, 0x04, 0x05)

        assertEquals(DetectedImageFormat.UNKNOWN, FormatInspector.inspect(malformed).format)
    }

    @Test
    fun jpegWhoseHeaderWindowEndsBeforeTheScanIsProtected() {
        // Complete APP0 segment but the window ends before SOS/EOI: metadata may be truncated.
        val onlyApp0 = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + segment(0xE0, "JFIF\u0000dummy".toByteArray())

        assertEquals(DetectedImageFormat.UNKNOWN, FormatInspector.inspect(onlyApp0).format)
    }

    @Test
    fun staticPngIsSafeForDeletion() {
        val inspection = FormatInspector.inspect(png("IHDR", "IDAT", "IEND"))

        assertEquals(DetectedImageFormat.STATIC_PNG, inspection.format)
        assertEquals(FormatSafety.STATIC_VERIFIED, inspection.formatSafety)
        assertTrue(inspection.isSafeForDeletion)
    }

    @Test
    fun apngIsProtected() {
        val inspection = FormatInspector.inspect(png("IHDR", "acTL", "IDAT", "IEND"))

        assertEquals(DetectedImageFormat.ANIMATED_PNG, inspection.format)
        assertEquals(FormatSafety.SPECIAL, inspection.formatSafety)
    }

    @Test
    fun pngWithoutVisibleImageDataIsUnverified() {
        assertEquals(DetectedImageFormat.UNKNOWN, FormatInspector.inspect(png("IHDR")).format)
    }

    @Test
    fun heifAndHeicContainersAreProtected() {
        assertEquals(DetectedImageFormat.HEIF, FormatInspector.inspect(isoBmff("heic", listOf("mif1"))).format)
        assertEquals(DetectedImageFormat.HEIF, FormatInspector.inspect(isoBmff("mif1", listOf("heic"))).format)
        assertEquals(FormatSafety.SPECIAL, FormatInspector.inspect(isoBmff("heic")).formatSafety)
    }

    @Test
    fun avifIsProtected() {
        assertEquals(DetectedImageFormat.AVIF, FormatInspector.inspect(isoBmff("avif", listOf("mif1"))).format)
        assertEquals(FormatSafety.SPECIAL, FormatInspector.inspect(isoBmff("avis")).formatSafety)
    }

    @Test
    fun webpGifAndBmpAreProtected() {
        assertEquals(DetectedImageFormat.WEBP, FormatInspector.inspect(webp()).format)
        assertEquals(DetectedImageFormat.GIF, FormatInspector.inspect("GIF89a".toByteArray() + ByteArray(16)).format)
        assertEquals(DetectedImageFormat.BMP, FormatInspector.inspect("BM".toByteArray() + ByteArray(20)).format)
        listOf(webp(), "GIF87a".toByteArray() + ByteArray(16)).forEach {
            assertEquals(FormatSafety.SPECIAL, FormatInspector.inspect(it).formatSafety)
        }
    }

    @Test
    fun tiffBasedRawIsProtected() {
        assertEquals(DetectedImageFormat.RAW, FormatInspector.inspect(byteArrayOf(0x49, 0x49, 0x2A, 0x00) + ByteArray(16)).format)
        assertEquals(DetectedImageFormat.RAW, FormatInspector.inspect(byteArrayOf(0x4D, 0x4D, 0x00, 0x2A) + ByteArray(16)).format)
        assertEquals(DetectedImageFormat.RAW, FormatInspector.inspect("IIRO".toByteArray() + ByteArray(16)).format)
        assertEquals(FormatSafety.SPECIAL, FormatInspector.inspect(byteArrayOf(0x49, 0x49, 0x2A, 0x00)).formatSafety)
    }

    @Test
    fun fujifilmAndCanonCr3RawAreProtected() {
        assertEquals(
            DetectedImageFormat.RAW,
            FormatInspector.inspect("FUJIFILMCCD-RAW".toByteArray() + ByteArray(16)).format
        )
        assertEquals(DetectedImageFormat.RAW, FormatInspector.inspect(isoBmff("crx ", listOf("crx "))).format)
    }

    @Test
    fun unknownAndTruncatedHeadersAreProtected() {
        assertEquals(DetectedImageFormat.UNKNOWN, FormatInspector.inspect("not an image".toByteArray()).format)
        assertEquals(DetectedImageFormat.UNKNOWN, FormatInspector.inspect(ByteArray(0)).format)
        assertEquals(DetectedImageFormat.UNKNOWN, FormatInspector.inspect(byteArrayOf(0xFF.toByte(), 0xD8.toByte())).format)
        assertEquals(FormatSafety.UNKNOWN, FormatInspector.inspect("not an image".toByteArray()).formatSafety)
        assertFalse(FormatInspector.inspect("not an image".toByteArray()).isSafeForDeletion)
    }

    @Test
    fun streamInspectsToEofWithinBoundedMemory() {
        // Large middle + appended MP4 tail: the stream fallback must see the tail even though only a
        // bounded head and tail are retained in memory.
        val huge = ByteArrayOutputStream().apply {
            write(staticJpegHead())
            write(ByteArray(200_000) { 0x11 })
            write(mp4Box("ftyp", "isom".toByteArray()))
        }.toByteArray()
        val counting = CountingInputStream(ByteArrayInputStream(huge))

        val inspection = FormatInspector.inspect(counting)

        assertEquals(DetectedImageFormat.COMPOUND_JPEG, inspection.format)
        assertEquals(huge.size, counting.readBytes)
    }

    @Test
    fun largeStaticJpegStreamStaysStatic() {
        val bytes = ByteArrayOutputStream().apply {
            write(staticJpegHead())
            write(ByteArray(200_000) { 0x11 })
            write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()
        val counting = CountingInputStream(ByteArrayInputStream(bytes))

        val inspection = FormatInspector.inspect(counting)

        assertEquals(DetectedImageFormat.STATIC_JPEG, inspection.format)
        assertTrue(counting.readBytes <= bytes.size)
    }

    @Test
    fun streamReadErrorsAreProtected() {
        val failing = object : InputStream() {
            override fun read(): Int = throw java.io.IOException("boom")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                throw java.io.IOException("boom")
        }

        assertEquals(DetectedImageFormat.UNKNOWN, FormatInspector.inspect(failing).format)
    }

    // ---------------------------------------- vendor trailers after the image EOI (real P60 formats)

    @Test
    fun huaweiTraceTrailerIsStaticJpeg() {
        // HarmonyOS camera appends its ISP trace after the image EOI (`ctrace` footer), so the file
        // does not end with FF D9. The image itself is one complete static photo (observed 1.2 KiB–
        // 100 KiB trailers on P60 files).
        val inspection = FormatInspector.inspect(jpegWithTrailer(vendorTrailer(1_200, "ctrace")))

        assertEquals(DetectedImageFormat.STATIC_JPEG_TRAILER, inspection.format)
        assertEquals(FormatSafety.STATIC_VERIFIED, inspection.formatSafety)
        assertTrue(inspection.isSafeForDeletion)
    }

    @Test
    fun huaweiDepthTrailerBeyondTheTailWindowIsStaticJpeg() {
        // Bokeh/depth photos carry up to ~372 KiB after the EOI, further back than the 64 KiB tail.
        // The seekable path must back-scan to the real EOI (bounded) instead of protecting it.
        val file = tempJpeg(jpegWithTrailer(vendorTrailer(372_000, "DepthP")))
        try {
            val inspection = FormatInspector.inspect(file)

            assertEquals(DetectedImageFormat.STATIC_JPEG_TRAILER, inspection.format)
            assertTrue(inspection.isSafeForDeletion)
        } finally {
            file.delete()
        }
    }

    @Test
    fun appendedMp4InsideVendorTrailerStaysProtected() {
        // The MP4 box sits >64 KiB from EOF, i.e. outside the fast tail scan: only the bounded
        // trailer scan after the EOI back-scan can catch it.
        val trailer = ByteArrayOutputStream().apply {
            write(ByteArray(40_000))
            write(mp4Box("ftyp", "isom".toByteArray()))
            write(ByteArray(200_000))
            write(ByteArray(4))
            write("DepthP\u0000\u0000".toByteArray(Charsets.US_ASCII))
        }.toByteArray()
        val file = tempJpeg(jpegWithTrailer(trailer))
        try {
            assertEquals(DetectedImageFormat.COMPOUND_JPEG, FormatInspector.inspect(file).format)
        } finally {
            file.delete()
        }
    }

    @Test
    fun motionMarkerInsideVendorTrailerStaysProtected() {
        // Marker >64 KiB from EOF: caught by the full trailer scan, not the fast tail scan.
        val trailer = ByteArrayOutputStream().apply {
            write(ByteArray(40_000))
            write("<x:xmpmeta GCamera:MotionPhoto=\"1\"/>".toByteArray())
            write(ByteArray(200_000))
            write(ByteArray(4))
            write("ctrace\u0000\u0000".toByteArray(Charsets.US_ASCII))
        }.toByteArray()
        val file = tempJpeg(jpegWithTrailer(trailer))
        try {
            assertEquals(DetectedImageFormat.MOTION_JPEG, FormatInspector.inspect(file).format)
        } finally {
            file.delete()
        }
    }

    @Test
    fun huaweiCameraMultiRenditionFileIsOneStaticPhoto() {
        // P60 camera files embed 2–3 extra full-resolution JPEG renditions plus EDOF/depth data and
        // finish with the known footer; they are one photo as the gallery shows it, so the whole
        // file is deletable. There is no separate media asset inside.
        val secondRendition = jpeg(segment(0xE0, "JFIF\u0000rendition".toByteArray()))
        val trailer = ByteArrayOutputStream().apply {
            write(secondRendition)
            write(ByteArray(100_000))
            write(ByteArray(4))
            write("DepthP\u0000\u0000".toByteArray(Charsets.US_ASCII))
        }.toByteArray()
        val file = tempJpeg(jpegWithTrailer(trailer))
        try {
            val inspection = FormatInspector.inspect(file)
            assertEquals(DetectedImageFormat.STATIC_JPEG_TRAILER, inspection.format)
            assertTrue(inspection.isSafeForDeletion)
        } finally {
            file.delete()
        }
    }

    @Test
    fun decoyEoiAfterAppendedMp4DoesNotHideIt() {
        // A random FF D9 inside the trailer used to be taken as the image EOI, hiding the MP4 box
        // that sits behind it. The forward scan from the scan start must find the real image EOI.
        val trailer = ByteArrayOutputStream().apply {
            write(mp4Box("ftyp", "isom".toByteArray()))
            write(ByteArray(40_000))
            write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
            write(ByteArray(40_000))
            write("DepthP\u0000\u0000".toByteArray(Charsets.US_ASCII))
        }.toByteArray()
        val file = tempJpeg(jpegWithTrailer(trailer))
        try {
            assertEquals(DetectedImageFormat.COMPOUND_JPEG, FormatInspector.inspect(file).format)
        } finally {
            file.delete()
        }
    }

    @Test
    fun completeSecondJpegWithHuaweiFooterIsOneStaticPhoto() {
        // Same as the real camera layout: an embedded complete JPEG rendition is internal to the
        // photo, not a separate gallery item.
        val secondJpeg = jpeg(segment(0xE0, "JFIF\u0000second".toByteArray()))
        val trailer = ByteArrayOutputStream().apply {
            write(secondJpeg)
            write(ByteArray(100_000))
            write("ctrace\u0000\u0000".toByteArray(Charsets.US_ASCII))
        }.toByteArray()
        val file = tempJpeg(jpegWithTrailer(trailer))
        try {
            assertEquals(DetectedImageFormat.STATIC_JPEG_TRAILER, FormatInspector.inspect(file).format)
        } finally {
            file.delete()
        }
    }

    @Test
    fun benignTrailerWithDecoyEoiStaysStatic() {
        // A random FF D9 inside an otherwise harmless vendor trailer must not flip the photo to
        // protected; only data after the real image EOI matters.
        val trailer = ByteArrayOutputStream().apply {
            write(ByteArray(40_000))
            write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
            write(ByteArray(40_000))
            write(ByteArray(4))
            write("ctrace\u0000\u0000".toByteArray(Charsets.US_ASCII))
        }.toByteArray()
        val file = tempJpeg(jpegWithTrailer(trailer))
        try {
            val inspection = FormatInspector.inspect(file)
            assertEquals(DetectedImageFormat.STATIC_JPEG_TRAILER, inspection.format)
            assertTrue(inspection.isSafeForDeletion)
        } finally {
            file.delete()
        }
    }

    @Test
    fun randomMdatInsideVendorTrailerStaysProtected() {
        // Real appended video is random-ish data: FF D9 byte pairs occur inside it by chance, and
        // the container box markers can sit far from EOF. Only the forward EOI scan plus a full
        // trailer marker scan keeps such a file protected.
        val mdat = ByteArray(1_000_000).also { bytes ->
            var value = 0x1234_5678
            for (index in bytes.indices) {
                value = value * 1_103_515_245 + 12_345
                bytes[index] = (value ushr 16).toByte()
            }
        }
        val trailer = ByteArrayOutputStream().apply {
            write(mp4Box("ftyp", "isom".toByteArray()))
            write(mp4Box("moov", ByteArray(64)))
            write(mp4Box("mdat", mdat))
            write(ByteArray(4))
            write("ctrace\u0000\u0000".toByteArray(Charsets.US_ASCII))
        }.toByteArray()
        val file = tempJpeg(jpegWithTrailer(trailer))
        try {
            assertEquals(DetectedImageFormat.COMPOUND_JPEG, FormatInspector.inspect(file).format)
        } finally {
            file.delete()
        }
    }

    @Test
    fun huaweiFooterBeyondTheScannedWindowStaysProtected() {
        // The image EOI is farther than the bounded end-of-file window (2 MiB) in front of the
        // footer, so completeness cannot be verified; fail closed.
        val trailer = ByteArrayOutputStream().apply {
            write(ByteArray(5 * 1024 * 1024))
            write("ctrace\u0000\u0000".toByteArray(Charsets.US_ASCII))
        }.toByteArray()
        val file = tempJpeg(jpegWithTrailer(trailer))
        try {
            assertEquals(DetectedImageFormat.UNKNOWN, FormatInspector.inspect(file).format)
        } finally {
            file.delete()
        }
    }

    @Test
    fun appendedBoxNearTheScanWindowEdgeStaysProtected() {
        // ftyp box ~1.9 MiB before EOF: inside the 2 MiB media-scan window, so still detected.
        val trailer = ByteArrayOutputStream().apply {
            write(ByteArray(1_900_000))
            write(mp4Box("ftyp", "isom".toByteArray()))
            write(ByteArray(100_000))
            write("ctrace\u0000\u0000".toByteArray(Charsets.US_ASCII))
        }.toByteArray()
        val file = tempJpeg(jpegWithTrailer(trailer))
        try {
            assertEquals(DetectedImageFormat.COMPOUND_JPEG, FormatInspector.inspect(file).format)
        } finally {
            file.delete()
        }
    }

    @Test
    fun mdatTextWithoutBoxHeaderDoesNotProtectCameraPhoto() {
        // Real P60 depth payloads can contain the ASCII text "mdat" by chance; only a valid
        // ISO-BMFF box (a plausible big-endian size right before the type) counts as video.
        val trailer = ByteArrayOutputStream().apply {
            write(ByteArray(50_000))
            write("gjmmdatvj".toByteArray())
            write(ByteArray(100_000))
            write("ctrace\u0000\u0000".toByteArray(Charsets.US_ASCII))
        }.toByteArray()
        val file = tempJpeg(jpegWithTrailer(trailer))
        try {
            assertEquals(DetectedImageFormat.STATIC_JPEG_TRAILER, FormatInspector.inspect(file).format)
        } finally {
            file.delete()
        }
    }

    @Test
    fun unknownTrailerStaysProtected() {
        // Not a known vendor footer and larger than the tiny-opaque allowance: unverifiable.
        assertEquals(DetectedImageFormat.UNKNOWN, FormatInspector.inspect(jpegWithTrailer(ByteArray(1_208))).format)
    }

    @Test
    fun tinyOpaqueTrailerIsStaticJpeg() {
        // WeChat exports append 24 bytes that carry no media; the image EOI is still the last marker.
        val inspection = FormatInspector.inspect(jpegWithTrailer(ByteArray(24) { (it + 1).toByte() }))

        assertEquals(DetectedImageFormat.STATIC_JPEG_TRAILER, inspection.format)
        assertTrue(inspection.isSafeForDeletion)
    }

    @Test
    fun huaweiFooterWithoutAnyImageEoiStaysProtected() {
        // A footer alone does not prove the camera finished the image data; the scanned window must
        // still contain a JPEG EOI, otherwise the file stays protected.
        val truncated = jpeg().copyOf(jpeg().size - 2) + vendorTrailer(1_200, "ctrace")
        val file = tempJpeg(truncated)
        try {
            assertEquals(DetectedImageFormat.UNKNOWN, FormatInspector.inspect(file).format)
        } finally {
            file.delete()
        }
    }

    @Test
    fun seekableTinyTrailerBoundaryIsEnforced() {
        val tiny = jpegWithTrailer(ByteArray(24) { (it + 1).toByte() })
        val file = tempJpeg(tiny)
        try {
            assertEquals(DetectedImageFormat.STATIC_JPEG_TRAILER, FormatInspector.inspect(file).format)
        } finally {
            file.delete()
        }
        val maxOpaque = jpegWithTrailer(ByteArray(64) { 0x55 })
        val maxFile = tempJpeg(maxOpaque)
        try {
            assertEquals(DetectedImageFormat.STATIC_JPEG_TRAILER, FormatInspector.inspect(maxFile).format)
        } finally {
            maxFile.delete()
        }
        val tooLarge = jpegWithTrailer(ByteArray(65) { 0x55 })
        val tooLargeFile = tempJpeg(tooLarge)
        try {
            assertEquals(DetectedImageFormat.UNKNOWN, FormatInspector.inspect(tooLargeFile).format)
        } finally {
            tooLargeFile.delete()
        }
    }

    @Test
    fun streamFallbackDoesNotGuessKnownCameraFooterFiles() {
        // A pipe-like provider only gives head+tail; the bounded end window cannot be verified, so
        // the fallback must stay protected instead of enabling deletion.
        val bytes = ByteArrayOutputStream().apply {
            write(staticJpegHead())
            write(ByteArray(300_000) { 0x11 })
            write("ctrace\u0000\u0000".toByteArray(Charsets.US_ASCII))
        }.toByteArray()
        val inspection = FormatInspector.inspect(ByteArrayInputStream(bytes))

        assertEquals(DetectedImageFormat.UNKNOWN, inspection.format)
        assertFalse(inspection.isSafeForDeletion)
    }

    // ---------------------------------------------------------------- synthetic fixtures

    private fun jpegWithTrailer(trailer: ByteArray): ByteArray = jpeg() + trailer

    /** Huawei camera trailer: payload, uint32 field, ASCII footer and two NUL bytes. */
    private fun vendorTrailer(payloadSize: Int, footer: String): ByteArray = ByteArrayOutputStream().apply {
        write(ByteArray(payloadSize))
        write(uint32(payloadSize))
        write(footer.toByteArray(Charsets.US_ASCII))
        write(byteArrayOf(0, 0))
    }.toByteArray()

    private fun tempJpeg(bytes: ByteArray): File = File.createTempFile("d6-trailer", ".jpg").apply {
        writeBytes(bytes)
    }

    private fun staticJpegHead(): ByteArray = jpeg(segment(0xE0, "JFIF\u0000dummy".toByteArray()))

    private fun jpeg(vararg segments: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        segments.forEach { write(it) }
        write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02))
        write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
    }.toByteArray()

    private fun segment(marker: Int, payload: ByteArray): ByteArray {
        val length = payload.size + 2
        return byteArrayOf(
            0xFF.toByte(), marker.toByte(), (length shr 8).toByte(), length.toByte()
        ) + payload
    }

    private fun tail(vararg trailing: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        trailing.forEach { write(it) }
    }.toByteArray()

    private fun mp4Box(type: String, payload: ByteArray): ByteArray {
        val size = payload.size + 8
        return uint32(size) + type.toByteArray(Charsets.US_ASCII) + payload
    }

    private fun png(vararg chunkTypes: String): ByteArray = ByteArrayOutputStream().apply {
        write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        for (type in chunkTypes) {
            write(ByteArray(4)) // zero-length chunk
            write(type.toByteArray(Charsets.US_ASCII))
            write(ByteArray(4)) // CRC placeholder
        }
    }.toByteArray()

    private fun isoBmff(majorBrand: String, compatibleBrands: List<String> = emptyList()): ByteArray {
        val size = 16 + compatibleBrands.size * 4
        return ByteArrayOutputStream().apply {
            write(uint32(size))
            write("ftyp".toByteArray(Charsets.US_ASCII))
            write(majorBrand.toByteArray(Charsets.US_ASCII))
            write(uint32(0))
            compatibleBrands.forEach { write(it.toByteArray(Charsets.US_ASCII)) }
        }.toByteArray()
    }

    private fun webp(): ByteArray = ByteArrayOutputStream().apply {
        write("RIFF".toByteArray(Charsets.US_ASCII))
        write(uint32(32))
        write("WEBP".toByteArray(Charsets.US_ASCII))
        write(ByteArray(16))
    }.toByteArray()

    private fun uint32(value: Int): ByteArray = byteArrayOf(
        (value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte()
    )

    private class CountingInputStream(private val delegate: InputStream) : InputStream() {
        var readBytes: Int = 0
            private set

        override fun read(): Int = delegate.read().also { if (it >= 0) readBytes++ }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            delegate.read(buffer, offset, length).also { if (it > 0) readBytes += it }
    }
}
