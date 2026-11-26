package app.sweepphoto.analysis

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.graphics.Bitmap
import android.provider.MediaStore
import android.provider.MediaStore.Downloads
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.sweepphoto.media.AnalysisDecoder
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

/**
 * S4-2c-2 / D1 audit (2026-11-10): can the defect measurement reuse the Phase A 1024 analysis image
 * instead of re-decoding a second 1024 preview?
 *
 * It compares, per photo, the two Android image paths:
 * - **B (current Phase B)**: `AnalysisDecoder.decode(photo, 1024)` (platform `ImageDecoder` scaling
 *   and platform colour) → shared Face Landmarker detection → eye evidence + blur raw metrics.
 * - **A (Phase A reuse)**: 1536 decode → native resize-first + LittleCMS to sRGB packed RGB (the
 *   exact image `AnalysisPipeline` already produces) → ARGB bitmap → same shared detection/evaluation.
 *
 * The test does not assert numeric equality (the paths may differ slightly); it writes a JSON report
 * to the app's files dir and logs a compact summary. The decision (D1 reuse vs D3 parallel workers)
 * is made by the Lead from this report.
 *
 * Fixtures: local photos pushed to `Pictures/SweepPhotoEmu` on the emulator/device (see WORKFLOW).
 */
@RunWith(AndroidJUnit4::class)
class PhaseAImageEquivalenceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun phaseAImageVsPhaseBPreviewProduceComparableDefectEvidence() = runBlocking {
        grantReadPermission()
        val fixtures = queryFixtures()
        assertTrue(
            "No fixtures found in Pictures/SweepPhotoEmu. Push local fixtures first (see docs/WORKFLOW.md).",
            fixtures.isNotEmpty()
        )

        val decoder = AnalysisDecoder(context)
        val transformer = NativeImageTransformer(context)
        val session = FaceLandmarkerSession(context)
        val eyeEvaluator = EyeStateEvaluator(session)
        val blurEvaluator = BlurEvaluator(session)
        val rows = JSONArray()
        val names = fixtureNames()
        var eyeStateDiffs = 0
        var reliableFaceDiffs = 0
        var maxFaceSharpnessRelDiff = 0.0
        var maxFullLaplacianRelDiff = 0.0
        var maxMeanLumaDiff = 0.0
        var maxStdDevRelDiff = 0.0
        try {
            for (photo in fixtures) {
                val preliminary = phaseBPreviewPath(photo, decoder, session, eyeEvaluator, blurEvaluator)
                val reuse = phaseAImagePath(photo, decoder, transformer, session, eyeEvaluator, blurEvaluator)
                if (preliminary.eye.state != reuse.eye.state) eyeStateDiffs++
                if (preliminary.blur.hasReliableFace != reuse.blur.hasReliableFace) reliableFaceDiffs++
                maxFaceSharpnessRelDiff = maxOf(
                    maxFaceSharpnessRelDiff,
                    relativeDiff(preliminary.blur.faceSharpness, reuse.blur.faceSharpness)
                )
                maxFullLaplacianRelDiff = maxOf(
                    maxFullLaplacianRelDiff,
                    relativeDiff(preliminary.blur.fullLaplacianVariance, reuse.blur.fullLaplacianVariance)
                )
                maxMeanLumaDiff = maxOf(
                    maxMeanLumaDiff, abs(preliminary.blur.meanLuma - reuse.blur.meanLuma)
                )
                maxStdDevRelDiff = maxOf(
                    maxStdDevRelDiff, relativeDiff(preliminary.blur.lumaStdDev, reuse.blur.lumaStdDev)
                )
                rows.put(
                    JSONObject().apply {
                        put("mediaId", photo.mediaId)
                        put("name", names[photo.mediaId] ?: "")
                        put("bWidth", preliminary.width)
                        put("bHeight", preliminary.height)
                        put("aWidth", reuse.width)
                        put("aHeight", reuse.height)
                        put("bColorSpace", preliminary.colorSpace)
                        put("aColorSpace", reuse.colorSpace)
                        put("eyeB", preliminary.eye.state.name)
                        put("eyeA", reuse.eye.state.name)
                        put("minBlinkB", preliminary.eye.minEyeBlink ?: JSONObject.NULL)
                        put("minBlinkA", reuse.eye.minEyeBlink ?: JSONObject.NULL)
                        put("reliableFaceB", preliminary.blur.hasReliableFace)
                        put("reliableFaceA", reuse.blur.hasReliableFace)
                        put("faceSharpnessB", preliminary.blur.faceSharpness ?: JSONObject.NULL)
                        put("faceSharpnessA", reuse.blur.faceSharpness ?: JSONObject.NULL)
                        put("fullLaplacianB", preliminary.blur.fullLaplacianVariance)
                        put("fullLaplacianA", reuse.blur.fullLaplacianVariance)
                        put("meanLumaB", preliminary.blur.meanLuma)
                        put("meanLumaA", reuse.blur.meanLuma)
                        put("lumaStdDevB", preliminary.blur.lumaStdDev)
                        put("lumaStdDevA", reuse.blur.lumaStdDev)
                        put(
                            "fullLaplacianRelativeDiff",
                            relativeDiff(
                                preliminary.blur.fullLaplacianVariance,
                                reuse.blur.fullLaplacianVariance
                            )
                        )
                    }
                )
            }

            val summary = JSONObject().apply {
                put("fixtures", fixtures.size)
                put("eyeStateDiffs", eyeStateDiffs)
                put("reliableFaceDiffs", reliableFaceDiffs)
                put("maxFaceSharpnessRelativeDiff", maxFaceSharpnessRelDiff)
                put("maxFullLaplacianRelativeDiff", maxFullLaplacianRelDiff)
                put("maxMeanLumaAbsDiff", maxMeanLumaDiff)
                put("maxLumaStdDevRelativeDiff", maxStdDevRelDiff)
                put("paths", "B=ImageDecoder 1024 preview; A=Phase A 1536->native 1024 packed sRGB")
            }
            val report = JSONObject().apply {
                put("generatedAt", System.currentTimeMillis())
                put("summary", summary)
                put("photos", rows)
            }
            val json = report.toString(1)
            val file = File(context.filesDir, "phase-a-vs-phase-b-equivalence.json")
            file.writeText(json)
            // Persist a copy in Downloads so it survives the connected-test uninstall.
            runCatching {
                val values = ContentValues().apply {
                    put(Downloads.DISPLAY_NAME, "phase-a-vs-phase-b-equivalence.json")
                    put(Downloads.MIME_TYPE, "application/json")
                    put(Downloads.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    context.contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray()) }
                    val done = ContentValues().apply { put(Downloads.IS_PENDING, 0) }
                    context.contentResolver.update(uri, done, null, null)
                }
            }.onFailure { Log.w(TAG, "failed to persist report to Downloads", it) }
            Log.i(TAG, "audit summary $summary")
            Log.i(TAG, "audit report written to ${file.absolutePath}")
            // Also emit the full report to logcat in chunks so it survives a connected-test uninstall.
            var offset = 0
            while (offset < json.length) {
                val end = minOf(offset + 3000, json.length)
                Log.i(TAG, "REPORT ${json.substring(offset, end)}")
                offset = end
            }
        } finally {
            session.close()
        }
    }

    /** Current production Phase B path: second 1024 decode, shared detect, eye + blur measurement. */
    private suspend fun phaseBPreviewPath(
        photo: PhotoRef,
        decoder: AnalysisDecoder,
        session: FaceLandmarkerSession,
        eyeEvaluator: EyeStateEvaluator,
        blurEvaluator: BlurEvaluator
    ): Measurement {
        val decoded = decoder.decode(photo, AnalysisVersions.ANALYSIS_EDGE)
        return try {
            val bitmap = decoded.bitmap
            val pixels = blurEvaluator.capture(bitmap)
            val faces = session.detect(bitmap) // MediaPipe recycles the preview bitmap
            Measurement(
                eye = eyeEvaluator.evaluateWithDetection(faces, pixels.width, pixels.height),
                blur = blurEvaluator.analyze(pixels, faces),
                width = pixels.width,
                height = pixels.height,
                colorSpace = decoded.sourceColorSpaceName
            )
        } finally {
            decoded.close()
        }
    }

    /** Candidate D1 path: reuse the 1024 analysis image Phase A already builds (sRGB, Lanczos). */
    private suspend fun phaseAImagePath(
        photo: PhotoRef,
        decoder: AnalysisDecoder,
        transformer: NativeImageTransformer,
        session: FaceLandmarkerSession,
        eyeEvaluator: EyeStateEvaluator,
        blurEvaluator: BlurEvaluator
    ): Measurement {
        val decoded = decoder.decode(photo)
        return try {
            val bitmap = decoded.bitmap
            val size = transformer.thumbnailSize(bitmap.width, bitmap.height, decoded.orientation)
            val rgb = transformer.transform(bitmap, decoded.orientation, decoded.sourceIcc)
            check(rgb.size == size[0] * size[1] * 3) { "unexpected rgb size ${rgb.size}" }
            val analysisBitmap = bitmapFromPackedRgb(rgb, size[0], size[1])
            try {
                val pixels = blurEvaluator.capture(analysisBitmap)
                val faces = session.detect(analysisBitmap) // recycles analysisBitmap
                Measurement(
                    eye = eyeEvaluator.evaluateWithDetection(faces, pixels.width, pixels.height),
                    blur = blurEvaluator.analyze(pixels, faces),
                    width = pixels.width,
                    height = pixels.height,
                    colorSpace = "sRGB(LCMS phase A image)"
                )
            } finally {
                if (!analysisBitmap.isRecycled) analysisBitmap.recycle()
            }
        } finally {
            decoded.close()
        }
    }

    private fun bitmapFromPackedRgb(rgb: ByteArray, width: Int, height: Int): Bitmap {
        val argb = IntArray(width * height)
        var source = 0
        for (index in argb.indices) {
            val red = rgb[source].toInt() and 0xFF
            val green = rgb[source + 1].toInt() and 0xFF
            val blue = rgb[source + 2].toInt() and 0xFF
            source += 3
            argb[index] = (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(argb, 0, width, 0, 0, width, height)
        return bitmap
    }

    private fun queryFixtures(): List<PhotoRef> {
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(MediaStore.Images.Media._ID)
        val selection = "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
        val args = arrayOf("Pictures/SweepPhotoEmu%")
        val ids = mutableListOf<Long>()
        context.contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
            while (cursor.moveToNext()) ids += cursor.getLong(0)
        }
        return ids.map { id ->
            PhotoRef(
                volumeName = "external_primary",
                mediaId = id,
                uri = ContentUris.withAppendedId(collection, id).toString(),
                sourceRevision = "audit"
            )
        }
    }

    private fun fixtureNames(): Map<Long, String> {
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME)
        val selection = "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
        val args = arrayOf("Pictures/SweepPhotoEmu%")
        val names = mutableMapOf<Long, String>()
        context.contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
            while (cursor.moveToNext()) names[cursor.getLong(0)] = cursor.getString(1)
        }
        return names
    }

    private fun grantReadPermission() {
        runCatching {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName,
                Manifest.permission.READ_EXTERNAL_STORAGE
            )
        }
    }

    private fun relativeDiff(first: Double?, second: Double?): Double {
        if (first == null || second == null) return if (first == second) 0.0 else Double.MAX_VALUE
        val denominator = maxOf(abs(first), abs(second), 1e-9)
        return abs(first - second) / denominator
    }

    private data class Measurement(
        val eye: EyeEvidence,
        val blur: BlurEvaluator.Raw,
        val width: Int,
        val height: Int,
        val colorSpace: String
    )

    private companion object {
        const val TAG = "SweepPhotoAudit"
    }
}
