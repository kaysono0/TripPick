package app.sweepphoto.media

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.InflaterInputStream

/**
 * Embedded ICC profile parser ported from the verified probe
 * (`android/nima-probe/.../EmbeddedIcc.java`): JPEG APP2 (`ICC_PROFILE`) and PNG `iCCP`.
 *
 * HEIF/HEIC keep their color profile in the container (`colr` ICC or nclx), which this parser does
 * not read: it returns null for those files, and [AnalysisDecoder] makes the platform decode produce
 * sRGB pixels instead (ADR-0018) so a P3 HEIC is never silently treated as sRGB.
 */
object EmbeddedIcc {

    fun read(file: File): ByteArray? = FileInputStream(file).use { read(it) }

    fun read(openStream: () -> InputStream?): ByteArray? {
        val stream = openStream() ?: return null
        return BufferedInputStream(stream).use { read(it) }
    }

    private fun read(stream: InputStream): ByteArray? {
        val input = DataInputStream(stream)
        val first = input.readUnsignedByte()
        val second = input.readUnsignedByte()
        if (first == 0xFF && second == 0xD8) return jpeg(input)
        if (first == 0x89 && second == 0x50) {
            val rest = ByteArray(6)
            input.readFully(rest)
            if (!rest.contentEquals(byteArrayOf(0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))) {
                throw IOException("Bad PNG signature")
            }
            return png(input)
        }
        return null
    }

    private fun jpeg(input: DataInputStream): ByteArray? {
        val chunks = arrayOfNulls<ByteArray>(256)
        var total = 0
        var seen = 0
        while (true) {
            if (input.readUnsignedByte() != 0xFF) throw IOException("Invalid JPEG marker")
            var marker: Int
            do {
                marker = input.readUnsignedByte()
            } while (marker == 0xFF)
            if (marker == 0xDA || marker == 0xD9) break
            if (marker == 0x01 || (marker in 208..215)) continue
            val length = input.readUnsignedShort() - 2
            if (length < 0) throw IOException("Invalid JPEG segment length")
            val data = ByteArray(length)
            input.readFully(data)
            if (marker != 0xE2 || length < 12) continue
            val iccHeader = byteArrayOf(0x49, 0x43, 0x43, 0x5F, 0x50, 0x52, 0x4F, 0x46, 0x49, 0x4C, 0x45, 0x00)
            if (!data.copyOfRange(0, 12).contentEquals(iccHeader)) continue
            if (length < 14) throw IOException("Truncated JPEG ICC header")
            val sequence = data[12].toInt() and 0xFF
            val count = data[13].toInt() and 0xFF
            if (count == 0 || sequence == 0 || sequence > count ||
                (total != 0 && total != count) || chunks[sequence] != null
            ) {
                throw IOException("Invalid JPEG ICC chunk sequence")
            }
            total = count
            chunks[sequence] = data.copyOfRange(14, length)
            seen++
        }
        if (total == 0) return null
        if (seen != total) throw IOException("Missing JPEG ICC chunks")
        val output = ByteArrayOutputStream()
        for (i in 1..total) {
            val chunk = chunks[i] ?: throw IOException("Missing JPEG ICC chunk")
            output.write(chunk)
        }
        return output.toByteArray()
    }

    private fun png(input: DataInputStream): ByteArray? {
        while (true) {
            val length = input.readInt()
            if (length < 0) throw IOException("Invalid PNG chunk length")
            val type = input.readInt()
            // iCCP must precede image data (IDAT) and file end (IEND).
            if (type == 0x49444154 || type == 0x49454E44) return null
            if (type != 0x69434350) {
                skip(input, length)
                input.readInt()
                continue
            }
            if (length > 16 * 1024 * 1024) throw IOException("PNG ICC chunk too large")
            val bytes = ByteArray(length)
            input.readFully(bytes)
            val expected = Integer.toUnsignedLong(input.readInt())
            val crc = CRC32()
            crc.update(byteArrayOf(0x69, 0x43, 0x43, 0x50))
            crc.update(bytes)
            if (crc.value != expected) throw IOException("PNG ICC CRC mismatch")
            var zero = 0
            while (zero < bytes.size && bytes[zero].toInt() != 0) zero++
            if (zero < 1 || zero > 79 || zero + 2 > bytes.size || bytes[zero + 1].toInt() != 0) {
                throw IOException("Invalid PNG ICC compression header")
            }
            InflaterInputStream(ByteArrayInputStream(bytes, zero + 2, bytes.size - zero - 2)).use { compressed ->
                val output = ByteArrayOutputStream()
                val block = ByteArray(4096)
                var count: Int
                while (compressed.read(block).also { count = it } != -1) {
                    if (output.size() + count > 16 * 1024 * 1024) throw IOException("PNG ICC profile too large")
                    output.write(block, 0, count)
                }
                return output.toByteArray()
            }
        }
    }

    private fun skip(input: DataInputStream, count: Int) {
        var remaining = count
        while (remaining > 0) {
            val skipped = input.skipBytes(remaining)
            if (skipped == 0) {
                input.readByte()
                remaining -= 1
            } else {
                remaining -= skipped
            }
        }
    }
}
