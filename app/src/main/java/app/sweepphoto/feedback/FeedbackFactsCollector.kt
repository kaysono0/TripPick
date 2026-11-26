package app.sweepphoto.feedback

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import app.sweepphoto.BuildConfig
import app.sweepphoto.analysis.AnalysisVersions
import app.sweepphoto.analysis.DefectRules
import app.sweepphoto.media.MediaPermissionState
import app.sweepphoto.media.MediaPermissions
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Collects the environment facts that make a feedback report reproducible.
 *
 * Only public build/runtime APIs are read. No device identifiers, accounts, photo paths, photo
 * filenames, photo counts or analysis results are collected, and nothing is written to disk.
 */
object FeedbackFactsCollector {

    fun collect(context: Context): FeedbackFacts {
        val app = context.applicationContext
        val metrics = app.resources.displayMetrics
        val activityManager = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val freeBytes = runCatching { StatFs(app.filesDir.absolutePath).availableBytes }.getOrDefault(0L)
        val permission = when (MediaPermissions.current(app)) {
            MediaPermissionState.FULL -> "完全访问"
            MediaPermissionState.PARTIAL -> "部分访问"
            MediaPermissionState.NONE -> "未授权"
        }
        val memory = activityManager?.let {
            buildString {
                append(" · 堆上限 ").append(it.memoryClass).append(" MB")
                if (it.isLowRamDevice) append(" · 低内存设备")
            }
        }.orEmpty()
        val now = OffsetDateTime.now()
        val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm XXX", Locale.US).format(now)

        return FeedbackFacts(
            appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · ${BuildConfig.BUILD_TYPE}",
            algorithm = "analysis ${AnalysisVersions.ANALYSIS_VERSION} / rules ${DefectRules.RULE_VERSION}",
            device = deviceLine(),
            system = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.DISPLAY.take(80)}",
            locale = Locale.getDefault().toString(),
            display = "${metrics.widthPixels}×${metrics.heightPixels} @ ${metrics.densityDpi}dpi",
            runtime = "照片权限 $permission · 可用存储 ${formatBytes(freeBytes)}$memory",
            sentAt = "$stamp (${ZoneId.systemDefault().id})"
        )
    }

    /** Brand + market model + board name + primary ABI: enough to tell two devices apart. */
    private fun deviceLine(): String = buildString {
        append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
        if (!Build.BRAND.equals(Build.MANUFACTURER, ignoreCase = true)) {
            append(" / ").append(Build.BRAND)
        }
        append(" · ").append(Build.DEVICE)
        Build.SUPPORTED_ABIS.firstOrNull()?.let { append(" · ").append(it) }
    }

    private fun formatBytes(bytes: Long): String {
        val gb = bytes / 1024.0 / 1024.0 / 1024.0
        return if (gb >= 1.0) {
            String.format(Locale.US, "%.1f GB", gb)
        } else {
            String.format(Locale.US, "%.0f MB", bytes / 1024.0 / 1024.0)
        }
    }
}
