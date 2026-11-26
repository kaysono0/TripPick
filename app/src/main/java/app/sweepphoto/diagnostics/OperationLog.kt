package app.sweepphoto.diagnostics

import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Tiny local operation log for crash context and manual export. It stores only sanitized event
 * lines, rotates daily, keeps at most [MAX_FILES] files / [RETENTION_DAYS] days, and keeps the
 * latest [MAX_RECENT] lines in memory for crash breadcrumbs.
 */
class OperationLog(
    private val directory: File,
    private val mirror: ((String) -> Unit)? = null,
    private val failureMirror: ((String, Throwable) -> Unit)? = null,
    private val clock: () -> Long = System::currentTimeMillis
) : DiagnosticsSink {

    private val lock = Any()
    private val recentLines = ArrayDeque<String>()

    override fun event(line: String) = record(line)

    override fun failure(signature: String, error: Throwable) {
        record("$signature error=${error.javaClass.simpleName}")
        failureMirror?.let { runCatching { it(signature, error) } }
    }

    fun record(event: String) {
        val safe = DiagnosticsSanitizer.sanitize(event).replace('\n', ' ')
        if (safe.isBlank()) return
        val now = clock()
        synchronized(lock) {
            runCatching {
                directory.mkdirs()
                pruneLocked(now)
                dayFile(now).appendText(
                    "${TIMESTAMP_FORMAT.format(Instant.ofEpochMilli(now).atOffset(ZoneOffset.UTC))} | $safe\n"
                )
            }
            recentLines.addLast(safe)
            while (recentLines.size > MAX_RECENT) recentLines.removeFirst()
        }
        mirror?.let { runCatching { it(safe) } }
    }

    /** Latest sanitized lines, oldest first, for crash breadcrumbs. */
    fun recent(maxLines: Int = MAX_RECENT): List<String> = synchronized(lock) {
        if (maxLines <= 0) emptyList() else recentLines.takeLast(maxLines)
    }

    fun snapshot(maxLines: Int = MAX_SNAPSHOT_LINES): String = synchronized(lock) {
        runCatching {
            directory.listFiles { file -> file.name.startsWith(FILE_PREFIX) }
                ?.sortedBy { it.name }
                ?.flatMap { it.readLines() }
                ?.takeLast(maxLines)
                ?.joinToString("\n")
                .orEmpty()
        }.getOrDefault("")
    }

    private fun pruneLocked(now: Long) {
        val files = directory.listFiles { file -> file.name.startsWith(FILE_PREFIX) }
            ?.sortedBy { it.name }
            .orEmpty()
        val cutoff = Instant.ofEpochMilli(now).atOffset(ZoneOffset.UTC).toLocalDate()
            .minusDays(RETENTION_DAYS)
        files.filter { file ->
            dateOf(file)?.isBefore(cutoff) == true ||
                files.indexOf(file) < files.size - MAX_FILES
        }.forEach { it.delete() }
    }

    private fun dateOf(file: File): LocalDate? = runCatching {
        LocalDate.parse(file.name.removePrefix(FILE_PREFIX).removeSuffix(".log"))
    }.getOrNull()

    private fun dayFile(now: Long): File {
        val day = DateTimeFormatter.ISO_LOCAL_DATE.format(
            Instant.ofEpochMilli(now).atOffset(ZoneOffset.UTC).toLocalDate()
        )
        return File(directory, "$FILE_PREFIX$day.log")
    }

    private companion object {
        const val FILE_PREFIX = "events-"
        const val MAX_FILES = 10
        const val RETENTION_DAYS = 7L
        const val MAX_SNAPSHOT_LINES = 200
        const val MAX_RECENT = 50
        val TIMESTAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME
    }
}
