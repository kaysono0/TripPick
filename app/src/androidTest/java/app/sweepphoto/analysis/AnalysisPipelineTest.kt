package app.sweepphoto.analysis

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Minimal D4 regression: the three-stage pipeline returns a result for a valid PNG fixture and
 * reports a per-photo failure (instead of crashing the batch) for a corrupt source. `first()`
 * cancels the flow after the first result, exercising channel/bitmap cleanup paths.
 */
@RunWith(AndroidJUnit4::class)
class AnalysisPipelineTest {

    private val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
    private val testContext = InstrumentationRegistry.getInstrumentation().context

    @Test
    fun validFixtureProducesFeatureAndCancelsCleanly() = runBlocking {
        val file = stageAsset("analysis/test_64.png")
        val ref = PhotoRef("test", 1, "file://${file.absolutePath}", "rev", localFile = file.absolutePath)
        AnalysisPipeline(targetContext).use { pipeline ->
            val result = withTimeout(120_000) { pipeline.analyze(flowOf(ref)).first() }
            assertTrue(
                "expected success, got ${(result as? AnalysisResult.Failure)?.error}",
                result is AnalysisResult.Success
            )
            val feature = (result as AnalysisResult.Success).feature
            assertTrue(feature.embedding.size == 1280)
            assertTrue(feature.nimaDistribution.size == 10)
        }
    }

    @Test
    fun corruptSourceIsReportedPerPhoto() = runBlocking {
        val file = File(targetContext.cacheDir, "corrupt-analysis.jpg").apply {
            writeText("not an image")
        }
        val ref = PhotoRef("test", 2, "file://${file.absolutePath}", "rev", localFile = file.absolutePath)
        AnalysisPipeline(targetContext).use { pipeline ->
            val result = withTimeout(120_000) { pipeline.analyze(flowOf(ref)).first() }
            assertTrue("expected failure, got $result", result is AnalysisResult.Failure)
        }
    }

    private fun stageAsset(name: String): File {
        val file = File(targetContext.cacheDir, name.substringAfterLast('/'))
        testContext.assets.open(name).use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
        return file
    }
}
