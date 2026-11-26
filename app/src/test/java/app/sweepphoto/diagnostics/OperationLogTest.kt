package app.sweepphoto.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OperationLogTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun writesAndReadsSanitizedEvents() {
        var now = 0L
        val log = OperationLog(temp.root) { now }
        log.record("analysis:pause path=/storage/emulated/0/DCIM/IMG_1.jpg")
        now = 1_000L
        val snapshot = log.snapshot()
        assertTrue(snapshot.contains("analysis:pause"))
        assertFalse(snapshot.contains("/storage/"))
        assertFalse(snapshot.contains("IMG_1"))
    }

    @Test
    fun prunesFilesOlderThanRetention() {
        var now = 0L
        val log = OperationLog(temp.root) { now }
        repeat(10) {
            log.record("event:$it")
            now += 24L * 60 * 60 * 1000
        }
        val names = temp.root.listFiles()!!.map { it.name }.sorted()
        assertTrue(names.size <= 10)
        assertFalse(names.first().endsWith("1970-01-01.log"))
    }

    @Test
    fun keepsLatestEventsForCrashBreadcrumbs() {
        val log = OperationLog(temp.root)
        repeat(60) { log.record("event:$it") }
        assertEquals(
            (55 until 60).map { "event:$it" },
            log.recent(5)
        )
    }

    @Test
    fun mirrorsOnlySanitizedLinesAndForwardsFailures() {
        val mirrored = mutableListOf<String>()
        var failed: Pair<String, Throwable>? = null
        val log = OperationLog(
            directory = temp.root,
            mirror = { mirrored += it },
            failureMirror = { signature, error -> failed = signature to error }
        )

        log.event("analysis:done path=/storage/emulated/0/DCIM/IMG_1.jpg")
        assertTrue(mirrored.single().startsWith("analysis:done"))
        assertFalse(mirrored.single().contains("/storage/"))
        assertFalse(mirrored.single().contains("IMG_1"))

        val error = IllegalStateException("boom /storage/emulated/0/DCIM/IMG_1.jpg")
        log.failure("analysis:failed", error)
        assertEquals("analysis:failed", failed!!.first)
        assertTrue(failed!!.second === error)
        assertTrue(log.snapshot().contains("analysis:failed error=IllegalStateException"))
        assertFalse(log.snapshot().contains("/storage/"))
    }
}
