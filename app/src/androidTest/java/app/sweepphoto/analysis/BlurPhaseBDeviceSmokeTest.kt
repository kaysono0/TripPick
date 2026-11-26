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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * S4-1a device smoke test without any private photo: a generated flat PNG exercises the real model
 * asset mapping (uncompressed `models/face_landmarker.task`), Face Landmarker init, the 1024
 * target-edge decode and the pipeline UNKNOWN path. A flat image must never yield a reliable face;
 * this is not an accuracy test (accuracy was gated on Mac fixtures, S1b/S4-0).
 */
@RunWith(AndroidJUnit4::class)
class BlurPhaseBDeviceSmokeTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun flatPreviewHasNoReliableFaceButFullFrameStats() {
        val bitmap = Bitmap.createBitmap(768, 1024, Bitmap.Config.ARGB_8888)
        try {
            Canvas(bitmap).drawColor(Color.rgb(180, 180, 180))
            BlurEvaluator(context).use { evaluator ->
                val raw = evaluator.analyze(bitmap)

                assertFalse("BlurEvaluator must not recycle caller bitmap", bitmap.isRecycled)
                assertFalse(raw.hasReliableFace)
                assertNull(raw.faceSharpness)
                assertEquals(0.0, raw.faceShortSidePx, 1e-9)
                assertEquals(180.0 / 255.0, raw.meanLuma, 1e-3)
                assertTrue("flat luma has no contrast", raw.lumaStdDev < 1e-3)
                assertTrue("flat luma has no Laplacian response", raw.fullLaplacianVariance < 1e-9)
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun evaluatorCloseWithoutAnalyzeIsNoOp() {
        BlurEvaluator(context).close()
    }

    @Test
    fun pipelineDecodesGeneratedGroupAndReportsUnknown() = runBlocking {
        val first = File(context.cacheDir, "blur-phase-b-smoke-1.png")
        val second = File(context.cacheDir, "blur-phase-b-smoke-2.png")
        writeFlatPng(first, 1600, 1200, Color.rgb(200, 200, 200))
        writeFlatPng(second, 1600, 1200, Color.rgb(120, 120, 120))
        val photos = listOf(
            fileRef(first, mediaId = 1),
            fileRef(second, mediaId = 2)
        )
        try {
            AnalysisDecoder(context).decode(photos[0], AnalysisVersions.ANALYSIS_EDGE).use { decoded ->
                assertEquals(1024, maxOf(decoded.bitmap.width, decoded.bitmap.height))
                assertEquals(768, minOf(decoded.bitmap.width, decoded.bitmap.height))
            }

            BlurCheckPipeline(context).use { pipeline ->
                val result = withTimeout(180_000) {
                    pipeline.check(listOf(DefectCheckGroup(groupId = "g1", photos = photos)))
                }

                for (photo in photos) {
                    val evidence = result.blurByMediaKey[photo.mediaKey]
                    assertNotNull("pipeline must report evidence for every checked photo", evidence)
                    assertEquals(BlurState.UNKNOWN, evidence!!.state)
                }
                assertEquals(
                    DefectCodec.encodeBlurGroupSummary(
                        ruleVersion = DefectRules.RULE_VERSION,
                        checked = 2,
                        hard = 0,
                        unknown = 2
                    ),
                    result.groupSummaryByGroupId["g1"]
                )
            }
        } finally {
            first.delete()
            second.delete()
        }
    }

    private fun fileRef(file: File, mediaId: Long) = PhotoRef(
        volumeName = "test",
        mediaId = mediaId,
        uri = "file://${file.absolutePath}",
        sourceRevision = "rev",
        localFile = file.absolutePath
    )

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
