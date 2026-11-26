package app.sweepphoto.media

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Permission matrix from DEVELOPMENT §3.1.
 *
 * The state is always re-read from the system (first entry, permission callback, onResume); it is
 * never cached as a permanent boolean.
 */
enum class MediaPermissionState {
    NONE,
    /** Android 14+ partial access via READ_MEDIA_VISUAL_USER_SELECTED. */
    PARTIAL,
    FULL
}

object MediaPermissions {

    fun requiredPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )
        Build.VERSION.SDK_INT >= 33 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO
        )
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    /**
     * Whether video rows are readable. Videos are only needed to recognise HarmonyOS live-photo
     * covers (cover JPEG + separate `lv_*.mp4`), never for display or upload; on Android 14+
     * partial access this is limited to the user-selected videos.
     */
    fun canReadVideos(context: Context): Boolean = when {
        Build.VERSION.SDK_INT >= 34 -> granted(context, Manifest.permission.READ_MEDIA_VIDEO) ||
            granted(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Build.VERSION.SDK_INT >= 33 -> granted(context, Manifest.permission.READ_MEDIA_VIDEO)
        else -> granted(context, Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    fun supportsPartialAccess(): Boolean = Build.VERSION.SDK_INT >= 34

    fun current(context: Context): MediaPermissionState {
        if (granted(context, Manifest.permission.READ_MEDIA_IMAGES)) {
            return if (Build.VERSION.SDK_INT >= 33) MediaPermissionState.FULL else MediaPermissionState.FULL
        }
        if (Build.VERSION.SDK_INT >= 34 && granted(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)) {
            return MediaPermissionState.PARTIAL
        }
        if (Build.VERSION.SDK_INT <= 32 && granted(context, Manifest.permission.READ_EXTERNAL_STORAGE)) {
            return MediaPermissionState.FULL
        }
        return MediaPermissionState.NONE
    }

    private fun granted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
