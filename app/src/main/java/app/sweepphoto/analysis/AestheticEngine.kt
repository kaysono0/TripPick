package app.sweepphoto.analysis

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import app.sweepphoto.media.sha256Hex
import kotlin.math.min

/**
 * NIMA aesthetic scorer (LiteRT CPU, float32). Input construction replicates the probe exactly:
 * the 1536 decoded bitmap is re-tagged sRGB and sampled with Pillow nearest coordinates into
 * 224×224 RGB8, then normalized as byte/127.5−1. Failure is reported as an exception so callers
 * can distinguish "not scored" from a zero score.
 */
class AestheticEngine(context: Context) : AutoCloseable {

    class Score(
        val distribution: FloatArray,
        val mean: Double,
        val inputSha256: String
    )

    private val interpreter = Interpreter(
        AssetModels.map(context, AnalysisVersions.NIMA_MODEL_ASSET),
        Interpreter.Options().setNumThreads(1).setUseXNNPACK(true)
    )
    private val input: ByteBuffer = ByteBuffer
        .allocateDirect(AnalysisVersions.NIMA_SIDE * AnalysisVersions.NIMA_SIDE * 3 * 4)
        .order(ByteOrder.LITTLE_ENDIAN)
    private val output = Array(1) { FloatArray(10) }

    init {
        interpreter.allocateTensors()
    }

    fun score(bitmap: Bitmap, orientation: Int): Score =
        scoreBytes(NimaInput.fromBitmap(bitmap, orientation))

    fun scoreBytes(bytes: ByteArray): Score {
        input.clear()
        for (value in bytes) {
            input.putFloat(NimaInput.NORMALIZED_CHANNEL[value.toInt() and 255])
        }
        input.rewind()
        val inputSha = input.asReadOnlyBuffer().let { copy ->
            copy.rewind()
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            digest.update(copy)
            buildString(64) {
                for (byte in digest.digest()) append(String.format(java.util.Locale.ROOT, "%02x", byte.toInt() and 255))
            }
        }
        interpreter.run(input, output)
        val distribution = output[0].copyOf()
        var sum = 0.0
        for (value in distribution) {
            require(value.isFinite() && value >= 0f) { "Invalid NIMA distribution" }
            sum += value
        }
        require(sum > 0.0) { "Empty NIMA output" }
        var mean = 0.0
        for (bin in distribution.indices) mean += (bin + 1) * (distribution[bin] / sum)
        return Score(distribution, mean, inputSha)
    }

    override fun close() = interpreter.close()
}

/** Exact port of the probe's Pillow-compatible nearest sampling and normalization table. */
object NimaInput {

    const val SIDE = 224
    const val MAX_STRIP_BYTES = 4 * 1024 * 1024

    fun interface StripReader {
        /**
         * Decodes raw image rows `[top, bottom)` and passes a row reader `(localRow, dstArgb)`
         * where `0 <= localRow < bottom - top` and `dstArgb.size >= rawWidth`.
         */
        fun readStrip(top: Int, bottom: Int, consume: ((Int, IntArray) -> Unit) -> Unit)
    }

    val NORMALIZED_CHANNEL = FloatArray(256) { index -> (index / 127.5 - 1.0).toFloat() }

    fun stripHeight(rawWidth: Int, rawHeight: Int, maxStripBytes: Int = MAX_STRIP_BYTES): Int {
        require(rawWidth > 0 && rawHeight > 0) { "Invalid raw dimensions: ${rawWidth}x$rawHeight" }
        require(maxStripBytes > 0) { "Invalid maxStripBytes: $maxStripBytes" }
        val rows = maxStripBytes.toLong() / (rawWidth.toLong() * 4L)
        return rows.coerceIn(1L, rawHeight.toLong()).toInt()
    }

    fun nearestCoordinates(size: Int): IntArray {
        val coordinates = IntArray(SIDE)
        val step = size / SIDE.toDouble()
        var position = step * 0.5
        for (i in 0 until SIDE) {
            coordinates[i] = min(size - 1, position.toInt())
            position += step
        }
        return coordinates
    }

    /**
     * Samples full-resolution oriented `SIDE×SIDE` RGB8 bytes in bounded horizontal strips of raw
     * dimensions `[rawWidth] × [rawHeight]` so Android never allocates an entire 12–50MP bitmap.
     */
    fun sampleStrips(
        rawWidth: Int,
        rawHeight: Int,
        orientation: Int,
        maxStripBytes: Int = MAX_STRIP_BYTES,
        reader: StripReader
    ): ByteArray {
        require(rawWidth > 0 && rawHeight > 0) { "Invalid raw dimensions: ${rawWidth}x$rawHeight" }
        val safeOrient = if (orientation in 1..8) orientation else 1
        val swapped = safeOrient >= 5
        val orientedWidth = if (swapped) rawHeight else rawWidth
        val orientedHeight = if (swapped) rawWidth else rawHeight
        val xs = nearestCoordinates(orientedWidth)
        val ys = nearestCoordinates(orientedHeight)
        val rowScratch = IntArray(rawWidth)
        val out = ByteArray(SIDE * SIDE * 3)
        val sh = stripHeight(rawWidth, rawHeight, maxStripBytes)

        if (!swapped) {
            val rawRowForOutY = IntArray(SIDE) { oy ->
                if (safeOrient == 3 || safeOrient == 4) rawHeight - 1 - ys[oy] else ys[oy]
            }
            val rawColForOutX = IntArray(SIDE) { ox ->
                if (safeOrient == 2 || safeOrient == 3) rawWidth - 1 - xs[ox] else xs[ox]
            }
            var stripTop = 0
            while (stripTop < rawHeight) {
                val stripBottom = min(rawHeight, stripTop + sh)
                val outYs = (0 until SIDE).filter { rawRowForOutY[it] in stripTop until stripBottom }
                if (outYs.isNotEmpty()) {
                    reader.readStrip(stripTop, stripBottom) { copyRow ->
                        var lastRawRow = -1
                        for (oy in outYs) {
                            val rawRow = rawRowForOutY[oy]
                            if (rawRow != lastRawRow) {
                                copyRow(rawRow - stripTop, rowScratch)
                                lastRawRow = rawRow
                            }
                            val rowBase = oy * SIDE * 3
                            for (ox in 0 until SIDE) {
                                val pixel = rowScratch[rawColForOutX[ox]]
                                val base = rowBase + ox * 3
                                out[base] = ((pixel shr 16) and 255).toByte()
                                out[base + 1] = ((pixel shr 8) and 255).toByte()
                                out[base + 2] = (pixel and 255).toByte()
                            }
                        }
                    }
                }
                stripTop = stripBottom
            }
        } else {
            val rawRowForOutX = IntArray(SIDE) { ox ->
                if (safeOrient == 6 || safeOrient == 7) rawHeight - 1 - xs[ox] else xs[ox]
            }
            val rawColForOutY = IntArray(SIDE) { oy ->
                if (safeOrient == 7 || safeOrient == 8) rawWidth - 1 - ys[oy] else ys[oy]
            }
            var stripTop = 0
            while (stripTop < rawHeight) {
                val stripBottom = min(rawHeight, stripTop + sh)
                val outXs = (0 until SIDE).filter { rawRowForOutX[it] in stripTop until stripBottom }
                if (outXs.isNotEmpty()) {
                    reader.readStrip(stripTop, stripBottom) { copyRow ->
                        var lastRawRow = -1
                        for (ox in outXs) {
                            val rawRow = rawRowForOutX[ox]
                            if (rawRow != lastRawRow) {
                                copyRow(rawRow - stripTop, rowScratch)
                                lastRawRow = rawRow
                            }
                            for (oy in 0 until SIDE) {
                                val pixel = rowScratch[rawColForOutY[oy]]
                                val base = (oy * SIDE + ox) * 3
                                out[base] = ((pixel shr 16) and 255).toByte()
                                out[base + 1] = ((pixel shr 8) and 255).toByte()
                                out[base + 2] = (pixel and 255).toByte()
                            }
                        }
                    }
                }
                stripTop = stripBottom
            }
        }
        return out
    }

    fun fromBitmap(bitmap: Bitmap, orientation: Int): ByteArray {
        // Probe retags the software bitmap to sRGB before getPixels so wide-gamut sources are
        // sampled with the same interpretation; retagging does not convert pixel values.
        bitmap.setColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        val width = bitmap.width
        val height = bitmap.height
        val swapped = orientation >= 5
        val xs = nearestCoordinates(if (swapped) height else width)
        val ys = nearestCoordinates(if (swapped) width else height)
        val scratch = IntArray(maxOf(width, height))
        val out = ByteArray(SIDE * SIDE * 3)
        var index = 0
        for (y in 0 until SIDE) {
            val oy = ys[y]
            if (swapped) {
                bitmap.getPixels(scratch, 0, 1, if (orientation >= 7) width - 1 - oy else oy, 0, 1, height)
            } else {
                bitmap.getPixels(scratch, 0, width, 0, if (orientation >= 3) height - 1 - oy else oy, width, 1)
            }
            for (x in 0 until SIDE) {
                val ox = xs[x]
                var sx = ox
                var sy = oy
                when (orientation) {
                    2 -> sx = width - 1 - ox
                    3 -> {
                        sx = width - 1 - ox
                        sy = height - 1 - oy
                    }
                    4 -> sy = height - 1 - oy
                    5 -> {
                        sx = oy
                        sy = ox
                    }
                    6 -> {
                        sx = oy
                        sy = height - 1 - ox
                    }
                    7 -> {
                        sx = width - 1 - oy
                        sy = height - 1 - ox
                    }
                    8 -> {
                        sx = width - 1 - oy
                        sy = ox
                    }
                }
                val pixel = scratch[if (swapped) sy else sx]
                out[index++] = ((pixel shr 16) and 255).toByte()
                out[index++] = ((pixel shr 8) and 255).toByte()
                out[index++] = (pixel and 255).toByte()
            }
        }
        return out
    }
}
