package app.sweepphoto.analysis

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S4-2c-2 contract of the combined Phase B runner: one measurement per photo feeds both the eye
 * evidence and the blur decision, while the ADR-0019/ADR-0020 semantics stay unchanged. Uses the
 * [PhotoDefectMeasurementSource] seam so no MediaPipe, device or private photo is involved.
 */
class CompositeDefectCheckRunnerTest {

    private val open = EyeEvidence(EyeState.OPEN, faceCount = 1, reliableFaceCount = 1, minEyeBlink = 0.05f)
    private val closed = EyeEvidence(EyeState.CLOSED, faceCount = 1, reliableFaceCount = 1, minEyeBlink = 0.66f)

    @Test
    fun oneMeasurementPerPhotoFeedsEyeAndBlurAndIsSharedAcrossGroups() = runTest {
        val calls = mutableListOf<String>()
        val pipeline = CompositeDefectCheckRunner(
            source = { photo, measureBlur ->
                calls += "${photo.mediaId}:$measureBlur"
                when (photo.mediaId) {
                    1L -> measurement(open, raw(face = 1.0, full = 1.0))
                    2L -> measurement(closed, raw(face = 0.5, full = 0.9))
                    else -> measurement(open, raw(face = 1.0, full = 1.0))
                }
            }
        )

        val result = pipeline.check(
            listOf(
                group("g1", photo(1), photo(2)),
                group("g2", photo(2), photo(3))
            )
        )

        // Each photo is decoded/measured once even though photo 2 appears in two groups.
        assertEquals(listOf("1:true", "2:true", "3:true"), calls)
        assertEquals(setOf("fixture:1", "fixture:2", "fixture:3"), result.eyeByMediaKey.keys)
        assertEquals(EyeState.OPEN, result.eyeByMediaKey["fixture:1"]!!.state)
        assertEquals(EyeState.CLOSED, result.eyeByMediaKey["fixture:2"]!!.state)
        // Blur decisions still come from the unchanged group evaluator: photo 2 is HARD vs photo 1.
        assertEquals(BlurState.SHARP, result.blurByMediaKey["fixture:1"]!!.state)
        assertEquals(BlurState.HARD_BLUR, result.blurByMediaKey["fixture:2"]!!.state)
        // The eye summary counts the closed photo; the blur summary counts the hard photo.
        assertEquals(
            DefectCodec.encodeGroupSummary(DefectRules.RULE_VERSION, checked = 2, closed = 1, unknown = 0),
            result.groupSummaryByGroupId["g1"]
        )
        // g2 also contains photo 2, so its eye summary counts the same closed photo.
        assertEquals(
            DefectCodec.encodeGroupSummary(DefectRules.RULE_VERSION, checked = 2, closed = 1, unknown = 0),
            result.groupSummaryByGroupId["g2"]
        )
        assertEquals(
            DefectCodec.encodeBlurGroupSummary(DefectRules.RULE_VERSION, checked = 2, hard = 1, unknown = 0),
            result.blurGroupSummaryByGroupId["g1"]
        )
    }

    @Test
    fun oversizedGroupSkipsBlurMeasurementButKeepsEyeEvidence() = runTest {
        val measuredBlurFlags = mutableListOf<Boolean>()
        val pipeline = CompositeDefectCheckRunner(
            source = { _, measureBlur ->
                measuredBlurFlags += measureBlur
                measurement(open, raw(face = 1.0, full = 1.0))
            }
        )
        val many = (1..25L).map(::photo)
        val result = pipeline.check(
            listOf(
                group("oversized", *many.toTypedArray()),
                group("small", photo(100), photo(101))
            )
        )

        // Photos of the 25-photo group skip the expensive blur metrics; the 2-photo group gets them.
        assertEquals(25, measuredBlurFlags.count { !it })
        assertEquals(2, measuredBlurFlags.count { it })
        assertEquals(27, result.eyeByMediaKey.size)
        // Blur evidence exists only for the in-range group, so the oversized group has no summary.
        assertEquals(setOf("fixture:100", "fixture:101"), result.blurByMediaKey.keys)
        assertNull(result.blurGroupSummaryByGroupId["oversized"])
        assertTrue(result.blurGroupSummaryByGroupId.containsKey("small"))
        // Eye summaries still cover both groups.
        assertTrue(result.groupSummaryByGroupId.containsKey("oversized"))
    }

    @Test
    fun failedMeasurementBecomesUnknownForBothSignalsWithoutAbortingTheBatch() = runTest {
        val pipeline = CompositeDefectCheckRunner(
            source = { photo, _ ->
                if (photo.mediaId == 2L) error("decode failed")
                measurement(open, raw(face = 1.0, full = 1.0))
            }
        )

        val result = pipeline.check(listOf(group("g1", photo(1), photo(2))))

        assertEquals(EyeState.OPEN, result.eyeByMediaKey["fixture:1"]!!.state)
        assertEquals(EyeState.UNKNOWN, result.eyeByMediaKey["fixture:2"]!!.state)
        assertEquals(BlurState.SHARP, result.blurByMediaKey["fixture:1"]!!.state)
        assertEquals(BlurState.UNKNOWN, result.blurByMediaKey["fixture:2"]!!.state)
        assertEquals(
            DefectCodec.encodeGroupSummary(DefectRules.RULE_VERSION, checked = 2, closed = 0, unknown = 1),
            result.groupSummaryByGroupId["g1"]
        )
        assertEquals(
            DefectCodec.encodeBlurGroupSummary(DefectRules.RULE_VERSION, checked = 2, hard = 0, unknown = 1),
            result.blurGroupSummaryByGroupId["g1"]
        )
    }

    @Test
    fun cancellationPropagatesAndStopsTheBatch() = runTest {
        var calls = 0
        val pipeline = CompositeDefectCheckRunner(
            source = { _, _ ->
                calls++
                if (calls == 2) throw CancellationException("cancelled")
                measurement(open, raw(face = 1.0, full = 1.0))
            }
        )

        var cancelled = false
        try {
            pipeline.check(listOf(group("g1", photo(1), photo(2), photo(3))))
        } catch (_: CancellationException) {
            cancelled = true
        }

        assertTrue(cancelled)
        assertEquals(2, calls)
    }

    @Test
    fun closeClosesAnAutoCloseableSource() {
        val source = object : PhotoDefectMeasurementSource, AutoCloseable {
            var closed = false

            override suspend fun measure(photo: PhotoRef, measureBlur: Boolean): PhotoDefectMeasurement =
                measurement(open, raw(face = 1.0, full = 1.0))

            override fun close() {
                closed = true
            }
        }

        CompositeDefectCheckRunner(source).close()

        assertTrue(source.closed)
    }

    private fun measurement(eye: EyeEvidence, blur: BlurEvaluator.Raw) =
        PhotoDefectMeasurement(eye = eye, blur = blur)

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
