package app.sweepphoto.media

/**
 * Analysis format scope (ADR-0001/ADR-0018), kept free of Android imports so it is unit-tested on
 * the JVM: MIME types for the content-URI path and file-header signatures for the harness path.
 *
 * Only verified **static** formats are analysed. HEIF/HEIC are accepted because ADR-0018 verified the
 * platform decode path; animated HEIF sequences, AVIF, RAW and motion/compound containers stay out
 * (they remain protected from deletion and are not grouped/scored).
 */
internal object AnalysisFormats {

    val MIME_TYPES = setOf("image/jpeg", "image/png", "image/heif", "image/heic")

    /** ISO-BMFF major brands that carry a single still HEIF/HEIC image. */
    val HEIF_BRANDS = setOf("heic", "heix", "hevc", "hevx", "heim", "heis", "mif1", "msf1")

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )

    fun isSupportedMime(mimeType: String?): Boolean =
        mimeType?.lowercase() in MIME_TYPES

    /**
     * @param header at least the first 16 bytes of the file (shorter arrays are handled).
     */
    fun isSupportedFileHeader(header: ByteArray): Boolean {
        if (header.size >= 3 && header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte()) return true
        if (header.size >= PNG_SIGNATURE.size &&
            header.copyOf(PNG_SIGNATURE.size).contentEquals(PNG_SIGNATURE)
        ) {
            return true
        }
        if (header.size >= 12) {
            val boxType = String(header, 4, 4, Charsets.US_ASCII)
            val brand = String(header, 8, 4, Charsets.US_ASCII)
            if (boxType == "ftyp" && brand in HEIF_BRANDS) return true
        }
        return false
    }
}
