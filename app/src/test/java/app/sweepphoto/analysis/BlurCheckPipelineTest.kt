package app.sweepphoto.analysis

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BlurCheckPipelineTest {

    @Test
    fun portraitReferenceAndFaceRatioDriveHardBlur() = runBlocking {
        val ref = photo(1)
        val candidate = photo(2)
        val pipeline = BlurCheckPipeline(
            PhotoBlurSource { photo ->
                when (photo.mediaId) {
                    1L -> raw(face = 1.0, full = 1.0, luma = 0.5, std = 0.2)
                    else -> raw(face = 0.5, full = 0.9, luma = 0.5, std = 0.2)
                }
            }
        )
        val result = pipeline.check(listOf(group("g1", ref, candidate)))

        assertEquals(BlurState.SHARP, result.blurByMediaKey[ref.mediaKey]!!.state)
        assertEquals(BlurState.HARD_BLUR, result.blurByMediaKey[candidate.mediaKey]!!.state)
        assertTrue(result.groupSummaryByGroupId["g1"]!!.contains("\"hard\":1"))
        pipeline.close()
    }

    @Test
    fun faceLessGroupIsUnknownAndNeverExcluded() = runBlocking {
        val a = photo(1)
        val b = photo(2)
        val pipeline = BlurCheckPipeline(
            PhotoBlurSource { raw(face = null, full = 1.0, luma = 0.5, std = 0.2) }
        )
        val result = pipeline.check(listOf(group("g1", a, b)))

        assertEquals(BlurState.UNKNOWN, result.blurByMediaKey[a.mediaKey]!!.state)
        assertEquals(BlurState.UNKNOWN, result.blurByMediaKey[b.mediaKey]!!.state)
        pipeline.close()
    }

    @Test
    fun exposureConfoundKeepsBorderlineBlurUncertain() = runBlocking {
        val ref = photo(1)
        val candidate = photo(2)
        val pipeline = BlurCheckPipeline(
            PhotoBlurSource { photo ->
                if (photo.mediaId == 1L) raw(face = 1.0, full = 1.0, luma = 0.6, std = 0.2)
                else raw(face = 0.65, full = 0.6, luma = 0.2, std = 0.2)
            }
        )
        val result = pipeline.check(listOf(group("g1", ref, candidate)))

        assertEquals(BlurState.UNCERTAIN, result.blurByMediaKey[candidate.mediaKey]!!.state)
        pipeline.close()
    }

    @Test
    fun failureOfOnePhotoBecomesUnknownAndDoesNotAbortBatch() = runBlocking {
        val ref = photo(1)
        val bad = photo(2)
        val pipeline = BlurCheckPipeline(
            PhotoBlurSource { photo ->
                if (photo.mediaId == 1L) raw(face = 1.0, full = 1.0, luma = 0.5, std = 0.2)
                else error("decode failed")
            }
        )
        val result = pipeline.check(listOf(group("g1", ref, bad)))

        assertEquals(BlurState.SHARP, result.blurByMediaKey[ref.mediaKey]!!.state)
        assertEquals(BlurState.UNKNOWN, result.blurByMediaKey[bad.mediaKey]!!.state)
        pipeline.close()
    }

    @Test
    fun oversizedGroupIsSkippedAndMissingMeansUnknown() = runBlocking {
        val photos = (1L..25L).map(::photo)
        val pipeline = BlurCheckPipeline(
            PhotoBlurSource { raw(face = 1.0, full = 1.0, luma = 0.5, std = 0.2) }
        )
        val result = pipeline.check(listOf(DefectCheckGroup("g25", photos)))

        assertTrue(result.blurByMediaKey.isEmpty())
        assertTrue(result.groupSummaryByGroupId.isEmpty())
        pipeline.close()
    }

    @Test
    fun summaryIsDeterministicJsonWithRuleVersionAndCounts() = runBlocking {
        val pipeline = portraitPipeline(
            referenceFace = 1.0,
            candidateFace = 0.5,
            candidateFull = 1.0
        )

        val result = pipeline.check(listOf(group("g1", photo(1), photo(2), photo(3))))

        assertEquals(
            "{\"schema\":1,\"ruleVersion\":${DefectRules.RULE_VERSION},\"checked\":3,\"hard\":1,\"unknown\":0}",
            result.groupSummaryByGroupId["g1"]
        )
    }

    @Test
    fun referenceIsTheHighestFaceSharpnessAndOthersCompareToIt() = runBlocking {
        val sharp = photo(1)
        val near = photo(2)
        val soft = photo(3)
        val pipeline = BlurCheckPipeline(
            PhotoBlurSource { photo ->
                when (photo.mediaId) {
                    1L -> raw(face = 1.0, full = 4.0, luma = 0.5, std = 0.2)
                    2L -> raw(face = 0.9, full = 4.0, luma = 0.5, std = 0.2)
                    else -> raw(face = 0.5, full = 4.0, luma = 0.5, std = 0.2)
                }
            }
        )

        // Deliberately pass the softest photo first: the reference is not the group order.
        val result = pipeline.check(listOf(group("g1", soft, near, sharp)))

        val reference = result.blurByMediaKey[sharp.mediaKey]!!
        assertEquals(BlurState.SHARP, reference.state)
        assertEquals(1f, reference.faceRatio!!, 1e-6f)
        assertEquals(1f, reference.fullRatio!!, 1e-6f)
        assertEquals(0.9f, result.blurByMediaKey[near.mediaKey]!!.faceRatio!!, 1e-6f)
        assertEquals(BlurState.SHARP, result.blurByMediaKey[near.mediaKey]!!.state)
        assertEquals(BlurState.HARD_BLUR, result.blurByMediaKey[soft.mediaKey]!!.state)
    }

    @Test
    fun directFullFrameRatioDrivesTheBorderlineFaceToHard() = runBlocking {
        // faceRatio 0.65 is borderline; the unaligned whole-frame ratio below 0.75 still makes it
        // HARD when exposure/contrast are comparable (S1b portrait cross-check).
        val pipeline = portraitPipeline(
            referenceFace = 1.0,
            candidateFace = 0.65,
            candidateFull = 2.0
        )

        val evidence = pipeline.check(listOf(group("g1", photo(1), photo(2))))
            .blurByMediaKey["fixture:2"]!!

        assertEquals(0.65f, evidence.faceRatio!!, 1e-6f)
        assertEquals(0.5f, evidence.fullRatio!!, 1e-6f)
        assertFalse(evidence.confound)
        assertEquals(BlurState.HARD_BLUR, evidence.state)
    }

    @Test
    fun comparableWholeFrameKeepsBorderlineFaceUncertain() = runBlocking {
        val pipeline = portraitPipeline(
            referenceFace = 1.0,
            candidateFace = 0.65,
            candidateFull = 4.0
        )

        val evidence = pipeline.check(listOf(group("g1", photo(1), photo(2))))
            .blurByMediaKey["fixture:2"]!!

        assertEquals(1f, evidence.fullRatio!!, 1e-6f)
        assertEquals(BlurState.UNCERTAIN, evidence.state)
    }

    @Test
    fun contrastDropCountsAsAConfoundAndBlocksHardBlur() = runBlocking {
        val pipeline = BlurCheckPipeline(
            PhotoBlurSource { photo ->
                if (photo.mediaId == 1L) raw(face = 1.0, full = 4.0, luma = 0.5, std = 0.2)
                else raw(face = 0.65, full = 2.0, luma = 0.5, std = 0.1) // contrast ratio 0.5
            }
        )

        val evidence = pipeline.check(listOf(group("g1", photo(1), photo(2))))
            .blurByMediaKey["fixture:2"]!!

        assertTrue(evidence.confound)
        assertEquals(BlurState.UNCERTAIN, evidence.state)
    }

    @Test
    fun landscapeGroupUsesAlignedFullFrameRatioWithoutFaces() = runBlocking {
        val width = BlurAlignment.PREVIEW_LONG_EDGE
        val height = 192
        val ref = landscapePattern(width, height)
        val candidate = boxBlur(ref, width, height)
        val pipeline = BlurCheckPipeline(
            PhotoBlurSource { photo ->
                if (photo.mediaId == 1L) {
                    raw(
                        face = null, full = 4.0, luma = 0.5, std = 0.2,
                        preview = ref, previewWidth = width, previewHeight = height
                    )
                } else {
                    raw(
                        face = null, full = 2.0, luma = 0.5, std = 0.2,
                        preview = candidate, previewWidth = width, previewHeight = height
                    )
                }
            }
        )

        val result = pipeline.check(listOf(group("g1", photo(1), photo(2))))

        assertEquals(BlurState.SHARP, result.blurByMediaKey["fixture:1"]!!.state)
        val candidateState = result.blurByMediaKey["fixture:2"]!!.state
        assertTrue(
            "landscape candidate should be evaluated, got $candidateState",
            candidateState == BlurState.HARD_BLUR || candidateState == BlurState.UNCERTAIN
        )
    }

    @Test
    fun singleReliableFaceWithNoPreviewDegradesGroupToUnknownUnderOption2() = runBlocking {
        // Option 2 requires MIN_PORTRAIT_MEMBERS (2) compatible portrait faces to enter portrait mode;
        // when only one member has a face and no landscape preview is supplied, both stay UNKNOWN.
        val pipeline = BlurCheckPipeline(
            PhotoBlurSource { photo ->
                if (photo.mediaId == 1L) raw(face = 1.0, full = 1.0, luma = 0.5, std = 0.2)
                else raw(face = null, full = 1.0, luma = 0.5, std = 0.2)
            }
        )

        val result = pipeline.check(listOf(group("g1", photo(1), photo(2))))

        assertEquals(BlurState.UNKNOWN, result.blurByMediaKey["fixture:1"]!!.state)
        assertEquals(BlurState.UNKNOWN, result.blurByMediaKey["fixture:2"]!!.state)
        assertEquals(
            "{\"schema\":1,\"ruleVersion\":${DefectRules.RULE_VERSION},\"checked\":2,\"hard\":0,\"unknown\":2}",
            result.groupSummaryByGroupId["g1"]
        )
    }

    @Test
    fun singleReliableFaceWithPreviewsFallsBackToLandscapeReference() = runBlocking {
        val width = BlurAlignment.PREVIEW_LONG_EDGE
        val height = 192
        val sharp = landscapePattern(width, height)
        val blurred = boxBlur(sharp, width, height)
        val pipeline = BlurCheckPipeline(
            PhotoBlurSource { photo ->
                if (photo.mediaId == 1L) {
                    raw(
                        face = 1.0,
                        full = 4.0,
                        luma = 0.5,
                        std = 0.2,
                        preview = sharp,
                        previewWidth = width,
                        previewHeight = height
                    ).copy(patchSharpness = 0.8)
                } else {
                    raw(
                        face = null,
                        full = 2.0,
                        luma = 0.5,
                        std = 0.2,
                        preview = blurred,
                        previewWidth = width,
                        previewHeight = height
                    ).copy(patchSharpness = 0.2)
                }
            }
        )

        val result = pipeline.check(listOf(group("g1", photo(1), photo(2))))

        assertEquals(BlurState.SHARP, result.blurByMediaKey["fixture:1"]!!.state)
        assertNull(result.blurByMediaKey["fixture:1"]!!.faceRatio)
        assertEquals(1f, result.blurByMediaKey["fixture:1"]!!.fullRatio!!, 1e-4f)
        assertTrue(result.blurByMediaKey["fixture:2"]!!.fullRatio!! < 0.9f)
    }

    @Test
    fun cancellationPropagatesAndStopsTheBatch() = runBlocking {
        var measuredAfterCancellation = false
        val pipeline = BlurCheckPipeline(
            PhotoBlurSource { photo ->
                when (photo.mediaId) {
                    1L -> raw(face = 1.0, full = 1.0, luma = 0.5, std = 0.2)
                    2L -> throw CancellationException("analysis cancelled")
                    else -> {
                        measuredAfterCancellation = true
                        raw(face = 1.0, full = 1.0, luma = 0.5, std = 0.2)
                    }
                }
            }
        )

        var cancellation: CancellationException? = null
        try {
            pipeline.check(listOf(group("g1", photo(1), photo(2), photo(3))))
        } catch (error: CancellationException) {
            cancellation = error
        }

        assertNotNull("cancellation must propagate", cancellation)
        assertFalse("photos after the cancellation point must not be measured", measuredAfterCancellation)
    }

    @Test
    fun eachPhotoIsMeasuredOnceAcrossGroups() = runBlocking {
        val calls = mutableListOf<Long>()
        val pipeline = BlurCheckPipeline(
            PhotoBlurSource { photo ->
                calls += photo.mediaId
                raw(face = 1.0, full = 1.0, luma = 0.5, std = 0.2)
            }
        )

        val result = pipeline.check(
            listOf(
                group("g1", photo(1), photo(2)),
                group("g2", photo(1), photo(3))
            )
        )

        assertEquals(listOf(1L, 2L, 3L), calls)
        assertEquals(setOf("fixture:1", "fixture:2", "fixture:3"), result.blurByMediaKey.keys)
    }

    @Test
    fun failedMeasurementIsNotRetriedInAnotherGroup() = runBlocking {
        val calls = mutableListOf<Long>()
        val pipeline = BlurCheckPipeline(
            PhotoBlurSource { photo ->
                calls += photo.mediaId
                if (photo.mediaId == 2L) error("decode failed")
                raw(face = 1.0, full = 1.0, luma = 0.5, std = 0.2)
            }
        )

        val result = pipeline.check(
            listOf(
                group("g1", photo(1), photo(2)),
                group("g2", photo(2), photo(3))
            )
        )

        assertEquals(listOf(1L, 2L, 3L), calls)
        assertEquals(BlurState.UNKNOWN, result.blurByMediaKey["fixture:2"]!!.state)
        assertEquals(BlurState.SHARP, result.blurByMediaKey["fixture:3"]!!.state)
    }

    @Test
    fun singlePhotoGroupIsSkippedWithoutMeasuring() = runBlocking {
        var measured = false
        val pipeline = BlurCheckPipeline(
            PhotoBlurSource {
                measured = true
                raw(face = 1.0, full = 1.0, luma = 0.5, std = 0.2)
            }
        )

        val result = pipeline.check(listOf(group("g1", photo(1))))

        assertFalse(measured)
        assertTrue(result.blurByMediaKey.isEmpty())
        assertTrue(result.groupSummaryByGroupId.isEmpty())
    }

    @Test
    fun twentyFourPhotoGroupIsCheckedAndSummarised() = runBlocking {
        val photos = (1L..24L).map(::photo)
        val pipeline = BlurCheckPipeline(
            PhotoBlurSource { raw(face = 1.0, full = 1.0, luma = 0.5, std = 0.2) }
        )

        val result = pipeline.check(listOf(DefectCheckGroup("g24", photos)))

        assertEquals(24, result.blurByMediaKey.size)
        assertEquals(
            "{\"schema\":1,\"ruleVersion\":${DefectRules.RULE_VERSION},\"checked\":24,\"hard\":0,\"unknown\":0}",
            result.groupSummaryByGroupId["g24"]
        )
    }

    @Test
    fun closeClosesAnAutoCloseableSource() {
        val source = object : PhotoBlurSource, AutoCloseable {
            var closed = false

            override suspend fun measure(photo: PhotoRef): BlurEvaluator.Raw =
                raw(face = 1.0, full = 1.0, luma = 0.5, std = 0.2)

            override fun close() {
                closed = true
            }
        }

        BlurCheckPipeline(source).close()

        assertTrue(source.closed)
    }

    @Test
    fun nonFiniteFaceRatioBecomesUnknownInsteadOfSharp() = runBlocking {
        // A perfectly flat aligned crop (sharpness 0) cannot produce a 0/0 face ratio: the reference
        // is still SHARP by contract, the other photo must fall back to UNKNOWN, not to SHARP/HARD.
        val pipeline = BlurCheckPipeline(
            PhotoBlurSource { _ -> raw(face = 0.0, full = 1.0, luma = 0.5, std = 0.2) }
        )

        val result = pipeline.check(listOf(group("g1", photo(1), photo(2))))

        assertEquals(BlurState.SHARP, result.blurByMediaKey["fixture:1"]!!.state)
        assertEquals(BlurState.UNKNOWN, result.blurByMediaKey["fixture:2"]!!.state)
    }

    @Test
    fun patchSharpnessFiltersFlatRegionsAndSelectsTexturedP90() {
        val width = 256
        val height = 256
        // Flat low-contrast image -> near-zero patch sharpness
        val flat = ByteArray(width * height) { 128.toByte() }
        assertTrue(BlurMetrics.patchSharpness(flat, width, height) < 1e-9)

        // Mostly flat sky (top 6 rows of 8x8 grid = 48 patches) + 16 textured patches at bottom (>= 8)
        val mixed = ByteArray(width * height) { idx ->
            val x = idx % width
            val y = idx / width
            if (y < 192) {
                128.toByte()
            } else {
                if ((x + y) % 2 == 0) 200.toByte() else 50.toByte()
            }
        }
        val mixedPatch = BlurMetrics.patchSharpness(mixed, width, height)
        val fullLv = BlurMetrics.laplacianVariance(mixed, width, height)
        // Textured-patch filtering prevents flat sky (75% of image) from diluting patch p90 down to fullLv.
        assertTrue("mixedPatch=$mixedPatch should exceed fullLv=$fullLv", mixedPatch > fullLv)
    }

    @Test
    fun landscapeReferenceSelectsHighestPatchSharpnessOverFullLaplacianVariance() {
        val width = BlurAlignment.PREVIEW_LONG_EDGE
        val height = 192
        val sharp = landscapePattern(width, height)
        val blurred = boxBlur(sharp, width, height)

        val p1 = photo(1)
        val p2 = photo(2)
        // p1 has inflated fullLaplacianVariance, while p2 has higher patchSharpness and crisp preview.
        val rawByKey = mapOf(
            p1.mediaKey to BlurEvaluator.Raw(
                hasReliableFace = false,
                faceSharpness = null,
                fullLaplacianVariance = 9.0,
                meanLuma = 0.5,
                lumaStdDev = 0.2,
                previewGray = blurred,
                previewWidth = width,
                previewHeight = height,
                patchSharpness = 0.2
            ),
            p2.mediaKey to BlurEvaluator.Raw(
                hasReliableFace = false,
                faceSharpness = null,
                fullLaplacianVariance = 1.0,
                meanLuma = 0.5,
                lumaStdDev = 0.2,
                previewGray = sharp,
                previewWidth = width,
                previewHeight = height,
                patchSharpness = 0.8
            )
        )
        val outcome = BlurGroupEvaluator().evaluate(DefectCheckGroup("g_land", listOf(p1, p2)), rawByKey)
        // p2 must be selected as reference (fullRatio=1.0), so p1 gets blurred ratio < 1.0.
        assertEquals(1.0f, outcome.evidenceByMediaKey[p2.mediaKey]!!.fullRatio!!, 1e-4f)
        assertTrue(outcome.evidenceByMediaKey[p1.mediaKey]!!.fullRatio!! < 0.9f)
    }

    @Test
    fun portraitScaleGuardMismatchFallsBackToAlignedLandscapeRatio() {
        val width = BlurAlignment.PREVIEW_LONG_EDGE
        val height = 192
        val sharp = landscapePattern(width, height)
        val blurred = boxBlur(sharp, width, height)
        val ref = photo(1)
        val cand = photo(2)
        val rawByKey = mapOf(
            ref.mediaKey to BlurEvaluator.Raw(
                hasReliableFace = true,
                faceSharpness = 2.0,
                fullLaplacianVariance = 4.0,
                meanLuma = 0.5,
                lumaStdDev = 0.2,
                previewGray = sharp,
                previewWidth = width,
                previewHeight = height,
                faceSharpnessSource = FaceSharpnessSource.ORIG_CROP,
                faceEyeDistancePx = 180.0,
                hardBlurFaceEligible = false
            ),
            cand.mediaKey to BlurEvaluator.Raw(
                hasReliableFace = true,
                faceSharpness = 1.9,
                fullLaplacianVariance = 2.0,
                meanLuma = 0.5,
                lumaStdDev = 0.2,
                previewGray = blurred,
                previewWidth = width,
                previewHeight = height,
                faceSharpnessSource = FaceSharpnessSource.ORIG_CROP,
                // Ratio 120/180 = 0.667 < 0.80 -> must fall back to aligned landscape ratio, not faceRatio.
                faceEyeDistancePx = 120.0,
                hardBlurFaceEligible = false
            )
        )

        val outcome = BlurGroupEvaluator().evaluate(group("g_scale", ref, cand), rawByKey)
        val ev = outcome.evidenceByMediaKey[cand.mediaKey]!!
        assertNull("scale-guard mismatch must not produce faceRatio", ev.faceRatio)
        assertNotNull("landscape fallback should produce fullRatio", ev.fullRatio)
        assertTrue(ev.fullRatio!! < 0.9f)
        assertTrue(ev.state != BlurState.HARD_BLUR)
    }

    @Test
    fun mismatchedFaceSharpnessSourcesDoNotCompareDirectly() {
        val width = BlurAlignment.PREVIEW_LONG_EDGE
        val height = 192
        val sharp = landscapePattern(width, height)
        val p1 = photo(1)
        val p2 = photo(2)
        val rawByKey = mapOf(
            p1.mediaKey to BlurEvaluator.Raw(
                hasReliableFace = true,
                faceSharpness = 2.2,
                fullLaplacianVariance = 4.0,
                meanLuma = 0.5,
                lumaStdDev = 0.2,
                previewGray = sharp,
                previewWidth = width,
                previewHeight = height,
                patchSharpness = 0.9,
                faceSharpnessSource = FaceSharpnessSource.ORIG_CROP,
                faceEyeDistancePx = 150.0,
                hardBlurFaceEligible = false
            ),
            p2.mediaKey to BlurEvaluator.Raw(
                hasReliableFace = true,
                faceSharpness = 1.1,
                fullLaplacianVariance = 4.0,
                meanLuma = 0.5,
                lumaStdDev = 0.2,
                previewGray = sharp,
                previewWidth = width,
                previewHeight = height,
                patchSharpness = 0.8,
                faceSharpnessSource = FaceSharpnessSource.PREVIEW_1024,
                faceEyeDistancePx = 90.0,
                hardBlurFaceEligible = true
            )
        )

        val outcome = BlurGroupEvaluator().evaluate(group("g_mismatch", p1, p2), rawByKey)
        // Only 1 member in ORIG_CROP and 1 in PREVIEW_1024 -> landscape fallback for both.
        assertNull(outcome.evidenceByMediaKey[p1.mediaKey]!!.faceRatio)
        assertNull(outcome.evidenceByMediaKey[p2.mediaKey]!!.faceRatio)
        assertEquals(BlurState.SHARP, outcome.evidenceByMediaKey[p1.mediaKey]!!.state)
    }

    private fun portraitPipeline(
        referenceFace: Double,
        candidateFace: Double,
        candidateFull: Double
    ) = BlurCheckPipeline(
        PhotoBlurSource { photo ->
            when (photo.mediaId) {
                1L -> raw(face = referenceFace, full = 4.0, luma = 0.5, std = 0.2)
                2L -> raw(face = candidateFace, full = candidateFull, luma = 0.5, std = 0.2)
                else -> raw(face = referenceFace, full = 4.0, luma = 0.5, std = 0.2)
            }
        }
    )

    private fun photo(mediaId: Long) = PhotoRef(
        volumeName = "fixture",
        mediaId = mediaId,
        uri = "file://fixture/$mediaId",
        sourceRevision = "rev"
    )

    private fun group(id: String, vararg photos: PhotoRef) = DefectCheckGroup(id, photos.toList())

    private fun raw(
        face: Double?,
        full: Double,
        luma: Double,
        std: Double,
        preview: ByteArray? = null,
        previewWidth: Int = 0,
        previewHeight: Int = 0
    ) = BlurEvaluator.Raw(
        hasReliableFace = face != null,
        faceSharpness = face,
        fullLaplacianVariance = full,
        meanLuma = luma,
        lumaStdDev = std,
        previewGray = preview,
        previewWidth = previewWidth,
        previewHeight = previewHeight
    )

    private fun landscapePattern(width: Int, height: Int): ByteArray =
        ByteArray(width * height) { index ->
            val x = index % width
            val y = index / width
            (((x * 13 + y * 7) % 251) * 3).toByte()
        }

    private fun boxBlur(source: ByteArray, width: Int, height: Int): ByteArray {
        val out = ByteArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                var sum = 0
                var count = 0
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        val sx = x + dx
                        val sy = y + dy
                        if (sx in 0 until width && sy in 0 until height) {
                            sum += source[sy * width + sx].toInt() and 0xFF
                            count++
                        }
                    }
                }
                out[y * width + x] = (sum / count).toByte()
            }
        }
        return out
    }
}
