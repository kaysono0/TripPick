package app.sweepphoto.analysis

import app.sweepphoto.analysis.DefectRules.RULE_VERSION
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Failure/cancellation/summary contract of the Phase B runner (ADR-0017/ADR-0019). Uses the
 * [PhotoEyeChecker] seam so no MediaPipe, device or private photo is involved.
 */
class DefectCheckPipelineTest {

    @Test
    fun returnsEvidenceForEveryPhotoAndOneSummaryPerGroup() = runTest {
        val open = EyeEvidence(EyeState.OPEN, faceCount = 1, reliableFaceCount = 1, minEyeBlink = 0.05f)
        val closed = EyeEvidence(EyeState.CLOSED, faceCount = 1, reliableFaceCount = 1, minEyeBlink = 0.66f)
        val pipeline = DefectCheckPipeline(
            FakeEyeChecker(
                evidenceByMediaKey = mapOf(
                    photo(1).mediaKey to open,
                    photo(2).mediaKey to closed,
                    photo(3).mediaKey to EyeEvidence(EyeState.NO_FACE)
                )
            )
        )

        val result = pipeline.check(
            listOf(
                DefectCheckGroup("g1", listOf(photo(1), photo(2))),
                DefectCheckGroup("g2", listOf(photo(3)))
            )
        )

        assertEquals(setOf("test:1", "test:2", "test:3"), result.eyeByMediaKey.keys)
        assertEquals(open, result.eyeByMediaKey["test:1"])
        assertEquals(closed, result.eyeByMediaKey["test:2"])
        // Both groups are summarised; PARTIAL/UNKNOWN/NO_FACE count as "unknown" (never excluded).
        assertEquals(
            DefectCodec.encodeGroupSummary(RULE_VERSION, checked = 2, closed = 1, unknown = 0),
            result.groupSummaryByGroupId["g1"]
        )
        assertEquals(
            DefectCodec.encodeGroupSummary(RULE_VERSION, checked = 1, closed = 0, unknown = 1),
            result.groupSummaryByGroupId["g2"]
        )
    }

    @Test
    fun perPhotoFailureBecomesUnknownAndTheRestOfTheBatchContinues() = runTest {
        val closed = EyeEvidence(EyeState.CLOSED, faceCount = 1, reliableFaceCount = 1, minEyeBlink = 0.7f)
        val checkedMediaKeys = mutableListOf<String>()
        val pipeline = DefectCheckPipeline(
            FakeEyeChecker(
                evidenceByMediaKey = mapOf(photo(1).mediaKey to closed),
                failureByMediaKey = setOf(photo(2).mediaKey),
                onCheck = { ref -> checkedMediaKeys += ref.mediaKey }
            )
        )

        val result = pipeline.check(
            listOf(DefectCheckGroup("g1", listOf(photo(1), photo(2), photo(3))))
        )

        assertEquals(listOf("test:1", "test:2", "test:3"), checkedMediaKeys)
        assertEquals(EyeState.CLOSED, result.eyeByMediaKey["test:1"]?.state)
        val failed = result.eyeByMediaKey["test:2"]
        assertNotNull(failed)
        assertEquals(EyeState.UNKNOWN, failed!!.state)
        assertEquals(RULE_VERSION, failed.ruleVersion)
        // Checker fallback for photo 3 (NO_FACE) is carried through unchanged.
        assertEquals(EyeState.NO_FACE, result.eyeByMediaKey["test:3"]?.state)
        assertEquals(
            DefectCodec.encodeGroupSummary(RULE_VERSION, checked = 3, closed = 1, unknown = 2),
            result.groupSummaryByGroupId["g1"]
        )
    }

    @Test
    fun cancellationPropagatesAndStopsTheBatch() = runTest {
        var checkedAfterCancellation = false
        val pipeline = DefectCheckPipeline(
            object : PhotoEyeChecker {
                override suspend fun check(photo: PhotoRef): EyeEvidence {
                    when (photo.mediaKey) {
                        "test:1" -> return EyeEvidence(EyeState.OPEN)
                        "test:2" -> throw CancellationException("analysis cancelled")
                        else -> {
                            checkedAfterCancellation = true
                            return EyeEvidence(EyeState.OPEN)
                        }
                    }
                }
            }
        )

        var cancellation: CancellationException? = null
        try {
            pipeline.check(listOf(DefectCheckGroup("g1", listOf(photo(1), photo(2), photo(3)))))
        } catch (error: CancellationException) {
            cancellation = error
        }

        assertNotNull("cancellation must propagate", cancellation)
        assertTrue("photos after the cancellation point must not be checked", !checkedAfterCancellation)
    }

    @Test
    fun nativeModelErrorAlsoDegradesToOneUnknownPhoto() = runTest {
        val pipeline = DefectCheckPipeline(
            object : PhotoEyeChecker {
                override suspend fun check(photo: PhotoRef): EyeEvidence {
                    when (photo.mediaKey) {
                        "test:1" -> throw UnsatisfiedLinkError("mediapipe native library missing")
                        else -> return EyeEvidence(EyeState.OPEN)
                    }
                }
            }
        )

        val result = pipeline.check(listOf(DefectCheckGroup("g1", listOf(photo(1), photo(2)))))

        assertEquals(EyeState.UNKNOWN, result.eyeByMediaKey["test:1"]?.state)
        assertEquals(EyeState.OPEN, result.eyeByMediaKey["test:2"]?.state)
    }

    @Test
    fun emptyGroupListProducesEmptyResult() = runTest {
        val pipeline = DefectCheckPipeline(FakeEyeChecker())

        val result = pipeline.check(emptyList())

        assertTrue(result.eyeByMediaKey.isEmpty())
        assertTrue(result.groupSummaryByGroupId.isEmpty())
    }

    @Test
    fun samePhotoInTwoGroupsIsCheckedOnceButSummarisedPerGroup() = runTest {
        var checkCount = 0
        val pipeline = DefectCheckPipeline(
            FakeEyeChecker(onCheck = { checkCount++ }, evidenceByMediaKey = mapOf(photo(1).mediaKey to closed()))
        )

        val result = pipeline.check(
            listOf(
                DefectCheckGroup("g1", listOf(photo(1))),
                DefectCheckGroup("g2", listOf(photo(1)))
            )
        )

        assertEquals(1, checkCount)
        assertEquals(setOf("test:1"), result.eyeByMediaKey.keys)
        assertEquals(
            DefectCodec.encodeGroupSummary(RULE_VERSION, checked = 1, closed = 1, unknown = 0),
            result.groupSummaryByGroupId["g1"]
        )
        assertEquals(
            DefectCodec.encodeGroupSummary(RULE_VERSION, checked = 1, closed = 1, unknown = 0),
            result.groupSummaryByGroupId["g2"]
        )
    }

    @Test
    fun closeClosesTheOwnedChecker() {
        val checker = ClosableFakeEyeChecker()
        val pipeline = DefectCheckPipeline(checker)

        pipeline.close()

        assertTrue(checker.closed)
    }

    @Test
    fun unknownAndPartialStatesAreCountedAsNonExcluding() = runTest {
        val pipeline = DefectCheckPipeline(
            FakeEyeChecker(
                evidenceByMediaKey = mapOf(
                    photo(1).mediaKey to EyeEvidence(EyeState.UNKNOWN),
                    photo(2).mediaKey to EyeEvidence(EyeState.PARTIAL),
                    photo(3).mediaKey to EyeEvidence(EyeState.OPEN)
                )
            )
        )

        val result = pipeline.check(listOf(DefectCheckGroup("g1", listOf(photo(1), photo(2), photo(3)))))

        assertEquals(
            DefectCodec.encodeGroupSummary(RULE_VERSION, checked = 3, closed = 0, unknown = 2),
            result.groupSummaryByGroupId["g1"]
        )
        for (mediaKey in listOf("test:1", "test:2", "test:3")) {
            assertEquals(false, result.eyeByMediaKey[mediaKey]?.excludedFromRecommendation)
        }
    }

    @Test
    fun failedCheckerEvidenceKeepsDefaultUnknownFields() = runTest {
        val pipeline = DefectCheckPipeline(FakeEyeChecker(failureByMediaKey = setOf(photo(1).mediaKey)))

        val result = pipeline.check(listOf(DefectCheckGroup("g1", listOf(photo(1)))))

        val evidence = result.eyeByMediaKey["test:1"]
        assertNotNull(evidence)
        assertEquals(EyeState.UNKNOWN, evidence!!.state)
        assertEquals(0, evidence.faceCount)
        assertEquals(0, evidence.reliableFaceCount)
        assertNull(evidence.minEyeBlink)
        assertEquals(RULE_VERSION, evidence.ruleVersion)
    }

    private fun photo(id: Long) = PhotoRef(
        volumeName = "test",
        mediaId = id,
        uri = "content://test/$id",
        sourceRevision = "rev"
    )

    private fun closed() = EyeEvidence(EyeState.CLOSED, faceCount = 1, reliableFaceCount = 1, minEyeBlink = 0.7f)

    private class FakeEyeChecker(
        private val evidenceByMediaKey: Map<String, EyeEvidence> = emptyMap(),
        private val failureByMediaKey: Set<String> = emptySet(),
        private val onCheck: ((PhotoRef) -> Unit)? = null
    ) : PhotoEyeChecker {
        override suspend fun check(photo: PhotoRef): EyeEvidence {
            onCheck?.invoke(photo)
            if (photo.mediaKey in failureByMediaKey) throw IOException("simulated decode/model failure")
            return evidenceByMediaKey[photo.mediaKey] ?: EyeEvidence(EyeState.NO_FACE)
        }
    }

    private class ClosableFakeEyeChecker : PhotoEyeChecker, AutoCloseable {
        var closed = false

        override suspend fun check(photo: PhotoRef): EyeEvidence = EyeEvidence(EyeState.NO_FACE)

        override fun close() {
            closed = true
        }
    }
}
