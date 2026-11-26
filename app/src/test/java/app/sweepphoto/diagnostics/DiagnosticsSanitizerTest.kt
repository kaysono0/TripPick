package app.sweepphoto.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsSanitizerTest {
    @Test
    fun stripsAndroidPathsAndContentUris() {
        val input = "open /storage/emulated/0/DCIM/IMG_1234.jpg via content://media/external/images/media/42"
        val output = DiagnosticsSanitizer.sanitize(input)
        assertFalse(output.contains("/storage/"))
        assertFalse(output.contains("content://"))
        assertFalse(output.contains("IMG_1234"))
    }

    @Test
    fun stripsWindowsPathsAndPhotoFilenames() {
        val output = DiagnosticsSanitizer.sanitize("""source C:\Users\me\Pictures\IMG_0001.HEIC""")
        assertFalse(output.contains("C:"))
        assertFalse(output.contains("IMG_0001"))
    }

    @Test
    fun keepsOperationalEvent() {
        assertEquals(
            "analysis:start count=18 stage=phase-a",
            DiagnosticsSanitizer.sanitize("analysis:start count=18 stage=phase-a")
        )
    }

    @Test
    fun capsLongLines() {
        val output = DiagnosticsSanitizer.sanitize("x".repeat(5_000))
        assertTrue(output.length <= 2_000)
    }
}
