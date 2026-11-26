package app.sweepphoto.media

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import app.sweepphoto.data.db.FormatSafety
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.channels.FileChannel

/** What the bounded head+tail read recognised (D6_HANDOFF §4 / §7.1). */
enum class DetectedImageFormat {
    STATIC_JPEG,
    /**
     * Static JPEG carrying known-benign trailing data: a Huawei camera file that ends with its
     * camera footer (`ctrace` / `DepthP`) and may embed extra internal renditions, EDOF/depth data
     * and ISP trace, or a tiny opaque trailer (e.g. WeChat export tag). No appended MP4/motion
     * payload is present; deleting the file removes only this one photo.
     */
    STATIC_JPEG_TRAILER,
    /** JPEG carrying a MotionPhoto/XMP video marker (including camera "MicroVideo"/"GCamera"). */
    MOTION_JPEG,
    /** JPEG with multi-picture/MPF, Ultra HDR gain map or appended MP4 data: compound, protected. */
    COMPOUND_JPEG,
    STATIC_PNG,
    ANIMATED_PNG,
    HEIF,
    AVIF,
    WEBP,
    GIF,
    BMP,
    /** TIFF-based RAW (DNG/CR2/NEF/ARW/RW2/PEF/ORF) or a RAW container such as CR3/RAF. */
    RAW,
    UNKNOWN
}

data class FormatInspection(val format: DetectedImageFormat) {

    /**
     * Only head+tail-verified static JPEG/PNG may enter a deletion plan. Everything else —
     * dynamic, compound, RAW, animated, unreadable or unknown — stays protected (ADR-0008).
     */
    val formatSafety: FormatSafety
        get() = when (format) {
            DetectedImageFormat.STATIC_JPEG,
            DetectedImageFormat.STATIC_JPEG_TRAILER,
            DetectedImageFormat.STATIC_PNG -> FormatSafety.STATIC_VERIFIED

            DetectedImageFormat.MOTION_JPEG,
            DetectedImageFormat.COMPOUND_JPEG,
            DetectedImageFormat.ANIMATED_PNG,
            DetectedImageFormat.HEIF,
            DetectedImageFormat.AVIF,
            DetectedImageFormat.WEBP,
            DetectedImageFormat.GIF,
            DetectedImageFormat.BMP,
            DetectedImageFormat.RAW -> FormatSafety.SPECIAL

            DetectedImageFormat.UNKNOWN -> FormatSafety.UNKNOWN
        }

    val isSafeForDeletion: Boolean get() = formatSafety == FormatSafety.STATIC_VERIFIED
}

/**
 * Deletion-time format inspector (D6_HANDOFF §4, §7.1, ADR-0008 revision): reads a **bounded head (≤256 KiB)**
 * plus a bounded tail (≤64 KiB) and, for a known Huawei camera footer, a bounded end-of-file window
 * (≤2 MiB) for appended-media markers; it never decodes pixels.
 *
 * Protection-first rules:
 * - motion markers (`MotionPhoto`, `MicroVideo`, `GCamera`, `MotionPhoto_Data`, `MicroVideoOffset`)
 *   are scanned in both head and tail;
 * - JPEG head markers for MPF / Ultra HDR gain map make a compound JPEG (protected);
 * - an ISO-BMFF/MP4 container appended after the JPEG (MotionPhoto v2, `ftyp/moov/mdat`) is
 *   compound/protected;
 * - a JPEG that does not end at its EOI is accepted only when it is known-benign: a Huawei camera
 *   file ending with its camera footer (`ctrace`/`DepthP`) is one complete photo whose internal
 *   renditions/depth/ISP-trace data belong to that photo — media containers (MP4/MotionPhoto) are
 *   still scanned for in the image header and a bounded end-of-file window; or a tiny (≤64 B)
 *   opaque trailer whose EOI is the first FF D9 after the scan start. Larger/unknown trailers, a
 *   truncated/unverifiable JPEG, an unfinished metadata segment at a read-window edge, or any read
 *   error is UNKNOWN (protected) rather than static.
 */
object FormatInspector {

    /**
     * Bounded head budget. Larger than the old 64 KiB because ordinary camera JPEGs can carry a
     * full ICC APP2 (~65 KiB) plus EXIF before the scan; 256 KiB still never decodes pixels and
     * keeps the per-item prepare cost small. A metadata segment extending past this window stays
     * UNKNOWN/protected.
     */
    const val MAX_HEADER_BYTES = 256 * 1024

    /** Bounded tail budget for appended-video / trailing motion-marker detection. */
    const val MAX_TAIL_BYTES = 64 * 1024

    /**
     * Bounded end-of-file window scanned for appended-media markers before a known Huawei camera
     * footer is accepted. Huawei stores extra internal image renditions, depth/EDOF data and ISP
     * trace inside the same JPEG (observed: 2–3 embedded full-resolution JPEGs + 1.2 KiB–5 MiB of
     * auxiliary data, all after the first image EOI). Those are part of the single photo, so they
     * do not block deletion; a real appended video container (ftyp/moov/mdat) or a MotionPhoto XMP
     * marker is still detected in the image header or this window.
     */
    const val MAX_APPENDED_MEDIA_SCAN_BYTES = 2L * 1024 * 1024

    /**
     * Tiny trailing bytes without a known footer are accepted too: a trailer this small can carry
     * no image/video payload (WeChat exports append 24 bytes). Anything larger stays protected.
     */
    private const val MAX_OPAQUE_TRAILER_BYTES = 64

    /**
     * End-of-file footers of vendor trailers that are safe to ignore for deletion: the image EOI
     * is simply not the last byte pair of the file. Huawei camera appends
     * `uint32 + "ctrace\0\0"` (ISP/AI trace) or `uint32 + "DepthP\0\0"` (bokeh depth map) after the
     * EOI (P60/HarmonyOS 4 samples, 2023–2026).
     */
    private val KNOWN_JPEG_TRAILER_FOOTERS = listOf(
        "ctrace\u0000\u0000".toByteArray(Charsets.US_ASCII),
        "DepthP\u0000\u0000".toByteArray(Charsets.US_ASCII)
    )

    /**
     * Total APP/COM metadata we are willing to read while walking JPEG segments. Camera files are
     * typically a few hundred KiB; anything beyond this is unverifiable and stays protected.
     */
    private const val MAX_METADATA_BYTES = 4 * 1024 * 1024

    private val MOTION_MARKERS = listOf(
        "MotionPhoto",
        "MicroVideo",
        "GCamera",
        "MotionPhoto_Data",
        "MicroVideoOffset"
    )

    /** Multi-picture / Ultra HDR compound JPEG markers (protection-first). */
    private val COMPOUND_JPEG_MARKERS = listOf(
        "MPF\u0000",
        "hdr-gain-map"
    )

    /** ISO-BMFF box types indicating appended video data after the JPEG. */
    private val APPENDED_BOX_TYPES = listOf("ftyp", "moov", "mdat")

    private val JPEG_SIGNATURE = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
    private val JPEG_EOI = byteArrayOf(0xFF.toByte(), 0xD9.toByte())
    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )
    private val TIFF_LITTLE_ENDIAN = byteArrayOf(0x49, 0x49, 0x2A, 0x00)
    private val TIFF_BIG_ENDIAN = byteArrayOf(0x4D, 0x4D, 0x00, 0x2A)
    private val FUJIFILM_RAW_PREFIX = "FUJIFILMCCD-RAW".toByteArray(Charsets.US_ASCII)

    private const val FTYP_BOX = "ftyp"
    private const val RIFF = "RIFF"
    private const val WEBP = "WEBP"
    private const val GIF87A = "GIF87a"
    private const val GIF89A = "GIF89a"

    /**
     * Inspect a bounded [head] and, when available, the bounded [tail].
     *
     * Passing only [head] means "this is the whole readable content" (small files/unit fixtures);
     * a large file must also provide its tail, otherwise appended motion data cannot be excluded.
     */
    fun inspect(head: ByteArray, tail: ByteArray = ByteArray(0)): FormatInspection =
        inspectBytes(head, tail, head.size.toLong() + tail.size)

    /**
     * [totalSize] is the whole file size; [head] is its prefix and [tail] its suffix. Trailer
     * handling needs the real file end, so the stream fallback passes the read total explicitly.
     */
    private fun inspectBytes(head: ByteArray, tail: ByteArray, totalSize: Long): FormatInspection {
        if (head.size < 4) return FormatInspection(DetectedImageFormat.UNKNOWN)
        return when {
            startsWith(head, JPEG_SIGNATURE) -> inspectJpeg(head, tail, totalSize)
            startsWith(head, PNG_SIGNATURE) -> inspectPng(head)
            isWebp(head) -> FormatInspection(DetectedImageFormat.WEBP)
            isGif(head) -> FormatInspection(DetectedImageFormat.GIF)
            isBmp(head) -> FormatInspection(DetectedImageFormat.BMP)
            isIsoBmffImage(head) -> inspectIsoBmff(head)
            startsWith(head, TIFF_LITTLE_ENDIAN) ||
                startsWith(head, TIFF_BIG_ENDIAN) -> FormatInspection(DetectedImageFormat.RAW)
            isOrf(head) -> FormatInspection(DetectedImageFormat.RAW)
            startsWith(head, FUJIFILM_RAW_PREFIX) -> FormatInspection(DetectedImageFormat.RAW)
            else -> FormatInspection(DetectedImageFormat.UNKNOWN)
        }
    }

    /**
     * Streaming fallback for sources without a known size. Memory stays bounded to head+tail; the
     * stream is read to EOF so an appended MP4/motion tail is still inspected.
     */
    fun inspect(stream: InputStream): FormatInspection {
        val head = ByteArray(MAX_HEADER_BYTES)
        var headLength = 0
        val tail = ByteArray(MAX_TAIL_BYTES)
        var tailLength = 0
        var total = 0L
        val buffer = ByteArray(16 * 1024)
        try {
            while (true) {
                val count = stream.read(buffer)
                if (count <= 0) break
                total += count
                if (headLength < head.size) {
                    val copy = minOf(count, head.size - headLength)
                    System.arraycopy(buffer, 0, head, headLength, copy)
                    headLength += copy
                }
                tailLength = appendRolling(tail, tailLength, buffer, count)
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            return FormatInspection(DetectedImageFormat.UNKNOWN)
        }
        if (total == 0L) return FormatInspection(DetectedImageFormat.UNKNOWN)
        // Always pass the rolling tail too: a small file can still contain appended MP4/motion
        // data after JPEG EOI, and the head-only path cannot prove the tail is clean.
        return inspectBytes(head.copyOf(headLength), tail.copyOf(tailLength), total)
    }

    fun inspect(file: File): FormatInspection =
        try {
            FileInputStream(file).use { stream ->
                if (file.length() > 0) {
                    inspectSeekable(stream.channel, file.length())
                } else {
                    inspect(stream)
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            FormatInspection(DetectedImageFormat.UNKNOWN)
        }

    /**
     * Production entry point: seekable bounded head+tail read. Any failure (permission, provider
     * crash, corrupt stream) stays protected; it is never treated as a deletable static file.
     */
    suspend fun inspect(context: Context, uri: Uri): FormatInspection = withContext(Dispatchers.IO) {
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { descriptor ->
                inspectDescriptor(descriptor)
            } ?: FormatInspection(DetectedImageFormat.UNKNOWN)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            FormatInspection(DetectedImageFormat.UNKNOWN)
        }
    }

    private fun inspectDescriptor(descriptor: ParcelFileDescriptor): FormatInspection {
        val size = descriptor.statSize
        FileInputStream(descriptor.fileDescriptor).use { stream ->
            val channel = stream.channel
            if (size > 0) return inspectSeekable(channel, size)
            // Unknown size (pipe-like provider): bounded-memory full stream scan.
            return inspect(stream)
        }
    }

    /**
     * Seekable entry point: for JPEG, walk actual marker segments instead of assuming all metadata
     * fits a fixed head window. Large APP payloads are skipped or read only up to the bounded
     * metadata budget; after SOS only the tail is read. Non-JPEG formats keep the bounded head/tail
     * path.
     */
    private fun inspectSeekable(channel: FileChannel, size: Long): FormatInspection {
        val prefixLength = minOf(16L, size).toInt()
        val prefix = ByteArray(prefixLength)
        channel.position(0)
        readFully(channel, prefix)
        return if (startsWith(prefix, JPEG_SIGNATURE)) {
            inspectJpegSeekable(channel, size)
        } else {
            val headLength = minOf(MAX_HEADER_BYTES.toLong(), size).toInt()
            val head = ByteArray(headLength)
            channel.position(0)
            readFully(channel, head)
            val tailLength = minOf(MAX_TAIL_BYTES.toLong(), size).toInt()
            val tail = ByteArray(tailLength)
            channel.position(size - tailLength)
            readFully(channel, tail)
            inspect(head, tail)
        }
    }

    /**
     * Marker-accurate JPEG inspection. Camera JPEGs can carry several full APPn segments
     * (EXIF + multiple ~65 KiB vendor metadata blocks) before SOS; a fixed window would eventually
     * truncate one. We read metadata segment payloads under a total budget, skip non-APP segments,
     * then read only the file tail after SOS for EOI/appended-container checks.
     */
    private fun inspectJpegSeekable(channel: FileChannel, size: Long): FormatInspection {
        channel.position(0)
        val soi = ByteArray(2)
        readFully(channel, soi)
        if (!startsWith(soi, JPEG_SIGNATURE.copyOf(2))) {
            return FormatInspection(DetectedImageFormat.UNKNOWN)
        }
        var metadataBytes = 0L
        var position = 2L
        while (position + 2 <= size) {
            channel.position(position)
            val first = readOneByte(channel) ?: return FormatInspection(DetectedImageFormat.UNKNOWN)
            if (first != 0xFF) return FormatInspection(DetectedImageFormat.UNKNOWN)
            var marker = readOneByte(channel) ?: return FormatInspection(DetectedImageFormat.UNKNOWN)
            while (marker == 0xFF) {
                marker = readOneByte(channel) ?: return FormatInspection(DetectedImageFormat.UNKNOWN)
            }
            position = channel.position()
            when {
                marker == 0xD9 -> return FormatInspection(DetectedImageFormat.UNKNOWN)
                marker == 0xDA -> {
                    // Scan data starts after the SOS segment (2-byte length + header payload). The
                    // tiny-opaque-trailer path uses this offset to require the first FF D9 after the
                    // scan start as the image EOI (trailing bytes may contain FF D9 of their own).
                    val hi = readOneByte(channel) ?: return FormatInspection(DetectedImageFormat.UNKNOWN)
                    val lo = readOneByte(channel) ?: return FormatInspection(DetectedImageFormat.UNKNOWN)
                    val segmentLength = (hi shl 8) or lo
                    if (segmentLength < 2) return FormatInspection(DetectedImageFormat.UNKNOWN)
                    val scanStart = position + segmentLength
                    if (scanStart > size) return FormatInspection(DetectedImageFormat.UNKNOWN)
                    return inspectJpegTail(channel, size, scanStart)
                }
                marker == 0x01 || marker in 0xD0..0xD7 -> continue
            }
            if (position + 2 > size) return FormatInspection(DetectedImageFormat.UNKNOWN)
            val hi = readOneByte(channel) ?: return FormatInspection(DetectedImageFormat.UNKNOWN)
            val lo = readOneByte(channel) ?: return FormatInspection(DetectedImageFormat.UNKNOWN)
            val length = (hi shl 8) or lo
            if (length < 2) return FormatInspection(DetectedImageFormat.UNKNOWN)
            val payloadLength = length - 2
            val payloadStart = channel.position()
            val segmentEnd = payloadStart + payloadLength
            if (segmentEnd > size) return FormatInspection(DetectedImageFormat.UNKNOWN)
            if (marker in 0xE0..0xEF || marker == 0xFE) {
                metadataBytes += payloadLength
                if (metadataBytes > MAX_METADATA_BYTES) {
                    return FormatInspection(DetectedImageFormat.UNKNOWN)
                }
                val payload = ByteArray(payloadLength)
                channel.position(payloadStart)
                readFully(channel, payload)
                if (containsAscii(payload, MOTION_MARKERS)) {
                    return FormatInspection(DetectedImageFormat.MOTION_JPEG)
                }
                if (containsAscii(payload, COMPOUND_JPEG_MARKERS)) {
                    return FormatInspection(DetectedImageFormat.COMPOUND_JPEG)
                }
            }
            position = segmentEnd
        }
        return FormatInspection(DetectedImageFormat.UNKNOWN)
    }

    private fun inspectJpegTail(channel: FileChannel, size: Long, scanStart: Long): FormatInspection {
        val tailLength = minOf(MAX_TAIL_BYTES.toLong(), size).toInt()
        val tail = ByteArray(tailLength)
        channel.position(size - tailLength)
        readFully(channel, tail)
        mediaVerdict(tail)?.let { return it }
        if (endsWith(tail, JPEG_EOI)) return FormatInspection(DetectedImageFormat.STATIC_JPEG)
        return inspectJpegTrailer(channel, size, tail, scanStart)
    }

    /**
     * Known appended media wins over any trailer allowance, so motion photos and compound JPEGs
     * stay protected even when a vendor footer is present later in the file.
     */
    /**
     * Motion/compound/appended-container verdict for a byte window in a single pass. Multi-MiB
     * camera auxiliary payloads make repeated ASCII scans too slow, and a plain "mdat" search is
     * also too eager (random depth data can contain such text). A real ISO-BMFF box is a big-endian
     * uint32 size followed by its type, and the size must fit the remaining bytes.
     */
    private fun mediaVerdict(bytes: ByteArray): FormatInspection? {
        for (position in bytes.indices) {
            val bucket = MEDIA_NEEDLE_TABLE[bytes[position].toInt() and 0xFF] ?: continue
            for (needle in bucket) {
                val pattern = needle.pattern
                if (position + pattern.size > bytes.size) continue
                var matched = true
                for (index in 1 until pattern.size) {
                    if (bytes[position + index] != pattern[index]) {
                        matched = false
                        break
                    }
                }
                if (!matched) continue
                when (needle.kind) {
                    MediaNeedleKind.MOTION -> return FormatInspection(DetectedImageFormat.MOTION_JPEG)
                    MediaNeedleKind.COMPOUND -> return FormatInspection(DetectedImageFormat.COMPOUND_JPEG)
                    MediaNeedleKind.CONTAINER -> if (position >= 4) {
                        // An appended video has an explicit-size ftyp/moov box, and a real box size
                        // must fit the remaining bytes. Requiring both keeps text like "mdat" in
                        // random depth data from protecting normal camera photos (size 0/1
                        // largesize encodings are only seen on >4 GiB boxes and are out of scope).
                        val size = readUInt32BigEndian(bytes, position - 4)
                        val available = bytes.size - (position - 4)
                        if (size in 8..available.toLong()) {
                            return FormatInspection(DetectedImageFormat.COMPOUND_JPEG)
                        }
                    }
                }
            }
        }
        return null
    }

    private enum class MediaNeedleKind { MOTION, COMPOUND, CONTAINER }

    private class MediaNeedle(val pattern: ByteArray, val kind: MediaNeedleKind)

    /** First-byte index of every media needle, built once. */
    private val MEDIA_NEEDLE_TABLE: Array<List<MediaNeedle>?> = run {
        val needles = MOTION_MARKERS.map {
            MediaNeedle(it.toByteArray(Charsets.US_ASCII), MediaNeedleKind.MOTION)
        } + COMPOUND_JPEG_MARKERS.map {
            MediaNeedle(it.toByteArray(Charsets.US_ASCII), MediaNeedleKind.COMPOUND)
        } + APPENDED_BOX_TYPES.map {
            MediaNeedle(it.toByteArray(Charsets.US_ASCII), MediaNeedleKind.CONTAINER)
        }
        val table = arrayOfNulls<List<MediaNeedle>>(256)
        needles.forEach { needle ->
            val first = needle.pattern[0].toInt() and 0xFF
            table[first] = (table[first] ?: emptyList()) + needle
        }
        table
    }

    /**
     * A JPEG that does not end at its EOI.
     *
     * Huawei/Honor-style camera files append auxiliary data after the first image: P60/HarmonyOS
     * writes 2–3 extra internal image renditions, EDOF/depth data and ISP trace, then finishes with
     * a known footer (`ctrace\0\0` / `DepthP\0\0`). Because the footer is the last thing the
     * camera encoder writes, a file that ends with it is a complete camera capture; the appended
     * renditions belong to that same photo and deleting the file deletes the photo as the user sees
     * it. Explicit media containers (appended MP4/MotionPhoto XMP) are still protected.
     *
     * Without a known footer only a tiny (≤[MAX_OPAQUE_TRAILER_BYTES]) opaque trailer is accepted,
     * and its EOI must be the first FF D9 after the SOS scan start (JPEG byte stuffing guarantees
     * the real image EOI precedes any appended trailer data).
     */
    private fun inspectJpegTrailer(
        channel: FileChannel,
        size: Long,
        tail: ByteArray,
        scanStart: Long
    ): FormatInspection {
        if (endsWithAny(tail, KNOWN_JPEG_TRAILER_FOOTERS)) {
            return inspectKnownCameraFooterTrailer(channel, size, tail)
        }
        // Tiny opaque trailer (e.g. 24-byte WeChat export tag): the image EOI must be near EOF and
        // after the scan start; nothing larger is accepted without a known camera footer.
        val tailStart = size - tail.size
        val from = maxOf(scanStart, size - MAX_OPAQUE_TRAILER_BYTES - 2)
        if (from < tailStart || from > size) return FormatInspection(DetectedImageFormat.UNKNOWN)
        val index = indexOfFirst(tail, (from - tailStart).toInt(), JPEG_EOI)
            ?: return FormatInspection(DetectedImageFormat.UNKNOWN)
        val trailerStart = tailStart + index + 2
        val trailerLength = size - trailerStart
        if (trailerLength <= 0 || trailerLength > MAX_OPAQUE_TRAILER_BYTES) {
            return FormatInspection(DetectedImageFormat.UNKNOWN)
        }
        return inspectTrailerBytes(tail.copyOfRange(index + 2, tail.size))
    }

    /**
     * Known Huawei camera footer: verify the bounded end-of-file window carries no appended media
     * and does contain a JPEG EOI (a file with nothing but a footer is not trusted), then treat the
     * file as one static photo (internal renditions/depth data included).
     */
    private fun inspectKnownCameraFooterTrailer(
        channel: FileChannel,
        size: Long,
        tail: ByteArray
    ): FormatInspection {
        val windowLength = minOf(size, MAX_APPENDED_MEDIA_SCAN_BYTES).toInt()
        val windowStart = size - windowLength
        val tailStart = size - tail.size
        val window = if (windowStart >= tailStart) {
            tail.copyOfRange((windowStart - tailStart).toInt(), tail.size)
        } else {
            ByteArray(windowLength).also {
                channel.position(windowStart)
                readFully(channel, it)
            }
        }
        mediaVerdict(window)?.let { return it }
        if (indexOfFirst(window, 0, JPEG_EOI) == null) {
            return FormatInspection(DetectedImageFormat.UNKNOWN)
        }
        return FormatInspection(DetectedImageFormat.STATIC_JPEG_TRAILER)
    }

    private fun inspectTrailerBytes(trailer: ByteArray): FormatInspection {
        // An appended second image (another JPEG/PNG) is compound, not a harmless metadata trailer.
        if (startsWith(trailer, JPEG_SIGNATURE) || startsWith(trailer, PNG_SIGNATURE)) {
            return FormatInspection(DetectedImageFormat.COMPOUND_JPEG)
        }
        mediaVerdict(trailer)?.let { return it }
        return FormatInspection(DetectedImageFormat.STATIC_JPEG_TRAILER)
    }

    private fun readOneByte(channel: FileChannel): Int? {
        val one = java.nio.ByteBuffer.allocate(1)
        val count = channel.read(one)
        return if (count == 1) one.array()[0].toInt() and 0xFF else null
    }

    private fun readFully(channel: FileChannel, target: ByteArray, offset: Int = 0, length: Int = target.size - offset) {
        val buffer = java.nio.ByteBuffer.wrap(target, offset, length)
        while (buffer.hasRemaining()) {
            if (channel.read(buffer) < 0) break
        }
    }

    // ---------------------------------------------------------------- JPEG

    private fun inspectJpeg(head: ByteArray, tail: ByteArray, totalSize: Long): FormatInspection {
        if (containsAscii(head, MOTION_MARKERS)) {
            return FormatInspection(DetectedImageFormat.MOTION_JPEG)
        }
        if (containsAscii(head, COMPOUND_JPEG_MARKERS)) {
            return FormatInspection(DetectedImageFormat.COMPOUND_JPEG)
        }
        // `head` alone means "this is the whole readable content"; otherwise the bounded tail is
        // the end of the file, where appended containers/motion payloads/trailers live.
        val end = if (tail.isEmpty()) head else tail
        mediaVerdict(end)?.let { return it }
        val structure = inspectJpegStructure(head)
        if (structure.format != DetectedImageFormat.STATIC_JPEG) return FormatInspection(structure.format)
        if (endsWith(end, JPEG_EOI)) return FormatInspection(DetectedImageFormat.STATIC_JPEG)
        val scanStart = structure.scanStart ?: return FormatInspection(DetectedImageFormat.UNKNOWN)
        return inspectJpegTrailerTail(end, totalSize - end.size, scanStart, totalSize)
    }

    /**
     * Trailer check for the bounded tail/head-only path. A known Huawei camera footer marks one
     * complete camera photo (the caller already scanned the retained end for media markers); other
     * trailers are accepted only when tiny and the EOI follows the scan start.
     */
    private fun inspectJpegTrailerTail(
        end: ByteArray,
        endStart: Long,
        scanStart: Long,
        totalSize: Long
    ): FormatInspection {
        if (endsWithAny(end, KNOWN_JPEG_TRAILER_FOOTERS)) {
            // The seekable path scans a bounded end-of-file window for appended media; this
            // bookended fallback only holds the retained end, so it cannot verify that window.
            // Stay fail-closed for real files instead of guessing (pipe-like providers only).
            val endCoversFile = end.size.toLong() >= totalSize
            val hasImageEoi = indexOfFirst(end, 0, JPEG_EOI) != null
            return if (endCoversFile && hasImageEoi) {
                FormatInspection(DetectedImageFormat.STATIC_JPEG_TRAILER)
            } else {
                FormatInspection(DetectedImageFormat.UNKNOWN)
            }
        }
        val from = if (scanStart > endStart) (scanStart - endStart).toInt() else 0
        if (from >= end.size) return FormatInspection(DetectedImageFormat.UNKNOWN)
        val index = indexOfFirst(end, from, JPEG_EOI)
            ?: return FormatInspection(DetectedImageFormat.UNKNOWN)
        val trailerStart = endStart + index + 2
        val trailerLength = totalSize - trailerStart
        if (trailerLength <= 0 || trailerLength > MAX_OPAQUE_TRAILER_BYTES) {
            return FormatInspection(DetectedImageFormat.UNKNOWN)
        }
        return inspectTrailerBytes(end.copyOfRange(index + 2, end.size))
    }

    /** Header-walk result: recognised format plus the absolute JPEG scan-data start when located. */
    private data class JpegStructure(
        val format: DetectedImageFormat,
        val scanStart: Long? = null
    )

    /**
     * Walks JPEG marker segments up to the first scan. STATIC_JPEG means every metadata segment was
     * fully readable; UNKNOWN means the window ended inside a metadata segment that could carry
     * motion/XMP markers, the data is malformed, or the window ended before the scan header.
     * [JpegStructure.scanStart] is only set when the first scan (or an early EOI) was located.
     */
    private fun inspectJpegStructure(header: ByteArray): JpegStructure {
        var position = 2
        while (position + 4 <= header.size) {
            if (header[position] != 0xFF.toByte()) return JpegStructure(DetectedImageFormat.UNKNOWN)
            var markerPosition = position + 1
            while (markerPosition < header.size && header[markerPosition] == 0xFF.toByte()) markerPosition++
            if (markerPosition >= header.size) return JpegStructure(DetectedImageFormat.UNKNOWN)
            val marker = header[markerPosition].toInt() and 0xFF
            when {
                marker == 0x00 -> return JpegStructure(DetectedImageFormat.UNKNOWN)
                marker == 0x01 || marker in 0xD0..0xD7 -> {
                    position = markerPosition + 1
                    continue
                }
                marker == 0xDA -> {
                    // Scan data starts after the SOS segment; without its length the EOI cannot be
                    // located, so the caller stays fail-closed.
                    if (markerPosition + 2 >= header.size) {
                        return JpegStructure(DetectedImageFormat.STATIC_JPEG)
                    }
                    val length = ((header[markerPosition + 1].toInt() and 0xFF) shl 8) or
                        (header[markerPosition + 2].toInt() and 0xFF)
                    if (length < 2) return JpegStructure(DetectedImageFormat.UNKNOWN)
                    return JpegStructure(
                        DetectedImageFormat.STATIC_JPEG,
                        (markerPosition + 1 + length).toLong()
                    )
                }
                marker == 0xD9 -> return JpegStructure(
                    DetectedImageFormat.STATIC_JPEG,
                    (markerPosition - 1).toLong()
                )
            }
            if (markerPosition + 2 >= header.size) {
                return JpegStructure(
                    if (marker in 0xE0..0xEF) {
                        DetectedImageFormat.UNKNOWN
                    } else {
                        DetectedImageFormat.STATIC_JPEG
                    }
                )
            }
            val length = ((header[markerPosition + 1].toInt() and 0xFF) shl 8) or
                (header[markerPosition + 2].toInt() and 0xFF)
            if (length < 2) return JpegStructure(DetectedImageFormat.UNKNOWN)
            val segmentEnd = markerPosition + 1 + length
            if (segmentEnd > header.size) {
                return JpegStructure(
                    if (marker in 0xE0..0xEF) {
                        DetectedImageFormat.UNKNOWN
                    } else {
                        DetectedImageFormat.STATIC_JPEG
                    }
                )
            }
            position = segmentEnd
        }
        // Window exhausted without reaching the first scan: header may be truncated.
        return JpegStructure(DetectedImageFormat.UNKNOWN)
    }

    // ---------------------------------------------------------------- PNG

    private fun inspectPng(head: ByteArray): FormatInspection {
        // acTL (APNG animation control) must precede the first IDAT; a window containing IDAT but
        // no acTL is a static PNG. Anything without a visible IDAT is not verifiable.
        if (containsAscii(head, listOf("acTL"))) return FormatInspection(DetectedImageFormat.ANIMATED_PNG)
        if (containsAscii(head, listOf("IDAT"))) return FormatInspection(DetectedImageFormat.STATIC_PNG)
        return FormatInspection(DetectedImageFormat.UNKNOWN)
    }

    // ---------------------------------------------------------------- other containers

    private fun inspectIsoBmff(head: ByteArray): FormatInspection {
        for (brand in isoBmffBrands(head)) {
            when (brand) {
                "heic", "heix", "hevc", "hevx", "heif", "mif1", "msf1" ->
                    return FormatInspection(DetectedImageFormat.HEIF)
                "avif", "avis" -> return FormatInspection(DetectedImageFormat.AVIF)
                "crx " -> return FormatInspection(DetectedImageFormat.RAW)
            }
        }
        return FormatInspection(DetectedImageFormat.UNKNOWN)
    }

    private fun isoBmffBrands(header: ByteArray): List<String> {
        val boxSize = readUInt32BigEndian(header, 0)
        if (boxSize in 1 until 16) return emptyList()
        val end = minOf(if (boxSize == 0L) header.size.toLong() else boxSize, header.size.toLong()).toInt()
        val brands = ArrayList<String>(2)
        if (header.size >= 12) brands += String(header, 8, 4, Charsets.US_ASCII)
        var offset = 16
        while (offset + 4 <= end) {
            brands += String(header, offset, 4, Charsets.US_ASCII)
            offset += 4
        }
        return brands
    }

    private fun isIsoBmffImage(header: ByteArray): Boolean =
        header.size >= 12 && String(header, 4, 4, Charsets.US_ASCII) == FTYP_BOX

    private fun isWebp(header: ByteArray): Boolean =
        header.size >= 12 &&
            String(header, 0, 4, Charsets.US_ASCII) == RIFF &&
            String(header, 8, 4, Charsets.US_ASCII) == WEBP

    private fun isGif(header: ByteArray): Boolean {
        if (header.size < 6) return false
        val prefix = String(header, 0, 6, Charsets.US_ASCII)
        return prefix == GIF87A || prefix == GIF89A
    }

    private fun isBmp(header: ByteArray): Boolean =
        header.size >= 14 && header[0] == 'B'.code.toByte() && header[1] == 'M'.code.toByte()

    private fun isOrf(header: ByteArray): Boolean {
        if (header.size < 4) return false
        val magic = String(header, 0, 4, Charsets.US_ASCII)
        return magic == "IIRO" || magic == "IIRS" || magic == "MMOR" || magic == "MMRS"
    }

    // ---------------------------------------------------------------- helpers

    private fun appendRolling(tail: ByteArray, tailLength: Int, chunk: ByteArray, count: Int): Int {
        if (count >= tail.size) {
            System.arraycopy(chunk, count - tail.size, tail, 0, tail.size)
            return tail.size
        }
        val keep = minOf(tailLength, tail.size - count)
        if (keep > 0) System.arraycopy(tail, tailLength - keep, tail, 0, keep)
        System.arraycopy(chunk, 0, tail, keep, count)
        return keep + count
    }

    private fun startsWith(bytes: ByteArray, prefix: ByteArray): Boolean {
        if (bytes.size < prefix.size) return false
        for (index in prefix.indices) if (bytes[index] != prefix[index]) return false
        return true
    }

    private fun endsWith(bytes: ByteArray, suffix: ByteArray): Boolean {
        if (bytes.size < suffix.size) return false
        val offset = bytes.size - suffix.size
        for (index in suffix.indices) if (bytes[offset + index] != suffix[index]) return false
        return true
    }

    private fun endsWithAny(bytes: ByteArray, suffixes: List<ByteArray>): Boolean =
        suffixes.any { endsWith(bytes, it) }

    private fun indexOfFirst(bytes: ByteArray, from: Int, needle: ByteArray): Int? {
        if (needle.isEmpty() || bytes.size < needle.size || from < 0) return null
        for (start in from..bytes.size - needle.size) {
            var matched = true
            for (index in needle.indices) {
                if (bytes[start + index] != needle[index]) {
                    matched = false
                    break
                }
            }
            if (matched) return start
        }
        return null
    }

    private fun containsAscii(bytes: ByteArray, needles: List<String>): Boolean =
        needles.any { needle -> indexOf(bytes, needle) >= 0 }

    private fun indexOf(bytes: ByteArray, needle: String): Int {
        val pattern = needle.toByteArray(Charsets.US_ASCII)
        if (pattern.isEmpty() || bytes.size < pattern.size) return -1
        outer@ for (start in 0..bytes.size - pattern.size) {
            for (index in pattern.indices) {
                if (bytes[start + index] != pattern[index]) continue@outer
            }
            return start
        }
        return -1
    }

    private fun readUInt32BigEndian(bytes: ByteArray, offset: Int): Long {
        if (offset + 4 > bytes.size) return 0L
        return ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)
    }
}
