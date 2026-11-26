package app.sweepphoto.media

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.sweepphoto.analysis.AnalysisPipeline
import app.sweepphoto.analysis.AnalysisResult
import app.sweepphoto.analysis.PhotoRef
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * ADR-0018 acceptance: static HEIF/HEIC enters the same analysis chain as JPEG/PNG.
 *
 * The fixtures are synthetic (gradient + shapes) so no private photo is committed. The twin JPEG is
 * the same pixels encoded as JPEG, which must produce a nearly identical MobileNet embedding — a
 * regression guard that the HEIF color/orientation path is not silently shifted (e.g. P3 treated as
 * sRGB).
 */
@RunWith(AndroidJUnit4::class)
class HeifAnalysisTest {

    private val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
    private val testContext = InstrumentationRegistry.getInstrumentation().context

    @Test
    fun heifStaticIsAnalysedAndMatchesItsJpegTwin() = runBlocking {
        val heif = stageAsset("heif_srgb.heic")
        val jpeg = stageAsset("heif_twin.jpg")
        val heifFeature = analyse(heif, mediaId = 9001L)
        val jpegFeature = analyse(jpeg, mediaId = 9002L)

        assertEquals(1280, heifFeature.embedding.size)
        assertEquals(10, heifFeature.nimaDistribution.size)
        val similarity = cosine(heifFeature.embedding, jpegFeature.embedding)
        println(
            "HEIF twin embedding similarity=$similarity " +
                "heifNima=${heifFeature.nimaMean} jpegNima=${jpegFeature.nimaMean} " +
                "heifDecode=${heifFeature.decodeMs} jpegDecode=${jpegFeature.decodeMs}"
        )
        assertTrue("HEIF/JPEG twin embedding similarity too low: $similarity", similarity > 0.95f)
        assertTrue(
            "HEIF/JPEG twin NIMA mean shifted: ${heifFeature.nimaMean} vs ${jpegFeature.nimaMean}",
            kotlin.math.abs(heifFeature.nimaMean - jpegFeature.nimaMean) < 0.35
        )
    }

    @Test
    fun rotatedHeifIsAnalysed() = runBlocking {
        val feature = analyse(stageAsset("heif_orient6.heic"), mediaId = 9003L)
        assertEquals(1280, feature.embedding.size)
        assertEquals(10, feature.nimaDistribution.size)
    }

    @Test
    fun heifAndJpegThroughputIsLogged() = runBlocking {
        val heif = stageAsset("heif_srgb.heic")
        val jpeg = stageAsset("heif_twin.jpg")
        val heifMs = timeBatch(heif, count = 6, startMediaId = 9100L) / 6.0
        val jpegMs = timeBatch(jpeg, count = 6, startMediaId = 9200L) / 6.0
        println("pipeline per-photo ms: heif=$heifMs jpeg=$jpegMs ratio=${heifMs / jpegMs}")
        // HEIF hardware/software HEVC decode may be slower than JPEG, but it must stay in the same
        // order of magnitude for batch analysis to remain usable.
        assertTrue("Unexpected HEIF/JPEG cost ratio: ${heifMs / jpegMs}", heifMs / jpegMs < 5.0)
    }

    private suspend fun analyse(file: File, mediaId: Long): app.sweepphoto.analysis.PhotoFeature {
        val ref = PhotoRef("test", mediaId, "file://${file.absolutePath}", "rev-$mediaId", localFile = file.absolutePath)
        AnalysisPipeline(targetContext).use { pipeline ->
            val result = withTimeout(120_000) { pipeline.analyze(flowOf(ref)).first() }
            assertTrue(
                "expected analysis success, got ${(result as? AnalysisResult.Failure)?.error}",
                result is AnalysisResult.Success
            )
            return (result as AnalysisResult.Success).feature
        }
    }

    private suspend fun timeBatch(file: File, count: Int, startMediaId: Long): Double {
        val refs = (0 until count).map { offset ->
            val mediaId = startMediaId + offset
            PhotoRef("test", mediaId, "file://${file.absolutePath}", "rev-$mediaId", localFile = file.absolutePath)
        }
        AnalysisPipeline(targetContext).use { pipeline ->
            val started = System.nanoTime()
            val results = withTimeout(240_000) { pipeline.analyze(refs.asFlow()).toList() }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
            assertTrue("unexpected failures: $results", results.all { it is AnalysisResult.Success })
            return elapsedMs
        }
    }

    private fun cosine(left: FloatArray, right: FloatArray): Float {
        var dot = 0.0
        var leftNorm = 0.0
        var rightNorm = 0.0
        for (i in left.indices) {
            dot += left[i] * right[i]
            leftNorm += left[i] * left[i]
            rightNorm += right[i] * right[i]
        }
        return (dot / (kotlin.math.sqrt(leftNorm) * kotlin.math.sqrt(rightNorm))).toFloat()
    }

    private fun stageAsset(name: String): File {
        val file = File(targetContext.cacheDir, name)
        testContext.assets.open(name).use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
        return file
    }
}
