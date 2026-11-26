package app.sweepphoto.diagnostics

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NonFatalLimiterTest {
    @Test
    fun dedupesSameSignatureWithinWindow() {
        var now = 0L
        val limiter = NonFatalLimiter(clock = { now })
        assertTrue(limiter.allow("analysis:failed"))
        assertFalse(limiter.allow("analysis:failed"))
        now = DAY_MS
        assertTrue(limiter.allow("analysis:failed"))
    }

    @Test
    fun capsTotalPerWindow() {
        var now = 0L
        val limiter = NonFatalLimiter(clock = { now }, maxPerWindow = 2)
        assertTrue(limiter.allow("a"))
        assertTrue(limiter.allow("b"))
        assertFalse(limiter.allow("c"))
        now = DAY_MS + 1
        assertTrue(limiter.allow("c"))
    }

    private companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
