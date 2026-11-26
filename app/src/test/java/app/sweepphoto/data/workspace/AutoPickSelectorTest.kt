package app.sweepphoto.data.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoPickSelectorTest {

    @Test
    fun takesFirstNFromKInListOrder() {
        val groups = listOf(
            WorkspaceFixtures.workspaceGroup("g:1", listOf(1L, 2L)),
            WorkspaceFixtures.workspaceGroup("g:2", listOf(3L, 4L)),
            WorkspaceFixtures.workspaceGroup("g:3", listOf(5L, 6L))
        )

        val selection = AutoPickSelector.select(groups, emptyMap(), analyzingGroups = 0, requested = 2)

        assertEquals(listOf("g:1", "g:2"), selection.groupIds)
        assertEquals(3, selection.available)
        assertNull(selection.message)
    }

    @Test
    fun appliesAllOfKWhenRequestingMoreThanAvailable() {
        val groups = listOf(
            WorkspaceFixtures.workspaceGroup("g:1", listOf(1L, 2L)),
            WorkspaceFixtures.workspaceGroup("g:2", listOf(3L, 4L))
        )

        val selection = AutoPickSelector.select(groups, emptyMap(), analyzingGroups = 0, requested = 100)

        assertEquals(listOf("g:1", "g:2"), selection.groupIds)
        assertEquals(2, selection.available)
        assertEquals("已采用 2 组（可挑选仅 2 组）", selection.message)
    }

    @Test
    fun touchedGroupsAreNeverPickedAgainSoASecondCallContinuesAfterThem() {
        val groups = listOf(
            WorkspaceFixtures.workspaceGroup("g:1", listOf(1L, 2L)),
            WorkspaceFixtures.workspaceGroup("g:2", listOf(3L, 4L)),
            WorkspaceFixtures.workspaceGroup("g:3", listOf(5L, 6L))
        )
        val afterFirst = AutoPickSelector.select(groups, emptyMap(), 0, 2)
        val draft = afterFirst.groupIds.associateWith { setOf(groups.first { g -> g.groupId == it }.recommendedMediaId!!) }

        val second = AutoPickSelector.select(groups, draft, 0, 2)

        assertEquals(listOf("g:3"), second.groupIds)
        assertEquals(1, second.available)
        assertEquals("已采用 1 组（可挑选仅 1 组）", second.message)
    }

    @Test
    fun singleGroupsAndGroupsWithoutValidNimaAreNotPickable() {
        val groups = listOf(
            WorkspaceFixtures.workspaceGroup("g:single", listOf(1L)),
            WorkspaceFixtures.workspaceGroup("g:no-nima", listOf(2L, 3L), recommendedMediaId = null, confidence = null),
            WorkspaceFixtures.workspaceGroup("g:saved", listOf(4L, 5L), state = WorkspaceGroupState.SAVED),
            WorkspaceFixtures.workspaceGroup("g:ok", listOf(6L, 7L))
        )

        val selection = AutoPickSelector.select(groups, emptyMap(), analyzingGroups = 0, requested = 10)

        assertEquals(listOf("g:ok"), selection.groupIds)
        assertEquals(1, selection.available)
    }

    @Test
    fun explainsZeroAvailableAndRemainingAnalysis() {
        val noPickable = AutoPickSelector.select(emptyList(), emptyMap(), analyzingGroups = 3, requested = 10)
        assertTrue(noPickable.groupIds.isEmpty())
        assertTrue(noPickable.message!!.contains("剩余 3 组分析中"))

        val partial = AutoPickSelector.select(
            listOf(WorkspaceFixtures.workspaceGroup("g:1", listOf(1L, 2L))),
            emptyMap(),
            analyzingGroups = 4,
            requested = 10
        )
        assertEquals(listOf("g:1"), partial.groupIds)
        assertTrue(partial.message!!.contains("可挑选仅 1 组"))
        assertTrue(partial.message!!.contains("剩余 4 组分析中"))
    }

    @Test
    fun selectingOneHundredGroupsStaysWithinTheD5Budget() {
        // HANDOFF §7.4: 100 groups auto-pick < 300ms from cached data. This pure step is only the
        // in-memory part; the controller logs the real measured value for QA on device.
        val groups = (1..100).map { index ->
            WorkspaceFixtures.workspaceGroup("g:$index", listOf(index * 10L, index * 10L + 1))
        }

        val startedAtNanos = System.nanoTime()
        val selection = AutoPickSelector.select(groups, emptyMap(), analyzingGroups = 0, requested = 100)
        val elapsedMs = (System.nanoTime() - startedAtNanos) / 1_000_000

        assertEquals(100, selection.groupIds.size)
        assertTrue("100-group auto-pick selection took ${elapsedMs}ms", elapsedMs < 300)
    }

    @Test
    fun requestsNothingForNonPositiveCount() {
        val selection = AutoPickSelector.select(
            listOf(WorkspaceFixtures.workspaceGroup("g:1", listOf(1L, 2L))),
            emptyMap(),
            analyzingGroups = 0,
            requested = 0
        )

        assertTrue(selection.groupIds.isEmpty())
        assertEquals(1, selection.available)
    }
}
