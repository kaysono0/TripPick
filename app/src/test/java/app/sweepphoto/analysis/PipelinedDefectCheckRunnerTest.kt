package app.sweepphoto.analysis

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM contract of the overlapped Phase B runner (S4-2c-2 "D2'"):
 * - the produced evidence is identical to the sequential [CompositeDefectCheckRunner] (parity is a
 *   scheduling change only);
 * - every photo is decoded and measured exactly once, and decoded previews are always closed;
 * - the decode of photo N+1 really overlaps the measurement of photo N;
 * - per-photo failures become UNKNOWN, cancellation propagates and stats are reported.
 */
class PipelinedDefectCheckRunnerTest {

    private val open = EyeEvidence(EyeState.OPEN, faceCount = 1, reliableFaceCount = 1, minEyeBlink = 0.05f)
    private val closed = EyeEvidence(EyeState.CLOSED, faceCount = 1, reliableFaceCount = 1, minEyeBlink = 0.66f)

    @Test
    fun evidenceMatchesSequentialRunnerAndDecodesEachPhotoOnce() = runTest {
        val groups = listOf(
            group("g1", photo(1), photo(2)),
            group("g2", photo(2), photo(3))
        )
        val expected = CompositeDefectCheckRunner(
            PhotoDefectMeasurementSource { photo, _ -> measurementFor(photo.mediaId) }
        ).check(groups)

        val decoded = mutableListOf<Long>()
        val runner = PipelinedDefectCheckRunner<FakePreview>(
            decodePreview = { photo ->
                decoded += photo.mediaId
                FakePreview(photo.mediaId)
            },
            measurePreview = { photo, _, _ -> measurementFor(photo.mediaId) },
            dispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        val actual = runner.check(groups)

        assertEquals(expected, actual)
        assertEquals(listOf(1L, 2L, 3L), decoded)
    }

    @Test
    fun decodeOfNextPhotoOverlapsMeasurementOfCurrentOne() = runTest {
        val runner = PipelinedDefectCheckRunner<FakePreview>(
            decodePreview = { photo ->
                delay(10)
                FakePreview(photo.mediaId)
            },
            measurePreview = { photo, _, _ ->
                delay(10)
                measurementFor(photo.mediaId)
            },
            dispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        val startedAt = testScheduler.currentTime
        runner.check(listOf(group("g1", photo(1), photo(2), photo(3), photo(4))))
        val elapsed = testScheduler.currentTime - startedAt

        // Serial decode+measure would be 4 * (10 + 10) = 80 ms; overlapping gives about 50 ms.
        assertTrue("elapsed=$elapsed should be <= 65 ms", elapsed <= 65)
        assertTrue("elapsed=$elapsed should be > 40 ms", elapsed > 40)
    }

    @Test
    fun decodeFailureBecomesUnknownForBothSignalsAndBatchContinues() = runTest {
        val runner = PipelinedDefectCheckRunner<FakePreview>(
            decodePreview = { photo ->
                if (photo.mediaId == 2L) error("decode failed") else FakePreview(photo.mediaId)
            },
            measurePreview = { photo, _, _ -> measurementFor(photo.mediaId) },
            dispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        val result = runner.check(listOf(group("g1", photo(1), photo(2))))

        assertEquals(EyeState.OPEN, result.eyeByMediaKey["fixture:1"]!!.state)
        assertEquals(EyeState.UNKNOWN, result.eyeByMediaKey["fixture:2"]!!.state)
        assertEquals(BlurState.SHARP, result.blurByMediaKey["fixture:1"]!!.state)
        assertEquals(BlurState.UNKNOWN, result.blurByMediaKey["fixture:2"]!!.state)
    }

    @Test
    fun measureFailureBecomesUnknownAndBatchContinues() = runTest {
        val runner = PipelinedDefectCheckRunner<FakePreview>(
            decodePreview = { photo -> FakePreview(photo.mediaId) },
            measurePreview = { photo, _, _ ->
                if (photo.mediaId == 2L) error("measure failed") else measurementFor(photo.mediaId)
            },
            dispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        val result = runner.check(listOf(group("g1", photo(1), photo(2))))

        assertEquals(EyeState.OPEN, result.eyeByMediaKey["fixture:1"]!!.state)
        assertEquals(EyeState.UNKNOWN, result.eyeByMediaKey["fixture:2"]!!.state)
        assertEquals(BlurState.UNKNOWN, result.blurByMediaKey["fixture:2"]!!.state)
    }

    @Test
    fun blurMeasurementIsRequestedOnlyForTwoToTwentyFourPhotoGroups() = runTest {
        val blurFlags = mutableMapOf<Long, Boolean>()
        val many = (100L..124L).map(::photo)
        val runner = PipelinedDefectCheckRunner<FakePreview>(
            decodePreview = { photo -> FakePreview(photo.mediaId) },
            measurePreview = { photo, _, measureBlur ->
                blurFlags[photo.mediaId] = measureBlur
                measurementFor(photo.mediaId)
            },
            dispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        val result = runner.check(
            listOf(
                group("oversized", *many.toTypedArray()),
                group("small", photo(1), photo(2))
            )
        )

        assertEquals(25, blurFlags.values.count { !it })
        assertEquals(2, blurFlags.values.count { it })
        assertNull(result.blurGroupSummaryByGroupId["oversized"])
        assertTrue(result.blurGroupSummaryByGroupId.containsKey("small"))
        assertTrue(result.groupSummaryByGroupId.containsKey("oversized"))
    }

    @Test
    fun decodedPreviewsAreAlwaysClosed() = runTest {
        val previews = mutableListOf<FakePreview>()
        val runner = PipelinedDefectCheckRunner<FakePreview>(
            decodePreview = { photo ->
                FakePreview(photo.mediaId).also { previews += it }
            },
            measurePreview = { photo, _, _ ->
                if (photo.mediaId == 2L) error("measure failed") else measurementFor(photo.mediaId)
            },
            dispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        runner.check(listOf(group("g1", photo(1), photo(2), photo(3))))

        assertEquals(3, previews.size)
        assertTrue("all decoded previews must be closed", previews.all { it.closed })
    }

    @Test
    fun cancellationPropagatesAndClosesDecodedPreviews() = runTest {
        val previews = mutableListOf<FakePreview>()
        val runner = PipelinedDefectCheckRunner<FakePreview>(
            decodePreview = { photo ->
                if (photo.mediaId == 2L) throw CancellationException("cancelled")
                FakePreview(photo.mediaId).also { previews += it }
            },
            measurePreview = { photo, _, _ -> measurementFor(photo.mediaId) },
            dispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        var cancelled = false
        try {
            runner.check(listOf(group("g1", photo(1), photo(2), photo(3))))
        } catch (_: CancellationException) {
            cancelled = true
        }

        assertTrue(cancelled)
        assertTrue(previews.all { it.closed })
    }

    @Test
    fun statsAndCloseCallbackAreReported() = runTest {
        var stats: DefectPipelineStats? = null
        var closed = false
        val runner = PipelinedDefectCheckRunner<FakePreview>(
            decodePreview = { photo ->
                if (photo.mediaId == 3L) error("decode failed") else FakePreview(photo.mediaId)
            },
            measurePreview = { photo, _, _ ->
                if (photo.mediaId == 2L) error("measure failed") else measurementFor(photo.mediaId)
            },
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            onStats = { stats = it },
            onClose = { closed = true }
        )

        runner.check(listOf(group("g1", photo(1), photo(2), photo(3))))
        runner.close()

        val reported = requireNotNull(stats)
        assertEquals(3, reported.photos)
        assertEquals(1, reported.decodeWorkers)
        assertEquals(1, reported.measurements)
        assertEquals(1, reported.decodeFailures)
        assertEquals(1, reported.measureFailures)
        assertTrue(reported.wallMs >= 0)
        assertTrue(closed)
        assertFalse(reported.decodeMs < 0)
    }

    @Test
    fun twoDecodeWorkersProduceTheSameEvidenceAsSequential() = runTest {
        val groups = listOf(
            group("g1", photo(1), photo(2), photo(3)),
            group("g2", photo(2), photo(4))
        )
        val expected = CompositeDefectCheckRunner(
            PhotoDefectMeasurementSource { photo, _ -> measurementFor(photo.mediaId) }
        ).check(groups)

        val runner = PipelinedDefectCheckRunner<FakePreview>(
            decodePreview = { photo -> FakePreview(photo.mediaId) },
            measurePreview = { photo, _, _ -> measurementFor(photo.mediaId) },
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            decodeWorkers = 2
        )

        assertEquals(expected, runner.check(groups))
    }

    @Test
    fun twoDecodeWorkersOverlapDecodeButMeasurementStaysSingleThreaded() = runTest {
        val activeDecodes = AtomicInteger()
        val maxActiveDecodes = AtomicInteger()
        val activeMeasures = AtomicInteger()
        val maxActiveMeasures = AtomicInteger()
        val runner = PipelinedDefectCheckRunner<FakePreview>(
            decodePreview = { photo ->
                val now = activeDecodes.incrementAndGet()
                maxActiveDecodes.updateAndGet { maxOf(it, now) }
                delay(10)
                activeDecodes.decrementAndGet()
                FakePreview(photo.mediaId)
            },
            measurePreview = { photo, _, _ ->
                val now = activeMeasures.incrementAndGet()
                maxActiveMeasures.updateAndGet { maxOf(it, now) }
                delay(5)
                activeMeasures.decrementAndGet()
                measurementFor(photo.mediaId)
            },
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            decodeWorkers = 2
        )

        runner.check(listOf(group("g1", *(1L..8L).map(::photo).toTypedArray())))

        assertEquals("two decoders must run in parallel", 2, maxActiveDecodes.get())
        assertEquals("the shared Face Landmarker must stay single-threaded", 1, maxActiveMeasures.get())
    }

    @Test
    fun twoDecodeWorkersHideDecodeBehindMeasurementWhenDecodeIsTheBottleneck() = runTest {
        fun runner(workers: Int) = PipelinedDefectCheckRunner<FakePreview>(
            decodePreview = { photo ->
                delay(30)
                FakePreview(photo.mediaId)
            },
            measurePreview = { photo, _, _ ->
                delay(5)
                measurementFor(photo.mediaId)
            },
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            decodeWorkers = workers
        )
        val photos = (1L..8L).map(::photo).toTypedArray()

        val serialStart = testScheduler.currentTime
        runner(1).check(listOf(group("g1", *photos)))
        val serialElapsed = testScheduler.currentTime - serialStart
        val parallelStart = testScheduler.currentTime
        runner(2).check(listOf(group("g1", *photos)))
        val parallelElapsed = testScheduler.currentTime - parallelStart

        // 8 * 30 ms decode = 240 ms serial decode; measure is only 8 * 5 = 40 ms.
        assertTrue("serial=$serialElapsed should be >= 200 ms", serialElapsed >= 200)
        assertTrue("parallel=$parallelElapsed should be <= 160 ms", parallelElapsed <= 160)
        assertTrue("parallel=$parallelElapsed should be > 100 ms", parallelElapsed > 100)
    }

    @Test
    fun twoDecodeWorkersStillCloseEveryPreviewOnDecodeFailure() = runTest {
        val previews = mutableListOf<FakePreview>()
        val runner = PipelinedDefectCheckRunner<FakePreview>(
            decodePreview = { photo ->
                if (photo.mediaId == 2L) error("decode failed")
                FakePreview(photo.mediaId).also { previews += it }
            },
            measurePreview = { photo, _, _ -> measurementFor(photo.mediaId) },
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            decodeWorkers = 2
        )

        val result = runner.check(listOf(group("g1", photo(1), photo(2), photo(3))))

        assertEquals(EyeState.UNKNOWN, result.eyeByMediaKey["fixture:2"]!!.state)
        assertEquals(2, previews.size)
        assertTrue("all decoded previews must be closed", previews.all { it.closed })
    }

    @Test(expected = IllegalArgumentException::class)
    fun zeroDecodeWorkersIsRejected() {
        PipelinedDefectCheckRunner<FakePreview>(
            decodePreview = { photo -> FakePreview(photo.mediaId) },
            measurePreview = { photo, _, _ -> measurementFor(photo.mediaId) },
            decodeWorkers = 0
        )
    }

    private fun measurementFor(mediaId: Long): PhotoDefectMeasurement = when (mediaId) {
        1L, 100L -> PhotoDefectMeasurement(open, raw(face = 1.0, full = 1.0))
        2L, 101L -> PhotoDefectMeasurement(closed, raw(face = 0.5, full = 0.9))
        else -> PhotoDefectMeasurement(open, raw(face = 1.0, full = 1.0))
    }

    private class FakePreview(val mediaId: Long) : AutoCloseable {
        var closed = false

        override fun close() {
            closed = true
        }
    }

    private fun photo(mediaId: Long) = PhotoRef(
        volumeName = "fixture",
        mediaId = mediaId,
        uri = "file://fixture/$mediaId",
        sourceRevision = "rev"
    )

    private fun group(id: String, vararg photos: PhotoRef) = DefectCheckGroup(id, photos.toList())

    private fun raw(face: Double?, full: Double) = BlurEvaluator.Raw(
        hasReliableFace = face != null,
        faceSharpness = face,
        fullLaplacianVariance = full,
        meanLuma = 0.5,
        lumaStdDev = 0.2
    )
}
