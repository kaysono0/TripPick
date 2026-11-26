package app.sweepphoto.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import app.sweepphoto.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Local, user-initiated diagnostic export; never uploads and never includes photo content. */
class DiagnosticsExporter(
    private val context: Context,
    private val operationLog: OperationLog,
    private val clock: () -> Long = System::currentTimeMillis
) {
    data class Snapshot(
        val appVersion: String,
        val versionCode: Int,
        val apiLevel: Int,
        val device: String,
        val exitReasons: List<String>,
        val events: String
    )

    fun snapshot(): Snapshot = Snapshot(
        appVersion = BuildConfig.VERSION_NAME,
        versionCode = BuildConfig.VERSION_CODE,
        apiLevel = Build.VERSION.SDK_INT,
        device = DiagnosticsSanitizer.sanitize("${Build.MANUFACTURER} ${Build.MODEL}"),
        exitReasons = collectExitReasons(),
        events = operationLog.snapshot()
    )

    /** Writes a sanitized zip into cache/diagnostics and returns a FileProvider content URI. */
    suspend fun export(): Uri = withContext(Dispatchers.IO) {
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .format(Instant.ofEpochMilli(clock()).atOffset(ZoneOffset.UTC))
        val directory = File(context.cacheDir, "diagnostics").apply { mkdirs() }
        val cutoff = clock() - 7L * 24 * 60 * 60 * 1000
        directory.listFiles { file ->
            file.isFile && file.name.startsWith("sweepphoto-diagnostics-") &&
                file.name.endsWith(".zip") && file.lastModified() < cutoff
        }?.forEach { it.delete() }
        val zip = File.createTempFile("sweepphoto-diagnostics-$stamp-", ".zip", directory)
        val data = snapshot()
        ZipOutputStream(FileOutputStream(zip).buffered()).use { out ->
            out.putNextEntry(ZipEntry("app.txt"))
            out.write(
                """
                version=${data.appVersion} (${data.versionCode})
                api=${data.apiLevel}
                device=${data.device}
                """.trimIndent().toByteArray()
            )
            out.closeEntry()
            out.putNextEntry(ZipEntry("exit-info.txt"))
            out.write(data.exitReasons.joinToString("\n").toByteArray())
            out.closeEntry()
            out.putNextEntry(ZipEntry("events.log"))
            out.write(data.events.toByteArray())
            out.closeEntry()
        }
        FileProvider.getUriForFile(context, "${context.packageName}.diagnostics", zip)
    }

    private fun collectExitReasons(): List<String> {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return emptyList()
        return runCatching {
            manager.getHistoricalProcessExitReasons(context.packageName, 0, 10).map { info ->
                val reason = when (info.reason) {
                    ApplicationExitInfo.REASON_EXIT_SELF -> "exit-self"
                    ApplicationExitInfo.REASON_SIGNALED -> "signaled"
                    ApplicationExitInfo.REASON_LOW_MEMORY -> "low-memory"
                    ApplicationExitInfo.REASON_CRASH -> "crash"
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "native-crash"
                    ApplicationExitInfo.REASON_ANR -> "anr"
                    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "init-failure"
                    ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission-change"
                    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive-resources"
                    ApplicationExitInfo.REASON_USER_REQUESTED -> "user-requested"
                    ApplicationExitInfo.REASON_OTHER -> "other"
                    else -> "reason-${info.reason}"
                }
                buildString {
                    append("time=")
                    append(
                        DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
                            Instant.ofEpochMilli(info.timestamp).atOffset(ZoneOffset.UTC)
                        )
                    )
                    append(" reason=$reason status=${info.status}")
                    val description = info.description
                    if (!description.isNullOrBlank()) {
                        append(" description=")
                        append(DiagnosticsSanitizer.sanitize(description))
                    }
                }
            }
        }.getOrDefault(emptyList())
    }
}
