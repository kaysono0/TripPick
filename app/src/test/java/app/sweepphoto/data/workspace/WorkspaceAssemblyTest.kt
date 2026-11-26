package app.sweepphoto.data.workspace

import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.PhotoDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceAssemblyTest {

    @Test
    fun singlePhotoGroupIsSingleKeepAndNeverRecommended() {
        val groups = WorkspaceAssembly.buildGroups(
            groups = listOf(WorkspaceFixtures.groupEntity("g:1", recommendedMediaId = 1L, confidence = 7f)),
            members = WorkspaceFixtures.members("g:1", listOf(1L)),
            itemsByMediaKey = mapOf(WorkspaceFixtures.VOLUME + ":1" to WorkspaceFixtures.item(1L)),
            decisionsByMediaKey = emptyMap()
        )

        assertEquals(1, groups.size)
        assertEquals(WorkspaceGroupState.SINGLE_KEEP, groups.single().state)
        assertEquals(null, groups.single().recommendedMediaId)
        assertEquals(emptySet<Long>(), groups.single().keptMediaIds)
    }

    @Test
    fun multiGroupWithoutDecisionsIsPending() {
        val groups = WorkspaceAssembly.buildGroups(
            groups = listOf(WorkspaceFixtures.groupEntity("g:2", recommendedMediaId = 2L, confidence = 6.2f)),
            members = WorkspaceFixtures.members("g:2", listOf(1L, 2L, 3L)),
            itemsByMediaKey = items(1L, 2L, 3L),
            decisionsByMediaKey = emptyMap()
        )

        val group = groups.single()
        assertEquals(WorkspaceGroupState.PENDING, group.state)
        assertEquals(2L, group.recommendedMediaId)
        assertEquals(6.2f, group.confidence)
        assertEquals(listOf(1L, 2L, 3L), group.photos.map { it.mediaId })
        assertEquals(emptySet<Long>(), group.keptMediaIds)
    }

    @Test
    fun keepRowsWrittenByThisGroupDeriveSavedStateAfterRestart() {
        val groups = WorkspaceAssembly.buildGroups(
            groups = listOf(WorkspaceFixtures.groupEntity("g:2", recommendedMediaId = 2L)),
            members = WorkspaceFixtures.members("g:2", listOf(1L, 2L)),
            itemsByMediaKey = items(1L, 2L),
            decisionsByMediaKey = mapOf(
                "${WorkspaceFixtures.VOLUME}:1" to
                    WorkspaceFixtures.decision(1L, PhotoDecision.KEEP, originGroupId = "g:2")
            )
        )

        val group = groups.single()
        assertEquals(WorkspaceGroupState.SAVED, group.state)
        assertEquals(setOf(1L), group.keptMediaIds)
        assertEquals(listOf(1L, 2L), group.photos.map { it.mediaId })
    }

    @Test
    fun stagedPendingMemberIsHiddenFromTheGroup() {
        val groups = WorkspaceAssembly.buildGroups(
            groups = listOf(WorkspaceFixtures.groupEntity("g:2", recommendedMediaId = 1L)),
            members = WorkspaceFixtures.members("g:2", listOf(1L, 2L, 3L)),
            itemsByMediaKey = items(1L, 2L, 3L),
            decisionsByMediaKey = mapOf(
                "${WorkspaceFixtures.VOLUME}:1" to
                    WorkspaceFixtures.decision(1L, PhotoDecision.KEEP, originGroupId = "g:2"),
                // ADR-0010: staged-for-deletion members disappear from the similar preview.
                "${WorkspaceFixtures.VOLUME}:2" to
                    WorkspaceFixtures.decision(2L, PhotoDecision.PENDING, revision = 2)
            )
        )

        val group = groups.single()
        assertEquals(listOf(1L, 3L), group.photos.map { it.mediaId })
        assertEquals(WorkspaceGroupState.SAVED, group.state)
        assertEquals(setOf(1L), group.keptMediaIds)
    }

    @Test
    fun groupWhoseMembersAreAllStagedIsHiddenInsteadOfBecomingAGhostGroup() {
        val groups = WorkspaceAssembly.buildGroups(
            groups = listOf(WorkspaceFixtures.groupEntity("g:staged", recommendedMediaId = 1L)),
            members = WorkspaceFixtures.members("g:staged", listOf(1L, 2L)),
            itemsByMediaKey = items(1L, 2L),
            decisionsByMediaKey = mapOf(
                "${WorkspaceFixtures.VOLUME}:1" to
                    WorkspaceFixtures.decision(1L, PhotoDecision.PENDING),
                "${WorkspaceFixtures.VOLUME}:2" to
                    WorkspaceFixtures.decision(2L, PhotoDecision.PENDING)
            )
        )

        assertTrue(groups.isEmpty())
    }

    @Test
    fun keepFromAnotherGroupDoesNotMarkThisGroupSaved() {
        val groups = WorkspaceAssembly.buildGroups(
            groups = listOf(WorkspaceFixtures.groupEntity("g:2", recommendedMediaId = 2L)),
            members = WorkspaceFixtures.members("g:2", listOf(1L, 2L)),
            itemsByMediaKey = items(1L, 2L),
            decisionsByMediaKey = mapOf(
                "${WorkspaceFixtures.VOLUME}:1" to
                    WorkspaceFixtures.decision(1L, PhotoDecision.KEEP, originGroupId = "g:other")
            )
        )

        assertEquals(WorkspaceGroupState.PENDING, groups.single().state)
        assertEquals(emptySet<Long>(), groups.single().keptMediaIds)
    }

    @Test
    fun groupsAreOrderedByNewestDayThenStableGroupId() {
        val groups = WorkspaceAssembly.buildGroups(
            groups = listOf(
                WorkspaceFixtures.groupEntity("g:b", day = "2026-10-20"),
                WorkspaceFixtures.groupEntity("g:c", day = "2026-10-22"),
                WorkspaceFixtures.groupEntity("g:a", day = "2026-10-20"),
                WorkspaceFixtures.groupEntity("g:d", day = "2026-10-22")
            ),
            members = listOf(
                WorkspaceFixtures.members("g:a", listOf(11L, 12L)),
                WorkspaceFixtures.members("g:b", listOf(21L, 22L)),
                WorkspaceFixtures.members("g:c", listOf(31L, 32L)),
                WorkspaceFixtures.members("g:d", listOf(41L, 42L))
            ).flatten(),
            itemsByMediaKey = mapOf(
                "${WorkspaceFixtures.VOLUME}:11" to WorkspaceFixtures.item(11L, dateKey = "2026-10-20"),
                "${WorkspaceFixtures.VOLUME}:12" to WorkspaceFixtures.item(12L, dateKey = "2026-10-20"),
                "${WorkspaceFixtures.VOLUME}:21" to WorkspaceFixtures.item(21L, dateKey = "2026-10-20"),
                "${WorkspaceFixtures.VOLUME}:22" to WorkspaceFixtures.item(22L, dateKey = "2026-10-20"),
                "${WorkspaceFixtures.VOLUME}:31" to WorkspaceFixtures.item(31L, dateKey = "2026-10-22"),
                "${WorkspaceFixtures.VOLUME}:32" to WorkspaceFixtures.item(32L, dateKey = "2026-10-22"),
                "${WorkspaceFixtures.VOLUME}:41" to WorkspaceFixtures.item(41L, dateKey = "2026-10-22"),
                "${WorkspaceFixtures.VOLUME}:42" to WorkspaceFixtures.item(42L, dateKey = "2026-10-22")
            ),
            decisionsByMediaKey = emptyMap()
        )

        assertEquals(listOf("g:c", "g:d", "g:a", "g:b"), groups.map { it.groupId })
    }

    @Test
    fun crossDayGroupAppearsOnceUnderNewestCaptureDay() {
        val groups = WorkspaceAssembly.buildGroups(
            groups = listOf(WorkspaceFixtures.groupEntity("g:cross", day = "2026-10-20")),
            members = WorkspaceFixtures.members("g:cross", listOf(1L, 2L)),
            itemsByMediaKey = mapOf(
                "${WorkspaceFixtures.VOLUME}:1" to WorkspaceFixtures.item(1L, dateKey = "2026-10-20"),
                "${WorkspaceFixtures.VOLUME}:2" to WorkspaceFixtures.item(2L, dateKey = "2026-10-22")
            ),
            decisionsByMediaKey = emptyMap()
        )

        assertEquals(1, groups.size)
        assertEquals("2026-10-22", groups.single().day)
    }

    @Test
    fun memberWithoutMediaItemDropsOutAndCanDegradeToSingleKeep() {
        val groups = WorkspaceAssembly.buildGroups(
            groups = listOf(WorkspaceFixtures.groupEntity("g:1", recommendedMediaId = 1L)),
            members = WorkspaceFixtures.members("g:1", listOf(1L, 99L)),
            itemsByMediaKey = mapOf("${WorkspaceFixtures.VOLUME}:1" to WorkspaceFixtures.item(1L)),
            decisionsByMediaKey = emptyMap()
        )

        assertEquals(WorkspaceGroupState.SINGLE_KEEP, groups.single().state)
        assertEquals(listOf(1L), groups.single().photos.map { it.mediaId })
    }

    @Test
    fun missingMediaItemIsExcludedFromAnOtherwiseValidGroup() {
        val groups = WorkspaceAssembly.buildGroups(
            groups = listOf(WorkspaceFixtures.groupEntity("g:2", recommendedMediaId = 1L)),
            members = WorkspaceFixtures.members("g:2", listOf(1L, 2L, 3L)),
            itemsByMediaKey = mapOf(
                "${WorkspaceFixtures.VOLUME}:1" to WorkspaceFixtures.item(1L),
                "${WorkspaceFixtures.VOLUME}:2" to WorkspaceFixtures.item(2L),
                // @7.1 M2: a verified D6 deletion is MISSING and must not resurrect a ghost member.
                "${WorkspaceFixtures.VOLUME}:3" to
                    WorkspaceFixtures.item(3L, availability = Availability.MISSING)
            ),
            decisionsByMediaKey = emptyMap()
        )

        assertEquals(listOf(1L, 2L), groups.single().photos.map { it.mediaId })
        assertEquals(2, groups.single().photos.size)
    }

    @Test
    fun groupWhoseMembersAreAllMissingIsDroppedInsteadOfBecomingAGhostGroup() {
        val groups = WorkspaceAssembly.buildGroups(
            groups = listOf(WorkspaceFixtures.groupEntity("g:ghost", recommendedMediaId = 1L)),
            members = WorkspaceFixtures.members("g:ghost", listOf(1L, 2L)),
            itemsByMediaKey = mapOf(
                "${WorkspaceFixtures.VOLUME}:1" to
                    WorkspaceFixtures.item(1L, availability = Availability.MISSING),
                "${WorkspaceFixtures.VOLUME}:2" to
                    WorkspaceFixtures.item(2L, availability = Availability.MISSING)
            ),
            decisionsByMediaKey = mapOf(
                "${WorkspaceFixtures.VOLUME}:1" to
                    WorkspaceFixtures.decision(1L, PhotoDecision.KEEP, originGroupId = "g:ghost")
            )
        )

        assertTrue(groups.isEmpty())
    }

    @Test
    fun countsKeepNEqualsKPlusRAndExcludeSavedAndSingle() {
        val groups = listOf(
            WorkspaceFixtures.workspaceGroup("g:k1", listOf(1L, 2L)),
            WorkspaceFixtures.workspaceGroup("g:k2", listOf(3L, 4L)),
            WorkspaceFixtures.workspaceGroup("g:r-touched", listOf(5L, 6L)),
            WorkspaceFixtures.workspaceGroup("g:r-no-nima", listOf(7L, 8L), recommendedMediaId = null, confidence = null),
            WorkspaceFixtures.workspaceGroup("g:saved", listOf(9L, 10L), state = WorkspaceGroupState.SAVED, keptMediaIds = setOf(9L)),
            WorkspaceFixtures.workspaceGroup("g:single", listOf(11L))
        )
        val draft = mapOf("g:r-touched" to setOf(5L))

        val counts = WorkspaceAssembly.counts(groups, draft, analyzingGroups = 2)

        assertEquals(4, counts.pendingGroups)
        assertEquals(2, counts.autoPickableGroups)
        assertEquals(2, counts.manualPendingGroups)
        assertEquals(counts.pendingGroups, counts.autoPickableGroups + counts.manualPendingGroups)
        assertEquals(1, counts.touchedGroups)
        assertEquals(2, counts.analyzingGroups)
        assertEquals(1, counts.savedGroups)
        assertEquals(1, counts.singleKeepGroups)
    }

    @Test
    fun touchedGroupLeavesKAndJoinsT() {
        val groups = listOf(WorkspaceFixtures.workspaceGroup("g:1", listOf(1L, 2L)))

        val before = WorkspaceAssembly.counts(groups, emptyMap(), analyzingGroups = 0)
        val after = WorkspaceAssembly.counts(groups, mapOf("g:1" to setOf(1L)), analyzingGroups = 0)

        assertEquals(1, before.autoPickableGroups)
        assertEquals(0, before.touchedGroups)
        assertEquals(0, after.autoPickableGroups)
        assertEquals(1, after.manualPendingGroups)
        assertEquals(1, after.touchedGroups)
        assertTrue(after.pendingGroups == after.autoPickableGroups + after.manualPendingGroups)
    }

    private fun items(vararg mediaIds: Long): Map<String, app.sweepphoto.data.db.MediaItemEntity> =
        mediaIds.associate { mediaId -> "${WorkspaceFixtures.VOLUME}:$mediaId" to WorkspaceFixtures.item(mediaId) }
}
