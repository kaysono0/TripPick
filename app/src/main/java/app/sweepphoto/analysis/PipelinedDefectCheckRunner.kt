package app.sweepphoto.analysis

import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withContext

/** Aggregate timing of one Phase B run; only used by the production perf log. */
data class DefectPipelineStats(
    val photos: Int,
    val measurements: Int,
    val decodeFailures: Int,
    val measureFailures: Int,
    val decodeMs: Long,
    val measureMs: Long,
    val wallMs: Long,
    val decodeWorkers: Int = 1
)

/**
 * Parity-preserving Phase B overlap (S4-2c-2 "D2'").
 *
 * The expensive per-photo steps are (a) decoding the frozen 1024 preview and (b) running the shared
 * Face Landmarker + eye/blur measurement. Previously both ran on one thread per photo, so the wall
 * time was their sum. This runner keeps the exact same decode → detect → evaluate sequence for every
 * photo (same pixels, same evidence) but overlaps the decode of photo N+1 with the measurement of
 * photo N through a bounded channel (depth 2), so the wall time approaches
 * `max(sum(decode), sum(measure))` instead of `sum(decode) + sum(measure)`.
 *
 * [decodeWorkers] adds parallel decode workers (S4-2c-4): with one worker the decode is the
 * bottleneck and the single measurer idles between previews, so two workers each decode a different
 * photo while the measurer keeps consuming. Measurement stays single-threaded because the shared
 * FaceLandmarkerSession is not thread-safe and measure is not the bottleneck. The per-photo evidence
 * is unchanged: same decode, same shared detection, same rules; only the scheduling changes.
 *
 * Generic over the preview type and injectable dispatcher so the pipeline is JVM-testable with fake
 * seams. Per-photo failures become UNKNOWN and never abort the batch; cancellation propagates.
 */
class PipelinedDefectCheckRunner<Preview : AutoCloseable>(
    private val decodePreview: suspend (PhotoRef) -> Preview,
    private val measurePreview: suspend (PhotoRef, Preview, Boolean) -> PhotoDefectMeasurement,
    private val blurGroupEvaluator: BlurGroupEvaluator = BlurGroupEvaluator(),
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val decodeWorkers: Int = 1,
    private val onStats: ((DefectPipelineStats) -> Unit)? = null,
    private val onClose: (() -> Unit)? = null
) : DefectCheckRunner, AutoCloseable {

    init {
        require(decodeWorkers >= 1) { "decodeWorkers must be >= 1: $decodeWorkers" }
    }

    override suspend fun check(groups: List<DefectCheckGroup>): DefectCheckResult =
        withContext(dispatcher) {
            val startedAtNanos = System.nanoTime()
            val blurScopeMediaKeys = defectBlurScopeMediaKeys(groups)
            // One ordered, de-duplicated list of photos to measure; each photo is decoded once.
            val ordered = LinkedHashMap<String, Pair<PhotoRef, Boolean>>()
            for (group in groups) {
                for (photo in group.photos) {
                    currentCoroutineContext().ensureActive()
                    ordered.putIfAbsent(photo.mediaKey, photo to (photo.mediaKey in blurScopeMediaKeys))
                }
            }

            val measuredByMediaKey = LinkedHashMap<String, PhotoDefectMeasurement?>()
            val decodeFailures = AtomicInteger()
            val decodeMs = AtomicLong()
            val work = ordered.values.toList()
            val nextIndex = AtomicInteger()
            var measureFailures = 0
            var measureMs = 0L
            coroutineScope {
                // A decode-seam CancellationException is a batch cancellation: it must cancel the
                // consumer/scope as well, otherwise a cancelled worker would be treated as "normal"
                // child cancellation and the batch would silently lose a photo.
                val batchJob = currentCoroutineContext()[Job]!!
                val queue = Channel<DecodedPreview<Preview>>(capacity = PREVIEW_DEPTH)
                // Every decoded preview is registered here until its consumer closes it. A consumer
                // cancelled exactly while a channel element is being handed over may never run its
                // close, so the final cleanup closes whatever is still registered (no preview leak).
                val openPreviews = Collections.synchronizedSet(
                    Collections.newSetFromMap(ConcurrentHashMap<Preview, Boolean>())
                )
                fun closePreview(preview: Preview?) {
                    if (preview != null && openPreviews.remove(preview)) preview.close()
                }
                // Each decoder takes the next unclaimed photo and sends the preview; the single
                // consumer below owns every preview it receives and closes it after measuring.
                val decoders = (1..decodeWorkers).map {
                    async {
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val index = nextIndex.getAndIncrement()
                            if (index >= work.size) break
                            val (photo, measureBlur) = work[index]
                            val decodeStartedAt = System.nanoTime()
                            val preview = try {
                                decodePreview(photo)
                            } catch (cancellation: CancellationException) {
                                batchJob.cancel(cancellation)
                                throw cancellation
                            } catch (_: Throwable) {
                                null
                            }
                            decodeMs.addAndGet((System.nanoTime() - decodeStartedAt) / 1_000_000)
                            if (preview == null) {
                                decodeFailures.incrementAndGet()
                            } else {
                                openPreviews.add(preview)
                            }
                            try {
                                queue.send(
                                    DecodedPreview(photo = photo, measureBlur = measureBlur, preview = preview)
                                )
                            } catch (failed: Throwable) {
                                // Channel closed/cancelled before the consumer took it: never leak
                                // the decoded preview.
                                closePreview(preview)
                                throw failed
                            }
                        }
                    }
                }
                // Closes the queue only after every decoder has finished (or failed), so the
                // consumer loop below terminates even when a decoder throws.
                val closer = async {
                    try {
                        decoders.joinAll()
                    } finally {
                        queue.close()
                    }
                }
                var completedNormally = false
                try {
                    for (item in queue) {
                        val preview = item.preview
                        // The item was already taken from the channel, so it must be closed even if
                        // the cancellation check below throws before measuring it.
                        try {
                            currentCoroutineContext().ensureActive()
                            if (preview == null) {
                                measuredByMediaKey[item.photo.mediaKey] = null
                                continue
                            }
                            val measureStartedAt = System.nanoTime()
                            val measurement = try {
                                measurePreview(item.photo, preview, item.measureBlur)
                            } catch (cancellation: CancellationException) {
                                throw cancellation
                            } catch (_: Throwable) {
                                null
                            }
                            measureMs += (System.nanoTime() - measureStartedAt) / 1_000_000
                            if (measurement == null) measureFailures++
                            measuredByMediaKey[item.photo.mediaKey] = measurement
                        } finally {
                            closePreview(preview)
                        }
                    }
                    completedNormally = true
                    // Rethrows a decoder failure (including a CancellationException raised by the
                    // decode seam) so the batch never silently continues after cancellation.
                    closer.await()
                } finally {
                    if (!completedNormally) {
                        decoders.forEach { it.cancel() }
                        closer.cancel()
                        // Drain before cancelling: Channel.cancel() discards buffered elements, which
                        // would leak previews the decoders already produced.
                        queue.close()
                        while (true) {
                            val item = queue.tryReceive().getOrNull() ?: break
                            closePreview(item.preview)
                        }
                        // A consumer cancelled exactly while an element is handed over may never
                        // run its per-item close; close whatever is still registered.
                        openPreviews.toList().forEach(::closePreview)
                        queue.cancel(CancellationException("defect pipeline cancelled"))
                    }
                }
            }

            val result = DefectEvidenceAssembler.assemble(
                groups = groups,
                measuredByMediaKey = measuredByMediaKey,
                blurGroupEvaluator = blurGroupEvaluator
            )
            onStats?.invoke(
                DefectPipelineStats(
                    photos = ordered.size,
                    measurements = measuredByMediaKey.values.count { it != null },
                    decodeFailures = decodeFailures.get(),
                    measureFailures = measureFailures,
                    decodeMs = decodeMs.get(),
                    measureMs = measureMs,
                    wallMs = (System.nanoTime() - startedAtNanos) / 1_000_000,
                    decodeWorkers = decodeWorkers
                )
            )
            result
        }

    override fun close() {
        onClose?.invoke()
    }

    private data class DecodedPreview<Preview : AutoCloseable>(
        val photo: PhotoRef,
        val measureBlur: Boolean,
        val preview: Preview?
    )

    private companion object {
        /** One decoded preview in flight besides the one being measured. */
        const val PREVIEW_DEPTH = 2
    }
}
