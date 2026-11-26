package app.sweepphoto.diagnostics

/** User consent for optional crash-diagnostic upload. */
enum class DiagnosticsConsent {
    UNDECIDED,
    LOCAL_ONLY,
    UPLOAD_ALLOWED
}

/**
 * Pure gate for EMAS initialization. The SDK may be pre-configured before consent, but it must
 * not be started until the user has both allowed upload and kept the setting enabled.
 */
data class DiagnosticsPolicy(
    val consent: DiagnosticsConsent,
    val uploadEnabled: Boolean
) {
    val canStartCrashReporting: Boolean
        get() = consent == DiagnosticsConsent.UPLOAD_ALLOWED && uploadEnabled
}
