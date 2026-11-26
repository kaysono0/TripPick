package app.sweepphoto.analysis

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupingEngineTest {

    @Test
    fun identicalEmbeddingsBecomeOneGroup() {
        val embeddings = listOf(
            floatArrayOf(1f, 0f, 0f),
            floatArrayOf(1f, 0f, 0f),
            floatArrayOf(0f, 1f, 0f)
        )

        val groups = GroupingEngine.group(listOf("P001", "P002", "P003"), embeddings)

        assertEquals(2, groups.size)
        assertEquals(listOf("P001", "P002"), groups[0].photoKeys)
        assertEquals(listOf("P003"), groups[1].photoKeys)
    }

    @Test
    fun similarityBelowThresholdKeepsGroupsSeparate() {
        // Dot product 0.5 < 0.60 threshold.
        val embeddings = listOf(
            floatArrayOf(1f, 0f),
            floatArrayOf(0.5f, 0.8660254f)
        )

        val groups = GroupingEngine.group(listOf("P001", "P002"), embeddings)

        assertEquals(2, groups.size)
    }

    @Test
    fun completeLinkDoesNotMergeThroughAChain() {
        // A-B = 0.866 and B-C = 0.866 are similar, but A-C = 0.5 is not; complete-link must not
        // merge all three through the chain.
        val embeddings = listOf(
            floatArrayOf(1f, 0f),
            floatArrayOf(0.8660254f, 0.5f),
            floatArrayOf(0.5f, 0.8660254f)
        )

        val groups = GroupingEngine.group(listOf("P001", "P002", "P003"), embeddings)

        assertEquals(2, groups.size)
        assertTrue(groups.any { it.photoKeys == listOf("P001", "P002") })
        assertTrue(groups.any { it.photoKeys == listOf("P003") })
    }

    @Test
    fun nimaNearestCoordinatesMatchPillowRule() {
        val coordinates = NimaInput.nearestCoordinates(448)
        assertEquals(224, coordinates.size)
        assertEquals(1, coordinates.first())
        assertEquals(447, coordinates.last())
    }
}
