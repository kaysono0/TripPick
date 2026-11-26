package app.sweepphoto.debug

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.TextView
import app.sweepphoto.analysis.AnalysisVersions
import app.sweepphoto.analysis.DefectCheckGroup
import app.sweepphoto.analysis.DefectCheckPipeline
import app.sweepphoto.analysis.DefectRules
import app.sweepphoto.analysis.PhotoRef
import app.sweepphoto.media.sha256Hex
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Debug-only eye golden harness (never packaged in release). Reads CEW/other local fixtures pushed
 * to the app external files directory `eye-golden/` (manifest + images), runs the production
 * `DefectCheckPipeline` on P60, and writes an aggregate result JSON for host-side validation.
 *
 * Private/research fixture images are never committed to Git or shipped; only aggregate evidence is
 * kept. This is a device-path smoke/validation of decode + model asset + eye states, not a product
 * UI or accuracy calibration.
 */
class EyeGoldenActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val status = TextView(this).apply { setPadding(48, 96, 48, 48) }
        setContentView(status)
        status.text = "eye golden: starting…"
        val root = File(filesDir, intent.getStringExtra("fixture") ?: "eye-golden")
        Thread {
            val started = SystemClock.elapsedRealtime()
            Log.i(TAG, "eye golden started at $root")
            val outcome = try {
                runGolden(root)
            } catch (error: Throwable) {
                Log.e(TAG, "eye golden failed", error)
                File(root, "eye-golden-error.txt").writeText(Log.getStackTraceString(error))
                "error: ${error.message}"
            }
            Log.i(TAG, "eye golden finished: $outcome")
            runOnUiThread {
                status.text = "$outcome\n${SystemClock.elapsedRealtime() - started}ms"
            }
        }.start()
    }

    private fun runGolden(root: File): String = runBlocking {
        val started = SystemClock.elapsedRealtime()
        val manifestBytes = File(root, "manifest.json").readBytes()
        val manifest = JSONObject(String(manifestBytes, Charsets.UTF_8))
        val items = manifest.getJSONArray("items")
        val refs = LinkedHashMap<String, PhotoRef>()
        val labels = LinkedHashMap<String, String>()
        val groups = LinkedHashMap<String, MutableList<PhotoRef>>()
        for (index in 0 until items.length()) {
            val item = items.getJSONObject(index)
            val file = File(root, item.getString("file"))
            val id = item.getString("id")
            val ref = PhotoRef(
                volumeName = "fixture",
                mediaId = index.toLong(),
                uri = "file://${file.absolutePath}",
                sourceRevision = "fixture",
                localFile = file.absolutePath
            )
            refs[id] = ref
            labels[id] = item.optString("label", "unknown")
            groups.getOrPut(item.optString("group", "g")) { ArrayList<PhotoRef>() }.add(ref)
        }
        val checkGroups = groups.map { (groupId, photos) -> DefectCheckGroup(groupId, photos) }
        val result = JSONObject()
            .put("schema", "sweepphoto-eye-golden/v1")
            .put("device", JSONObject().put("model", Build.MODEL).put("sdk", Build.VERSION.SDK_INT))
            .put("analysis_version", AnalysisVersions.ANALYSIS_VERSION)
            .put("rule_version", DefectRules.RULE_VERSION)
            .put("manifest_sha256", manifestBytes.sha256Hex())
            .put("items_count", refs.size)
            .put("groups_count", groups.size)
        val rows = JSONArray()
        var closedFound = 0
        var openFound = 0
        var unknownFound = 0
        DefectCheckPipeline(this@EyeGoldenActivity).use { pipeline ->
            val checked = pipeline.check(checkGroups)
            for ((id, ref) in refs) {
                val evidence = checked.eyeByMediaKey[ref.mediaKey]
                val row = JSONObject()
                    .put("id", id)
                    .put("label", labels[id])
                    .put("state", evidence?.state?.name ?: "MISSING")
                    .put("face_count", evidence?.faceCount ?: 0)
                    .put("reliable_face_count", evidence?.reliableFaceCount ?: 0)
                    .put("min_eye_blink", evidence?.minEyeBlink ?: JSONObject.NULL)
                    .put("rule_version", evidence?.ruleVersion ?: JSONObject.NULL)
                rows.put(row)
                when (evidence?.state) {
                    app.sweepphoto.analysis.EyeState.CLOSED -> closedFound++
                    app.sweepphoto.analysis.EyeState.OPEN -> openFound++
                    app.sweepphoto.analysis.EyeState.UNKNOWN,
                    app.sweepphoto.analysis.EyeState.NO_FACE,
                    app.sweepphoto.analysis.EyeState.PARTIAL -> unknownFound++
                    null -> unknownFound++
                }
            }
            val groupSummaries = JSONObject()
            for ((groupId, summary) in checked.groupSummaryByGroupId) groupSummaries.put(groupId, summary)
            result.put("group_summaries", groupSummaries)
        }
        val memory = Debug.MemoryInfo()
        Debug.getMemoryInfo(memory)
        result.put("elapsed_ms", SystemClock.elapsedRealtime() - started)
        result.put("memory_after_pss_kb", memory.totalPss)
        result.put("rows", rows)
        result.put("found", JSONObject().put("closed", closedFound).put("open", openFound).put("unknown", unknownFound))
        // Label checks are host-side by design (fixture labels never enter production code).
        File(root, "eye-golden-result.json").writeText(result.toString())
        "eye golden: ${refs.size} photos, ${groups.size} groups, closed=$closedFound open=$openFound unknown=$unknownFound"
    }

    private companion object {
        const val TAG = "SweepPhotoEyeGolden"
    }
}
