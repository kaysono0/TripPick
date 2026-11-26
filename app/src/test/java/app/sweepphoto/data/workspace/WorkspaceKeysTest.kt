package app.sweepphoto.data.workspace

import app.sweepphoto.analysis.AnalysisVersions
import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.DateSource
import app.sweepphoto.data.db.FormatSafety
import app.sweepphoto.data.db.MediaItemEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceKeysTest {

    @Test
    fun scopeKeyMatchesHandoffFormat() {
        val scope = AnalysisScope("2026-10-01", "2026-10-31")

        assertEquals(
            "range:2026-10-01..2026-10-31|sim:0.60|analysis:${AnalysisVersions.ANALYSIS_VERSION}" +
                "|model:${AnalysisVersions.MODEL_VERSION}",
            WorkspaceKeys.scopeKey(scope)
        )
    }

    @Test
    fun scopeKeyChangesWhenRangeSimilarityOrVersionChanges() {
        val base = WorkspaceKeys.scopeKey(AnalysisScope("2026-10-01", "2026-10-31"))
        val otherRange = WorkspaceKeys.scopeKey(AnalysisScope("2026-10-01", "2026-10-30"))
        val otherSimilarity = WorkspaceKeys.scopeKey(AnalysisScope("2026-10-01", "2026-10-31", 0.55f))

        assertEquals(3, setOf(base, otherRange, otherSimilarity).size)
    }

    @Test
    fun sourceRevisionPrefersGenerationThenProviderVersion() {
        val item = mediaItem(generationModified = "gen-7", providerVersion = "prov-3")
        assertEquals("gen-7", WorkspaceKeys.sourceRevision(item))

        val providerOnly = mediaItem(generationModified = null, providerVersion = "prov-3")
        assertEquals("prov-3", WorkspaceKeys.sourceRevision(providerOnly))
    }

    @Test
    fun sourceRevisionFallsBackToAValueThatStillReflectsFileChanges() {
        val noVersions = mediaItem(generationModified = null, providerVersion = null)

        assertEquals("size:1024;taken:1700000000000", WorkspaceKeys.sourceRevision(noVersions))
    }

    private fun mediaItem(generationModified: String?, providerVersion: String?) = MediaItemEntity(
        volumeName = "external_primary",
        mediaId = 1L,
        uri = "content://media/external_primary/images/media/1",
        providerVersion = providerVersion,
        generationModified = generationModified,
        sizeBytes = 1024,
        mimeType = "image/jpeg",
        width = 100,
        height = 100,
        takenAtMs = 1_700_000_000_000,
        dateKey = "2026-10-22",
        dateSource = DateSource.TAKEN,
        utcOffsetSeconds = null,
        bucketId = null,
        bucketName = null,
        formatSafety = FormatSafety.STATIC_VERIFIED,
        availability = Availability.AVAILABLE,
        indexedAtMs = 1_700_000_000_000
    )
}
