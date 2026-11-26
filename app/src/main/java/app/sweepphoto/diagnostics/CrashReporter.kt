package app.sweepphoto.diagnostics

/**
 * Thin boundary around the crash SDK so consent gating can be unit-tested without touching the
 * real SDK or network. [preStart] may only configure; [startIfAllowed] is the only upload start.
 */
interface CrashReporter {
    fun preStart()

    /** Returns true when the reporter is running; a false value must never block the app. */
    fun startIfAllowed(policy: DiagnosticsPolicy): Boolean

    /** Adds one sanitized line to the crash context; never starts the SDK by itself. */
    fun breadcrumb(line: String)

    /** Reports a rate-limited non-fatal failure; no-op until [startIfAllowed] succeeded. */
    fun recordNonFatal(signature: String, error: Throwable)
}
