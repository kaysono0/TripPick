package app.sweepphoto.diagnostics

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsPolicyTest {
    @Test
    fun undecidedNeverStarts() {
        assertFalse(DiagnosticsPolicy(DiagnosticsConsent.UNDECIDED, true).canStartCrashReporting)
    }

    @Test
    fun localOnlyNeverStartsEvenIfToggleWasOn() {
        assertFalse(DiagnosticsPolicy(DiagnosticsConsent.LOCAL_ONLY, true).canStartCrashReporting)
    }

    @Test
    fun uploadAllowedButToggleOffNeverStarts() {
        assertFalse(DiagnosticsPolicy(DiagnosticsConsent.UPLOAD_ALLOWED, false).canStartCrashReporting)
    }

    @Test
    fun uploadAllowedAndEnabledStarts() {
        assertTrue(DiagnosticsPolicy(DiagnosticsConsent.UPLOAD_ALLOWED, true).canStartCrashReporting)
    }
}
