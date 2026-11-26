package app.sweepphoto.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert

/**
 * Cache DAO for `similar_groups` / `similar_group_members` (D5_HANDOFF §4). The grouping cache for
 * one scope is replaced atomically on every successful grouping run; other scopes stay intact so
 * switching ranges does not destroy cached groups.
 */
@Dao
abstract class SimilarGroupDao {

    @Upsert
    abstract suspend fun upsertGroups(groups: List<SimilarGroupEntity>)

    @Upsert
    abstract suspend fun upsertMembers(members: List<SimilarGroupMemberEntity>)

    @Query("DELETE FROM similar_group_members WHERE groupId IN (SELECT groupId FROM similar_groups WHERE scopeKey = :scopeKey)")
    abstract suspend fun deleteMembersForScope(scopeKey: String)

    @Query("DELETE FROM similar_groups WHERE scopeKey = :scopeKey")
    abstract suspend fun deleteGroupsForScope(scopeKey: String)

    /** Atomic cache replacement for one scope: other scopes' cached groups are left intact. */
    @Transaction
    open suspend fun replaceAll(
        scopeKey: String,
        groups: List<SimilarGroupEntity>,
        members: List<SimilarGroupMemberEntity>
    ) {
        deleteMembersForScope(scopeKey)
        deleteGroupsForScope(scopeKey)
        if (groups.isNotEmpty()) upsertGroups(groups)
        if (members.isNotEmpty()) upsertMembers(members)
    }

    @Query("SELECT * FROM similar_groups WHERE scopeKey = :scopeKey")
    abstract suspend fun groupsForScope(scopeKey: String): List<SimilarGroupEntity>

    /** At most 999 ids per call; callers chunk. */
    @Query("SELECT * FROM similar_groups WHERE groupId IN (:groupIds)")
    abstract suspend fun groupsByIds(groupIds: List<String>): List<SimilarGroupEntity>

    /** At most 999 ids per call; callers chunk. Ordered by the persisted position. */
    @Query("SELECT * FROM similar_group_members WHERE groupId IN (:groupIds) ORDER BY groupId, position")
    abstract suspend fun membersForGroupIds(groupIds: List<String>): List<SimilarGroupMemberEntity>
}
