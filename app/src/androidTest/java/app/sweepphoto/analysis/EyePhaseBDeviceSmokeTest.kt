package app.sweepphoto.analysis

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.sweepphoto.media.AnalysisDecoder
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Phase B device smoke test without any private photo: a generated flat PNG preview exercises the
 * real model asset mapping (uncompressed `models/face_landmarker.task`), Face Landmarker init,
 * the 1024 target-edge decode and the runner failure/summary path. A flat image must yield NO_FACE;
 * it is not an accuracy test (accuracy was gated on Mac fixtures and the S2 P60 probe).
 */
@RunWith(AndroidJUnit4::class)
class EyePhaseBDeviceSmokeTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun blankPreviewIsNoFace() = runBlocking {
        val bitmap = Bitmap.createBitmap(768, 1024, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(180, 180, 180))
        }
        try {
            FaceLandmarkerSession(context).use { session ->
                val result = session.detect(bitmap)
                assertFalse("FaceLandmarkerSession must not recycle caller bitmap", bitmap.isRecycled)
                assertEquals(0, result.blazeFaceCount)
                assertEquals(0, result.faces.size)

                // Guard against AOSP's immutable full-frame Bitmap.createBitmap fast path returning `src`.
                val immutableFull = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                val fullRect = CropRect(0, 0, immutableFull.width, immutableFull.height)
                val fullCrop = session.copyArgb8888Crop(immutableFull, fullRect)
                try {
                    assertNotSame("Full-frame ROI crop must detach from immutable source", immutableFull, fullCrop)
                    assertEquals(Bitmap.Config.ARGB_8888, fullCrop.config)
                    fullCrop.recycle()
                    assertFalse("Recycling cropped copy must leave immutable source alive", immutableFull.isRecycled)
                } finally {
                    if (!fullCrop.isRecycled) fullCrop.recycle()
                    if (!immutableFull.isRecycled) immutableFull.recycle()
                }

                // Non-ARGB_8888 crops must normalize to ARGB_8888 without leaking/recycling source.
                val rgb565 = bitmap.copy(Bitmap.Config.RGB_565, false)
                val subCrop = session.copyArgb8888Crop(rgb565, CropRect(0, 0, 200, 200))
                try {
                    assertNotSame(rgb565, subCrop)
                    assertEquals(Bitmap.Config.ARGB_8888, subCrop.config)
                    subCrop.recycle()
                    assertFalse(rgb565.isRecycled)
                } finally {
                    if (!subCrop.isRecycled) subCrop.recycle()
                    if (!rgb565.isRecycled) rgb565.recycle()
                }
            }
            EyeStateEvaluator(context).use { evaluator ->
                val evidence = withTimeout(120_000) { evaluator.evaluate(bitmap) }

                assertFalse("EyeStateEvaluator must not recycle caller bitmap", bitmap.isRecycled)
                assertEquals(EyeState.NO_FACE, evidence.state)
                assertEquals(0, evidence.faceCount)
                assertEquals(DefectRules.RULE_VERSION, evidence.ruleVersion)
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun evaluatorCloseWithoutEvaluateIsNoOp() {
        EyeStateEvaluator(context).close()
    }

    @Test
    fun pipelineDecodesGeneratedPreviewAndSummarisesGroup() = runBlocking {
        val file = File(context.cacheDir, "eye-phase-b-smoke.png")
        writeFlatPng(file, 1600, 1200, Color.rgb(200, 200, 200))
        val ref = PhotoRef(
            volumeName = "test",
            mediaId = 1,
            uri = "file://${file.absolutePath}",
            sourceRevision = "rev",
            localFile = file.absolutePath
        )
        try {
            AnalysisDecoder(context).decode(ref, AnalysisVersions.ANALYSIS_EDGE).use { decoded ->
                assertEquals(1024, maxOf(decoded.bitmap.width, decoded.bitmap.height))
                assertEquals(768, minOf(decoded.bitmap.width, decoded.bitmap.height))
                assertEquals(
                    "ImageDecoder-target-${AnalysisVersions.ANALYSIS_EDGE}",
                    decoded.decodePath.substringBefore(';')
                )
            }

            DefectCheckPipeline(context).use { pipeline ->
                val result = withTimeout(180_000) {
                    pipeline.check(listOf(DefectCheckGroup(groupId = "g1", photos = listOf(ref))))
                }

                val evidence = result.eyeByMediaKey[ref.mediaKey]
                assertNotNull("pipeline must report evidence for every checked photo", evidence)
                assertEquals(EyeState.NO_FACE, evidence!!.state)
                assertEquals(
                    DefectCodec.encodeGroupSummary(
                        ruleVersion = DefectRules.RULE_VERSION,
                        checked = 1,
                        closed = 0,
                        unknown = 1
                    ),
                    result.groupSummaryByGroupId["g1"]
                )
            }
        } finally {
            file.delete()
        }
    }

    private fun writeFlatPng(file: File, width: Int, height: Int, color: Int) {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            Canvas(bitmap).drawColor(color)
            file.outputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                    "PNG fixture compression failed"
                }
            }
        } finally {
            bitmap.recycle()
        }
    }
}
