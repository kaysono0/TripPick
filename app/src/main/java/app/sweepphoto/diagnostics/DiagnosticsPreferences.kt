package app.sweepphoto.diagnostics

import android.content.Context

/**
 * Persisted, non-secret diagnostics preferences. Consent defaults to undecided so a fresh install
 * can never start crash upload; the UI layer is responsible for asking the user.
 */
class DiagnosticsPreferences(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun policy(): DiagnosticsPolicy = DiagnosticsPolicy(
        consent = readConsent(),
        uploadEnabled = prefs.getBoolean(KEY_UPLOAD_ENABLED, true)
    )

    fun setConsent(consent: DiagnosticsConsent) {
        prefs.edit().putString(KEY_CONSENT, consent.name).apply()
    }

    fun setUploadEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_UPLOAD_ENABLED, enabled).apply()
    }

    private fun readConsent(): DiagnosticsConsent =
        runCatching { DiagnosticsConsent.valueOf(prefs.getString(KEY_CONSENT, null).orEmpty()) }
            .getOrDefault(DiagnosticsConsent.UNDECIDED)

    private companion object {
        const val PREFS_NAME = "diagnostics"
        const val KEY_CONSENT = "consent"
        const val KEY_UPLOAD_ENABLED = "crash_upload_enabled"
    }
}
