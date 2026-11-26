package app.sweepphoto.data.workspace

import app.sweepphoto.data.db.FormatSafety
import app.sweepphoto.data.db.PhotoDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SavePlannerTest {

    @Test
    fun writesKeepForKeptMembersAndPendingForOthers() {
        val plan = plan(
            facts(
                group(
                    "g:1",
                    kept = setOf(1L),
                    member(1L), member(2L), member(3L)
                )
            )
        )

        val ready = plan as SavePlan.Ready
        assertEquals(3, ready.writes.size)
        assertEquals(PhotoDecision.KEEP, ready.writes[0].decision)
        assertEquals(PhotoDecision.PENDING, ready.writes[1].decision)
        assertEquals(PhotoDecision.PENDING, ready.writes[2].decision)
        assertEquals(1, ready.writes[1].decisionRevision) // no prior row -> first revision
        assertEquals(1, ready.keptCount)
        assertEquals(2, ready.pendingCount)
        assertEquals("g:1", ready.writes[0].originGroupId)
    }

    @Test
    fun rejectsEmptyTouchedBatchWithoutWriting() {
        assertEquals(SaveError.EmptyKeep(emptyList()), (SavePlanner.plan(true, emptyList()) as SavePlan.Rejected).error)
    }

    @Test
    fun rejectsAnyGroupWithNoKeptPhoto() {
        val plan = plan(
            facts(
                group("g:1", kept = setOf(1L), member(1L)),
                group("g:2", kept = emptySet(), member(2L), member(3L))
            )
        )

        assertEquals(SaveError.EmptyKeep(listOf("g:2")), (plan as SavePlan.Rejected).error)
    }

    @Test
    fun rejectsSelectionWithUnknownKeptMediaId() {
        val plan = plan(facts(group("g:1", kept = setOf(99L), member(1L), member(2L))))

        assertEquals(SaveError.EmptyKeep(listOf("g:1")), (plan as SavePlan.Rejected).error)
    }

    @Test
    fun permissionChangeRejectsWholeBatchBeforeAnySourceCheck() {
        val plan = SavePlanner.plan(
            permissionUnchanged = false,
            groups = facts(
                group("g:1", kept = setOf(1L), member(1L, sourceRevision = "changed"), member(2L))
            )
        )

        assertEquals(SaveError.PermissionChanged, (plan as SavePlan.Rejected).error)
    }

    @Test
    fun changedSourceRevisionRejectsWholeBatchAndLocatesKeys() {
        val plan = plan(
            facts(
                group(
                    "g:1",
                    kept = setOf(1L),
                    member(1L),
                    member(2L, sourceRevision = "gen-new")
                )
            )
        )

        assertEquals(
            SaveError.SourceChanged(listOf("external_primary:2")),
            (plan as SavePlan.Rejected).error
        )
    }

    @Test
    fun changedDecisionRevisionRejectsWholeBatchAsConflict() {
        val plan = plan(
            facts(
                group(
                    "g:1",
                    kept = setOf(1L),
                    member(1L),
                    member(2L, decisionRevision = 5, snapshotDecisionRevision = 0)
                )
            )
        )

        assertEquals(
            SaveError.Conflict(listOf("external_primary:2")),
            (plan as SavePlan.Rejected).error
        )
    }

    @Test
    fun protectedMembersAreNeverWrittenAsPendingDeletion() {
        val ready = plan(
            facts(
                group(
                    "g:1",
                    kept = setOf(1L),
                    member(1L),
                    member(2L, formatSafety = FormatSafety.SPECIAL),
                    member(3L, formatSafety = FormatSafety.UNKNOWN)
                )
            )
        ) as SavePlan.Ready

        assertEquals(1, ready.writes.size)
        assertEquals(1L, ready.writes.single().mediaId)
        assertEquals(PhotoDecision.KEEP, ready.writes.single().decision)
        assertEquals(1, ready.keptCount)
        assertEquals(0, ready.pendingCount)
    }

    @Test
    fun explicitlyKeptProtectedMemberStillGetsKeepAndOtherProtectedMembersStayUntouched() {
        val ready = plan(
            facts(
                group(
                    "g:1",
                    kept = setOf(2L),
                    member(1L, formatSafety = FormatSafety.SPECIAL),
                    member(2L, formatSafety = FormatSafety.SPECIAL)
                )
            )
        ) as SavePlan.Ready

        assertEquals(listOf(2L), ready.writes.map { it.mediaId })
        assertEquals(PhotoDecision.KEEP, ready.writes.single().decision)
        assertEquals(0, ready.pendingCount)
    }

    @Test
    fun priorSnapshotsPreserveAbsentAndExistingRowsForUndo() {
        val ready = plan(
            facts(
                group(
                    "g:1",
                    kept = setOf(1L),
                    member(1L, decision = PhotoDecision.NONE, decisionRevision = 0),
                    member(2L, decision = PhotoDecision.KEEP, decisionRevision = 4),
                    member(3L, decision = PhotoDecision.PENDING, decisionRevision = 2)
                )
            )
        ) as SavePlan.Ready

        val priorByMediaId = ready.prior.associateBy { it.mediaId }
        assertNull(priorByMediaId.getValue(1L).decision)
        assertEquals(PhotoDecision.KEEP, priorByMediaId.getValue(2L).decision)
        assertEquals(4, priorByMediaId.getValue(2L).decisionRevision)
        assertEquals(PhotoDecision.PENDING, priorByMediaId.getValue(3L).decision)
    }

    @Test
    fun unavailableMemberRejectsSaveAsSourceChanged() {
        // D6 M2: a deleted photo (media_items availability MISSING) must never get a ghost decision.
        val plan = SavePlanner.plan(
            permissionUnchanged = true,
            groups = facts(group("g:1", kept = setOf(1L), member(1L), member(2L, available = false)))
        )

        assertEquals(
            SaveError.SourceChanged(listOf("${WorkspaceFixtures.VOLUME}:2")),
            (plan as SavePlan.Rejected).error
        )
    }

    @Test
    fun activeDeletionLockRejectsSaveForAffectedGroups() {
        val plan = SavePlanner.plan(
            permissionUnchanged = true,
            groups = facts(group("g:1", kept = setOf(1L), member(1L), member(2L))),
            lockedMediaKeys = setOf("${WorkspaceFixtures.VOLUME}:2")
        )

        assertEquals(
            SaveError.DeletionInProgress(listOf("${WorkspaceFixtures.VOLUME}:2")),
            (plan as SavePlan.Rejected).error
        )
    }

    @Test
    fun deletionLockIsCheckedBeforeSourceAndRevisionConflicts() {
        val plan = SavePlanner.plan(
            permissionUnchanged = true,
            groups = facts(
                group(
                    "g:1",
                    kept = setOf(1L),
                    member(1L, sourceRevision = "changed", decisionRevision = 9)
                )
            ),
            lockedMediaKeys = setOf("${WorkspaceFixtures.VOLUME}:1")
        )

        assertEquals(
            SaveError.DeletionInProgress(listOf("${WorkspaceFixtures.VOLUME}:1")),
            (plan as SavePlan.Rejected).error
        )
    }

    @Test
    fun unlockedGroupsSaveNormally() {
        val plan = SavePlanner.plan(
            permissionUnchanged = true,
            groups = facts(group("g:1", kept = setOf(1L), member(1L), member(2L))),
            lockedMediaKeys = setOf("${WorkspaceFixtures.VOLUME}:99")
        )

        assertTrue(plan is SavePlan.Ready)
    }

    @Test
    fun rejectionWritesNothingAndKeepsPlanSealed() {
        val plan = plan(
            facts(
                group("g:1", kept = emptySet(), member(1L)),
                group("g:2", kept = setOf(2L), member(2L, sourceRevision = "changed"))
            )
        )

        // Empty-keep is checked before source changes: the first locatable cause is reported.
        assertEquals(SaveError.EmptyKeep(listOf("g:1")), (plan as SavePlan.Rejected).error)
    }

    @Test
    fun validationOrderIsEmptyPermissionSourceConflict() {
        val sourceAndConflict = plan(
            facts(
                group(
                    "g:1",
                    kept = setOf(1L),
                    member(1L, sourceRevision = "changed", decisionRevision = 9)
                )
            )
        )
        assertEquals(
            SaveError.SourceChanged(listOf("external_primary:1")),
            (sourceAndConflict as SavePlan.Rejected).error
        )
    }

    @Test
    fun duplicateRevisionSnapshotsDoNotDuplicatePriorRows() {
        val ready = plan(
            facts(
                group("g:1", kept = setOf(1L), member(1L)),
                group("g:2", kept = setOf(1L), member(1L))
            )
        ) as SavePlan.Ready

        assertEquals(1, ready.prior.count { it.mediaId == 1L })
        assertEquals(2, ready.writes.count { it.mediaId == 1L })
        assertTrue(ready.writes.all { it.mediaId == 1L })
    }

    @Test
    fun planningOneHundredGroupsOfFourStaysWithinTheD5Budget() {
        // HANDOFF §7.4: save transaction < 300ms; planning is the pure validation part.
        val groups = (1..100).map { groupIndex ->
            group(
                "g:$groupIndex",
                kept = setOf(groupIndex * 10L),
                member(groupIndex * 10L),
                member(groupIndex * 10L + 1),
                member(groupIndex * 10L + 2),
                member(groupIndex * 10L + 3)
            )
        }

        val startedAtNanos = System.nanoTime()
        val ready = SavePlanner.plan(permissionUnchanged = true, groups = groups) as SavePlan.Ready
        val elapsedMs = (System.nanoTime() - startedAtNanos) / 1_000_000

        assertEquals(400, ready.writes.size)
        assertEquals(100, ready.keptCount)
        assertEquals(300, ready.pendingCount)
        assertTrue("100-group save planning took ${elapsedMs}ms", elapsedMs < 300)
    }

    private fun plan(groupFacts: List<SaveGroupFacts>) = SavePlanner.plan(true, groupFacts)

    private fun facts(vararg groups: SaveGroupFacts) = groups.toList()

    private fun group(groupId: String, kept: Set<Long>, vararg members: SaveMemberFacts) =
        SaveGroupFacts(groupId = groupId, members = members.toList(), keptMediaIds = kept)

    private fun member(
        mediaId: Long,
        sourceRevision: String = "gen-$mediaId",
        snapshotSourceRevision: String = "gen-$mediaId",
        available: Boolean = true,
        formatSafety: FormatSafety = FormatSafety.STATIC_VERIFIED,
        decision: PhotoDecision = PhotoDecision.NONE,
        decisionRevision: Int = 0,
        snapshotDecisionRevision: Int = decisionRevision
    ) = SaveMemberFacts(
        volumeName = WorkspaceFixtures.VOLUME,
        mediaId = mediaId,
        sourceRevision = sourceRevision,
        available = available,
        formatSafety = formatSafety,
        decision = decision,
        decisionRevision = decisionRevision,
        originGroupId = null,
        expectedSourceRevision = snapshotSourceRevision,
        expectedDecisionRevision = snapshotDecisionRevision
    )
}
