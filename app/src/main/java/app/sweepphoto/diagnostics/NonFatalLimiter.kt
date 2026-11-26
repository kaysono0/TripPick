package app.sweepphoto.diagnostics

/**
 * Caps non-fatal crash reports: one per signature per 24 h and at most [maxPerWindow] per window.
 * In-memory by design; the non-fatal paths here are user-triggered flows, not crash loops.
 */
class NonFatalLimiter(
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxPerWindow: Int = 10,
    private val windowMs: Long = DAY_MS
) {
    private val sentAt = ArrayDeque<Long>()
    private val lastBySignature = HashMap<String, Long>()

    @Synchronized
    fun allow(signature: String): Boolean {
        val now = clock()
        while (sentAt.isNotEmpty() && now - sentAt.first() >= windowMs) sentAt.removeFirst()
        val last = lastBySignature[signature]
        if (last != null && now - last < windowMs) return false
        if (sentAt.size >= maxPerWindow) return false
        sentAt.addLast(now)
        lastBySignature[signature] = now
        return true
    }

    private companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
