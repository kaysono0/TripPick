package app.sweepphoto.analysis

import android.content.Context
import app.sweepphoto.media.AnalysisDecoder
import app.sweepphoto.media.FullResNimaSampler
import app.sweepphoto.media.UnsupportedAnalysisFormatException
import app.sweepphoto.media.sha256Hex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory

/**
 * Bounded concurrent stage fan-out/fan-in helper used by Stage 3a full-res NIMA strip sampling.
 * Extracted as a pure coroutine helper so concurrency, per-item failure isolation, and
 * cancellation cleanup can be unit-tested on the JVM without Android/MediaStore dependencies.
 */
internal object NimaSampleStage {
    suspend fun <T, R> run(
        input: ReceiveChannel<T>,
        output: SendChannel<R>,
        workers: Int,
        dispatcher: CoroutineDispatcher,
        transform: suspend (item: T, shouldCancel: () -> Boolean) -> R,
        onFailure: suspend (item: T, error: Throwable) -> Unit
    ) {
        require(workers >= 1) { "workers must be >= 1: $workers" }
        try {
            coroutineScope {
                val jobs = (1..workers).map {
                    launch(dispatcher) {
                        val workerScope = this
                        for (item in input) {
                            currentCoroutineContext().ensureActive()
                            val mapped = try {
                                transform(item) { !workerScope.isActive }
                            } catch (cancellation: CancellationException) {
                                throw cancellation
                            } catch (error: Throwable) {
                                onFailure(item, error)
                                continue
                            }
                            output.send(mapped)
                        }
                    }
                }
                jobs.joinAll()
            }
        } finally {
            output.close()
        }
    }
}

/**
 * D4 multi-stage analysis pipeline (ADR-0002 / ADR-0026):
 *
 * decode worker (1, Dispatchers.IO)
 *   → bounded channel (depth 2, decoded 1536 software bitmap)
 * preprocess+embed worker (1; native 4 ICC workers inside)
 *   → bounded channel (depth 4, Prepared with 224×224×3 fallback bytes)
 * NIMA strip sample workers (3 concurrent FullResNimaSampler workers)
 *   → bounded channel (depth 4, Sampled 224×224×3 full-res or fallback bytes)
 * NIMA score worker (1, single TFLite interpreter)
 *   → Flow<AnalysisResult>
 *
 * Bitmaps are closed at the end of the preprocess stage; NIMA stages never hold a 1536 bitmap,
 * and each strip worker releases each <=4 MiB strip before decoding the next strip.
 */
class AnalysisPipeline(
    context: Context,
    private val decoder: AnalysisDecoder = AnalysisDecoder(context),
    private val transformer: NativeImageTransformer = NativeImageTransformer(context),
    private val embedding: EmbeddingEngine = EmbeddingEngine(context),
    private val aesthetic: AestheticEngine = AestheticEngine(context),
    private val fullResNimaSampler: FullResNimaSampler = FullResNimaSampler(context),
    private val nimaSampleWorkers: Int = DEFAULT_NIMA_SAMPLE_WORKERS
) : AutoCloseable {

    init {
        require(nimaSampleWorkers >= 1) { "nimaSampleWorkers must be >= 1: $nimaSampleWorkers" }
    }

    fun analyze(photos: Flow<PhotoRef>): Flow<AnalysisResult> = channelFlow {
        val decodeQueue = Channel<PhotoRef>(capacity = QUEUE_DEPTH)
        val pendingQueue = Channel<Pending>(capacity = QUEUE_DEPTH)
        val sampleQueue = Channel<Prepared>(capacity = SAMPLE_QUEUE_DEPTH)
        val nimaQueue = Channel<Sampled>(capacity = SAMPLE_QUEUE_DEPTH)

        launch(Dispatchers.IO) {
            try {
                photos.collect { decodeQueue.send(it) }
            } finally {
                decodeQueue.close()
            }
        }

        launch(decodeDispatcher) {
            try {
                for (photo in decodeQueue) {
                    val startedAt = System.nanoTime()
                    val decoded = try {
                        decoder.decode(photo)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (error: Throwable) {
                        send(AnalysisResult.Failure(photo, classify(error)))
                        continue
                    }
                    val decodeMs = millisSince(startedAt)
                    try {
                        pendingQueue.send(Pending(photo, decoded, decodeMs))
                    } catch (cancellation: CancellationException) {
                        decoded.close()
                        throw cancellation
                    }
                }
            } finally {
                pendingQueue.close()
            }
        }

        launch(preprocessDispatcher) {
            try {
                for (pending in pendingQueue) {
                    val decoded = pending.decoded
                    try {
                        val startedAt = System.nanoTime()
                        val size = transformer.thumbnailSize(
                            decoded.bitmap.width,
                            decoded.bitmap.height,
                            decoded.orientation
                        )
                        val rgb = transformer.transform(
                            decoded.bitmap,
                            decoded.orientation,
                            decoded.sourceIcc
                        )
                        val largeInputSha = rgb.sha256Hex()
                        val embedStartedAt = System.nanoTime()
                        val vector = embedding.embed(rgb, size[0], size[1])
                        val embedMs = millisSince(embedStartedAt)
                        val fallbackNimaBytes = NimaInput.fromBitmap(decoded.bitmap, decoded.orientation)
                        val exposure = ExposureEvaluator.fromRgb(rgb, size[0], size[1])
                        val preprocessMs = millisSince(startedAt)
                        sampleQueue.send(
                            Prepared(
                                photo = pending.photo,
                                decodedWidth = decoded.bitmap.width,
                                decodedHeight = decoded.bitmap.height,
                                sourceOrientation = decoded.sourceOrientation,
                                sourceWidth = decoded.sourceWidth,
                                sourceHeight = decoded.sourceHeight,
                                sourceColorSpace = decoded.sourceColorSpaceName,
                                sourceIccSha256 = decoded.sourceIcc?.sha256Hex(),
                                decodePath = decoded.decodePath,
                                largeWidth = size[0],
                                largeHeight = size[1],
                                largeInputSha = largeInputSha,
                                embedding = vector,
                                fallbackNimaBytes = fallbackNimaBytes,
                                decodeMs = pending.decodeMs,
                                preprocessMs = preprocessMs,
                                embedMs = embedMs,
                                exposure = exposure
                            )
                        )
                    } catch (cancellation: CancellationException) {
                        decoded.close()
                        throw cancellation
                    } catch (error: Throwable) {
                        send(AnalysisResult.Failure(pending.photo, classify(error)))
                    } finally {
                        decoded.close()
                    }
                }
            } finally {
                sampleQueue.close()
            }
        }

        launch {
            NimaSampleStage.run(
                input = sampleQueue,
                output = nimaQueue,
                workers = nimaSampleWorkers,
                dispatcher = nimaSampleDispatcher,
                transform = { prepared, shouldCancel ->
                    val startedAt = System.nanoTime()
                    val fullResBytes = fullResNimaSampler.sampleSrgbBytes(
                        photo = prepared.photo,
                        sourceOrientation = prepared.sourceOrientation,
                        shouldCancel = shouldCancel
                    )
                    Sampled(
                        prepared = prepared,
                        fullResBytes = fullResBytes,
                        sampleMs = millisSince(startedAt)
                    )
                },
                onFailure = { prepared, error ->
                    send(AnalysisResult.Failure(prepared.photo, classify(error)))
                }
            )
        }

        launch(nimaDispatcher) {
            for (sampled in nimaQueue) {
                val prepared = sampled.prepared
                try {
                    val scoreStartedAt = System.nanoTime()
                    val score = aesthetic.scoreBytes(sampled.fullResBytes ?: prepared.fallbackNimaBytes)
                    val nimaMs = sampled.sampleMs + millisSince(scoreStartedAt)
                    val nimaTag = if (sampled.fullResBytes != null) "full-strip-srgb" else "fallback-1536"
                    val feature = PhotoFeature(
                        photo = prepared.photo,
                        largeWidth = prepared.largeWidth,
                        largeHeight = prepared.largeHeight,
                        embedding = prepared.embedding,
                        nimaDistribution = score.distribution,
                        nimaMean = score.mean,
                        modelVersion = AnalysisVersions.MODEL_VERSION,
                        analysisVersion = AnalysisVersions.ANALYSIS_VERSION,
                        decodeMs = prepared.decodeMs,
                        preprocessMs = prepared.preprocessMs,
                        embedMs = prepared.embedMs,
                        nimaMs = nimaMs,
                        exposure = prepared.exposure
                    )
                    send(
                        AnalysisResult.Success(
                            feature = feature,
                            diagnostics = AnalysisDiagnostics(
                                sourceOrientation = prepared.sourceOrientation,
                                sourceWidth = prepared.sourceWidth,
                                sourceHeight = prepared.sourceHeight,
                                decodedWidth = prepared.decodedWidth,
                                decodedHeight = prepared.decodedHeight,
                                sourceColorSpace = prepared.sourceColorSpace,
                                sourceIccSha256 = prepared.sourceIccSha256,
                                decodePath = "${prepared.decodePath};nima=$nimaTag",
                                largeInputSha256 = prepared.largeInputSha,
                                nimaInputSha256 = score.inputSha256
                            )
                        )
                    )
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Throwable) {
                    send(AnalysisResult.Failure(prepared.photo, classify(error)))
                }
            }
        }
    }

    override fun close() {
        // Stop the stage threads first so no worker can touch a closed engine.
        decodeDispatcher.close()
        preprocessDispatcher.close()
        nimaSampleDispatcher.close()
        nimaDispatcher.close()
        embedding.close()
        aesthetic.close()
    }

    private class Pending(
        val photo: PhotoRef,
        val decoded: AnalysisDecoder.DecodedPhoto,
        val decodeMs: Double
    )

    private class Prepared(
        val photo: PhotoRef,
        val decodedWidth: Int,
        val decodedHeight: Int,
        val sourceOrientation: Int,
        val sourceWidth: Int,
        val sourceHeight: Int,
        val sourceColorSpace: String,
        val sourceIccSha256: String?,
        val decodePath: String,
        val largeWidth: Int,
        val largeHeight: Int,
        val largeInputSha: String,
        val embedding: FloatArray,
        val fallbackNimaBytes: ByteArray,
        val decodeMs: Double,
        val preprocessMs: Double,
        val embedMs: Double,
        val exposure: ExposureEvidence?
    )

    private class Sampled(
        val prepared: Prepared,
        val fullResBytes: ByteArray?,
        val sampleMs: Double
    )

    private fun classify(error: Throwable): AnalysisFailure = when (error) {
        is UnsupportedAnalysisFormatException -> AnalysisFailure.UnsupportedFormat
        is SecurityException -> AnalysisFailure.PermissionLost
        is java.io.FileNotFoundException -> AnalysisFailure.SourceMissing
        is OutOfMemoryError -> AnalysisFailure.Unexpected("OutOfMemoryError")
        is IOException -> AnalysisFailure.DecodeFailed(error.message ?: "IOException")
        else -> AnalysisFailure.Unexpected(error.message ?: error::class.java.simpleName)
    }

    private fun millisSince(startedAtNanos: Long): Double =
        (System.nanoTime() - startedAtNanos) / 1_000_000.0

    /** Dedicated stage executors keep Stage 1/2/3b single-threaded and Stage 3a bounded (ADR-0002/0026). */
    private val decodeDispatcher: ExecutorCoroutineDispatcher =
        Executors.newSingleThreadExecutor(threadFactory("analysis-decode")).asCoroutineDispatcher()
    private val preprocessDispatcher: ExecutorCoroutineDispatcher =
        Executors.newSingleThreadExecutor(threadFactory("analysis-preprocess")).asCoroutineDispatcher()
    private val nimaSampleDispatcher: ExecutorCoroutineDispatcher =
        Executors.newFixedThreadPool(nimaSampleWorkers, threadFactory("analysis-nima-sample"))
            .asCoroutineDispatcher()
    private val nimaDispatcher: ExecutorCoroutineDispatcher =
        Executors.newSingleThreadExecutor(threadFactory("analysis-nima")).asCoroutineDispatcher()

    private companion object {
        const val QUEUE_DEPTH = 2
        const val SAMPLE_QUEUE_DEPTH = 4
        const val DEFAULT_NIMA_SAMPLE_WORKERS = 3

        fun threadFactory(name: String) = ThreadFactory { runnable ->
            Thread(runnable, name).apply { isDaemon = true }
        }
    }
}
