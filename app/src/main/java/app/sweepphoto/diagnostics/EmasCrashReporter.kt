package app.sweepphoto.diagnostics

import android.app.Application
import android.util.Log
import com.aliyun.emas.apm.Apm
import com.aliyun.emas.apm.ApmOptions
import com.aliyun.emas.apm.crash.ApmCrashAnalysis
import com.aliyun.emas.apm.crash.ApmCrashAnalysisComponent

/**
 * Alibaba Cloud EMAS crash-analysis adapter.
 *
 * EMAS explicitly allows [Apm.preStart] before privacy consent (configuration/lifecycle only);
 * [Apm.start] is called only when [DiagnosticsPolicy.canStartCrashReporting] is true. Empty
 * credentials keep the SDK completely uninitialized, which is the default development state.
 */
class EmasCrashReporter(
    private val application: Application,
    private val appKey: String,
    private val appSecret: String,
    private val rsaPublicKey: String,
    private val debug: Boolean
) : CrashReporter {

    private var preStarted = false

    @Volatile
    private var started = false

    private val queueLock = Any()
    private val pendingBreadcrumbs = ArrayDeque<String>()
    private val recentForReport = ArrayDeque<String>()
    private val nonFatalLimiter = NonFatalLimiter()

    override fun preStart() {
        if (preStarted || !hasCredentials()) return
        preStarted = runCatching {
            val builder = ApmOptions.Builder()
                .setApplication(application)
                .setAppKey(appKey)
                .setAppSecret(appSecret)
                .addComponent(ApmCrashAnalysisComponent::class.java)
                .openDebug(debug)
            if (rsaPublicKey.isNotBlank()) builder.setRsaPublicKey(rsaPublicKey)
            Apm.preStart(builder.build())
            true
        }.onFailure { Log.w(TAG, "EMAS preStart failed: ${it.javaClass.simpleName}") }
            .getOrDefault(false)
    }

    override fun startIfAllowed(policy: DiagnosticsPolicy): Boolean {
        if (started) return true
        if (!preStarted || !policy.canStartCrashReporting) return false
        val startedNow = runCatching { Apm.start() }
            .onFailure { Log.w(TAG, "EMAS start failed: ${it.javaClass.simpleName}") }
            .getOrDefault(false)
        started = startedNow
        if (startedNow) flushBreadcrumbs()
        return started
    }

    override fun breadcrumb(line: String) {
        if (line.isBlank()) return
        synchronized(queueLock) {
            if (!started) {
                if (pendingBreadcrumbs.size >= MAX_BREADCRUMBS) pendingBreadcrumbs.removeFirst()
                pendingBreadcrumbs.addLast(line)
                return
            }
        }
        sendBreadcrumb(line)
    }

    override fun recordNonFatal(signature: String, error: Throwable) {
        if (!started) return
        val safeSignature = signature.take(MAX_SIGNATURE_CHARS)
        if (!nonFatalLimiter.allow(safeSignature)) return
        // Keep the original stack, drop the message: messages can contain absolute paths.
        val safe = IllegalStateException("$safeSignature ${error.javaClass.simpleName}").apply {
            stackTrace = error.stackTrace
        }
        runCatching { ApmCrashAnalysis.getInstance().recordException(safe) }
            .onFailure { Log.w(TAG, "EMAS non-fatal failed: ${it.javaClass.simpleName}") }
    }

    private fun flushBreadcrumbs() {
        val lines = synchronized(queueLock) {
            val copy = pendingBreadcrumbs.toList()
            pendingBreadcrumbs.clear()
            copy
        }
        lines.forEach(::sendBreadcrumb)
    }

    private fun sendBreadcrumb(line: String) {
        val summary = synchronized(queueLock) {
            if (recentForReport.size >= MAX_RECENT_EVENTS) recentForReport.removeFirst()
            recentForReport.addLast(line)
            recentForReport.joinToString(" | ")
        }
        runCatching {
            val analysis = ApmCrashAnalysis.getInstance()
            analysis.log(line)
            analysis.setCustomKey(LAST_EVENT_KEY, line.take(MAX_CUSTOM_VALUE_CHARS))
            analysis.setCustomKey(RECENT_EVENTS_KEY, summary.take(MAX_SUMMARY_CHARS))
            if (debug) Log.d(TAG, "breadcrumb ${line.take(MAX_DEBUG_CHARS)}")
        }.onFailure { Log.w(TAG, "EMAS breadcrumb failed: ${it.javaClass.simpleName}") }
    }

    private fun hasCredentials(): Boolean = appKey.isNotBlank() && appSecret.isNotBlank()

    private companion object {
        const val TAG = "SweepPhotoDiagnostics"
        const val MAX_BREADCRUMBS = 50
        const val MAX_CUSTOM_VALUE_CHARS = 512
        const val MAX_SUMMARY_CHARS = 1000
        const val MAX_SIGNATURE_CHARS = 120
        const val MAX_RECENT_EVENTS = 8
        const val MAX_DEBUG_CHARS = 120
        const val LAST_EVENT_KEY = "last_event"
        const val RECENT_EVENTS_KEY = "recent_events"
    }
}
