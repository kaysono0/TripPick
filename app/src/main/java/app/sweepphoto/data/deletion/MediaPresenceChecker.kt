package app.sweepphoto.data.deletion

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import app.sweepphoto.data.workspace.PermissionStateProvider
import app.sweepphoto.media.MediaPermissionState
import app.sweepphoto.media.MediaPermissions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What the system MediaStore says about a prepared deletion target right now. */
enum class MediaPresence {
    PRESENT,
    MISSING,
    /** Query failed, permission is not FULL, volume unknown: never treated as deleted (§7.1 B2). */
    UNVERIFIABLE
}

fun interface MediaPresenceChecker {
    suspend fun check(uri: String): MediaPresence

    /**
     * Batch variant used by reconcile: the Android implementation resolves the permission state and
     * known external volumes once for the whole batch (Fix 3, review residual). SAM fakes inherit
     * this per-item default.
     */
    suspend fun checkAll(uris: List<String>): List<MediaPresence> = uris.map { check(it) }
}

/**
 * Pure presence rule (D6_HANDOFF §7.1 B2): only FULL permission + a known/normal volume + a
 * successful query returning no row may be reported as MISSING (eligible for DELETED).
 */
internal object PresenceEvaluator {
    fun evaluate(
        hasRow: Boolean?,
        permission: MediaPermissionState,
        volumeKnown: Boolean
    ): MediaPresence = when {
        hasRow == null -> MediaPresence.UNVERIFIABLE // query failed / null cursor
        hasRow -> MediaPresence.PRESENT
        permission != MediaPermissionState.FULL -> MediaPresence.UNVERIFIABLE
        !volumeKnown -> MediaPresence.UNVERIFIABLE
        else -> MediaPresence.MISSING
    }
}

/**
 * Re-verifies a prepared URI against the system MediaStore (D6_HANDOFF §7.1 B2). A missing row only
 * counts as deleted when the full permission is granted, the volume is among the known mounted
 * volumes and the query itself succeeded; anything else is UNVERIFIABLE.
 */
class AndroidMediaPresenceChecker(
    context: Context,
    private val permissionState: PermissionStateProvider = PermissionStateProvider {
        MediaPermissions.current(context)
    },
    private val knownVolumes: () -> Set<String>? = {
        runCatching { MediaStore.getExternalVolumeNames(context) }.getOrNull()
    }
) : MediaPresenceChecker {

    private val contentResolver = context.applicationContext.contentResolver

    override suspend fun check(uri: String): MediaPresence = checkAll(listOf(uri)).single()

    override suspend fun checkAll(uris: List<String>): List<MediaPresence> =
        withContext(Dispatchers.IO) {
            if (uris.isEmpty()) return@withContext emptyList()
            // Resolve permission + mount state once per reconcile/load batch, not once per item.
            val permission = permissionState.current()
            val volumes = knownVolumes()
            uris.map { uri -> evaluate(uri, permission, volumes) }
        }

    private fun evaluate(
        uri: String,
        permission: MediaPermissionState,
        volumes: Set<String>?
    ): MediaPresence {
        val parsed = runCatching { Uri.parse(uri) }.getOrNull()
            ?: return MediaPresence.UNVERIFIABLE
        val hasRow: Boolean? = try {
            contentResolver.query(
                parsed,
                arrayOf(MediaStore.MediaColumns._ID),
                null,
                null,
                null
            )?.use { cursor -> cursor.moveToFirst() }
        } catch (error: SecurityException) {
            null
        } catch (error: Throwable) {
            null
        }
        val volume = parsed.pathSegments.firstOrNull().orEmpty()
        val volumeKnown = volume.isNotEmpty() && volumes?.contains(volume) == true
        return PresenceEvaluator.evaluate(hasRow, permission, volumeKnown)
    }
}
