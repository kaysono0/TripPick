package app.sweepphoto.debug

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.TextView
import app.sweepphoto.analysis.AnalysisFailure
import app.sweepphoto.analysis.AnalysisPipeline
import app.sweepphoto.analysis.AnalysisResult
import app.sweepphoto.analysis.GroupingEngine
import app.sweepphoto.analysis.NativeImageTransformer
import app.sweepphoto.analysis.PhotoRef
import app.sweepphoto.analysis.AnalysisVersions
import app.sweepphoto.media.AnalysisDecoder as MediaAnalysisDecoder
import app.sweepphoto.media.sha256Hex
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Debug-only golden harness (not part of release UI). Runs the production [AnalysisPipeline] over
 * probe fixtures pushed to the app's external files directory and writes per-photo diagnostics for
 * host-side comparison against the probe's recorded golden rows.
 *
 * Fixtures stay local (private photos are never committed); only aggregate evidence is committed.
 */
class AnalysisGoldenActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val status = TextView(this).apply { setPadding(48, 96, 48, 48) }
        setContentView(status)
        status.text = "analysis golden: starting…"
        val root = File(filesDir, "golden")
        Thread {
            val startedAt = SystemClock.elapsedRealtime()
            Log.i(TAG, "golden run started")
            val outcome = try {
                runGolden(root)
            } catch (error: Throwable) {
                Log.e(TAG, "golden run failed", error)
                File(root, "analysis-error.txt").writeText(Log.getStackTraceString(error))
                "error: ${error.message}"
            }
            Log.i(TAG, "golden run finished: $outcome")
            runOnUiThread {
                status.text = "$outcome\n${SystemClock.elapsedRealtime() - startedAt}ms"
            }
        }.start()
    }

    private fun runGolden(root: File): String = runBlocking {
        goldenStartedAt = SystemClock.elapsedRealtime()
        val manifestFile = File(root, "manifest.json")
        val manifestBytes = manifestFile.readBytes()
        val manifest = JSONObject(String(manifestBytes, Charsets.UTF_8))
        val items = manifest.getJSONArray("items")
        val rows = linkedMapOf<String, JSONObject>()
        val failures = JSONObject()
        val refs = ArrayList<PhotoRef>()
        val refItems = ArrayList<JSONObject>()
        for (index in 0 until items.length()) {
            val item = items.getJSONObject(index)
            if (item.getString("kind") == "exif_jpeg") continue
            val file = File(root, item.getString("file"))
            refs += PhotoRef(
                volumeName = "fixture",
                mediaId = refs.size.toLong(),
                uri = "file://${file.absolutePath}",
                sourceRevision = "fixture",
                localFile = file.absolutePath
            )
            refItems += item
        }

        val embeddingById = linkedMapOf<String, FloatArray>()
        val photoIds = ArrayList<String>()
        AnalysisPipeline(this@AnalysisGoldenActivity).use { pipeline ->
            pipeline.analyze(flowOf(*refs.toTypedArray())).collect { result ->
                when (result) {
                    is AnalysisResult.Success -> {
                        val item = refItems[result.feature.photo.mediaId.toInt()]
                        val id = item.getString("id")
                        val row = JSONObject()
                            .put("id", id)
                            .put("kind", item.getString("kind"))
                            .put("large_width", result.feature.largeWidth)
                            .put("large_height", result.feature.largeHeight)
                            .put("large_input_sha256", result.diagnostics.largeInputSha256)
                            .put("large_embedding", JSONArray(result.feature.embedding.map { it.toDouble() }))
                            .put("input_sha256", result.diagnostics.nimaInputSha256)
                            .put(
                                "distribution",
                                JSONArray(result.feature.nimaDistribution.map { it.toDouble() })
                            )
                            .put("mean", result.feature.nimaMean)
                            .put("orientation", result.diagnostics.sourceOrientation)
                            .put("source_width", result.diagnostics.sourceWidth)
                            .put("source_height", result.diagnostics.sourceHeight)
                            .put("decoded_width", result.diagnostics.decodedWidth)
                            .put("decoded_height", result.diagnostics.decodedHeight)
                            .put("source_color_space", result.diagnostics.sourceColorSpace)
                            .put("source_icc_sha256", result.diagnostics.sourceIccSha256 ?: "none")
                            .put("decode_path", result.diagnostics.decodePath)
                            .put("decode_ms", result.feature.decodeMs)
                            .put("preprocess_ms", result.feature.preprocessMs)
                            .put("large_inference_ms", result.feature.embedMs)
                            .put("nima_ms", result.feature.nimaMs)
                        rows[id] = row
                        if (item.getString("kind") == "photo") {
                            photoIds += id
                            embeddingById[id] = result.feature.embedding
                        }
                    }

                    is AnalysisResult.Failure -> {
                        val item = refItems[result.photo.mediaId.toInt()]
                        failures.put(item.getString("id"), failureText(result.error))
                    }
                }
            }
        }

        // EXIF 1–8 synthetic fixtures: verify orientation geometry/colors (pixel-exact probe parity
        // is not expected because the production decoder applies EXIF in ImageDecoder, while the
        // probe used a full BitmapFactory decode + native rotation for orientations 2–8).
        val decoder = MediaAnalysisDecoder(this@AnalysisGoldenActivity)
        val transformer = NativeImageTransformer(this@AnalysisGoldenActivity)
        for (index in 0 until items.length()) {
            val item = items.getJSONObject(index)
            if (item.getString("kind") != "exif_jpeg") continue
            try {
                val file = File(root, item.getString("file"))
                decoder.decodeFile(file).use { decoded ->
                    val rgb = transformer.transform(
                        decoded.bitmap,
                        decoded.orientation,
                        decoded.sourceIcc
                    )
                    val size = transformer.thumbnailSize(
                        decoded.bitmap.width,
                        decoded.bitmap.height,
                        decoded.orientation
                    )
                    val id = item.getString("id")
                    rows[id] = JSONObject()
                        .put("id", id)
                        .put("kind", item.getString("kind"))
                        .put("large_width", size[0])
                        .put("large_height", size[1])
                        .put("orientation", decoded.sourceOrientation)
                        .put("corner_rgb", cornerMeans(rgb, size[0], size[1]))
                }
            } catch (error: Throwable) {
                failures.put(item.getString("id"), "exif-check: ${error.message}")
            }
        }

        val groups = GroupingEngine.group(photoIds, photoIds.map { embeddingById.getValue(it) })
        val result = JSONObject()
            .put("schema", "sweepphoto-analysis-golden/v1")
            .put("device", JSONObject().put("model", Build.MODEL).put("sdk", Build.VERSION.SDK_INT))
            .put("model_version", AnalysisVersions.MODEL_VERSION)
            .put("analysis_version", AnalysisVersions.ANALYSIS_VERSION)
            .put("fixture_manifest_sha256", manifestBytes.sha256Hex())
            .put("source_mapping_sha256", manifest.optString("source_mapping_sha256", "none"))
            .put("photos", photoIds.size)
            .put("elapsed_ms", SystemClock.elapsedRealtime() - goldenStartedAt)
            .put("rows", JSONArray(rows.values.toList()))
            .put("groups", JSONArray(groups.map { JSONArray(it.photoKeys) }))
            .put("multi_groups", groups.count { it.photoKeys.size > 1 })
            .put("failures", failures)
        val memory = android.os.Debug.MemoryInfo()
        android.os.Debug.getMemoryInfo(memory)
        result.put("memory_after_pss_kb", memory.totalPss)
        File(root, "analysis-result.json").writeText(result.toString())
        "analysis golden: ${photoIds.size} photos, ${groups.size} groups, ${failures.length()} failures"
    }

    private fun failureText(failure: AnalysisFailure): String = when (failure) {
        is AnalysisFailure.DecodeFailed -> "DecodeFailed: ${failure.message}"
        is AnalysisFailure.Unexpected -> "Unexpected: ${failure.message}"
        is AnalysisFailure.ModelUnavailable -> "ModelUnavailable: ${failure.message}"
        else -> failure.toString()
    }

    /** 4 corner 16×16 block means of packed RGB8; used to verify EXIF orientation equivalence. */
    private fun cornerMeans(rgb: ByteArray, width: Int, height: Int): JSONArray {
        val block = minOf(16, width, height)
        val corners = arrayOf(0 to 0, width - block to 0, 0 to height - block, width - block to height - block)
        val values = JSONArray()
        for ((startX, startY) in corners) {
            var r = 0L
            var g = 0L
            var b = 0L
            for (y in startY until startY + block) {
                for (x in startX until startX + block) {
                    val offset = (y * width + x) * 3
                    r += rgb[offset].toInt() and 255
                    g += rgb[offset + 1].toInt() and 255
                    b += rgb[offset + 2].toInt() and 255
                }
            }
            val count = block * block
            values.put(r / count).put(g / count).put(b / count)
        }
        return values
    }

    private var goldenStartedAt = 0L

    private companion object {
        const val TAG = "SweepPhotoGolden"
    }
}
