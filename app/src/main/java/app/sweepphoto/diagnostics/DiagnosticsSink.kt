package app.sweepphoto.diagnostics

/**
 * Minimal sink for key-flow events. Implementations must keep events free of photo content,
 * filenames, paths and locations; [OperationLog] sanitizes again before persisting.
 */
interface DiagnosticsSink {
    fun event(line: String)

    /**
     * Records a failure. The default only keeps the event line; [OperationLog] also forwards the
     * throwable to the crash reporter. Messages are never logged because they can contain paths.
     */
    fun failure(signature: String, error: Throwable) {
        event("$signature error=${error.javaClass.simpleName}")
    }

    object None : DiagnosticsSink {
        override fun event(line: String) = Unit
    }
}
