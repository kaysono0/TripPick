package app.sweepphoto.media

import android.graphics.ImageDecoder
import android.net.Uri
import android.os.CancellationSignal
import android.util.Size
import coil3.BitmapImage
import coil3.asImage
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.key.Keyer
import coil3.request.Options
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.util.concurrent.CancellationException
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * List/card thumbnail request (ADR-0003): system thumbnails at 256-512 px, never the software
 * 1536 analysis decode.
 */
data class ThumbnailRequest(
    val uri: Uri,
    /** Bounding box side in pixels; the system may return an aspect-preserving smaller bitmap. */
    val sizePx: Int
)

class ThumbnailKeyer : Keyer<ThumbnailRequest> {
    override fun key(data: ThumbnailRequest, options: Options): String =
        "thumbnail:${data.uri}:${data.sizePx}"
}

/**
 * Coil fetcher backed by [android.content.ContentResolver.loadThumbnail] (API 29+), which uses the
 * system MediaStore thumbnail cache instead of decoding the original into app disk cache.
 *
 * P60/HarmonyOS may answer a large preview request with a small cached thumbnail (e.g. request
 * 1950 px, return 305 px), which the full-screen compare page would upscale. When the system
 * result is materially smaller than the request, fall back to a bounded original decode so the
 * preview page gets real pixels; list/card thumbnails keep using the cheap system cache.
 */
class ThumbnailFetcher(
    private val data: ThumbnailRequest,
    private val options: Options
) : Fetcher {

    override suspend fun fetch(): FetchResult? {
        val resolver = options.context.contentResolver
        val signal = CancellationSignal()
        currentCoroutineContext().job.invokeOnCompletion { signal.cancel() }
        return try {
            withContext(Dispatchers.IO) {
                val thumb = resolver.loadThumbnail(
                    data.uri,
                    Size(data.sizePx, data.sizePx),
                    signal
                )
                if (isTooSmall(thumb.width, thumb.height)) {
                    val decoded = decodeBoundedOriginal(signal)
                    if (decoded != null) {
                        thumb.recycle()
                        return@withContext decoded.asImage(shareable = false)
                            .let { ImageFetchResult(it, isSampled = true, DataSource.DISK) }
                    }
                }
                ImageFetchResult(thumb.asImage(shareable = false), isSampled = true, DataSource.DISK)
            }
        } catch (e: CancellationException) {
            signal.cancel()
            throw e
        } catch (e: Exception) {
            decodeBoundedOriginal(signal)?.asImage(shareable = false)
                ?.let { ImageFetchResult(it, isSampled = true, DataSource.DISK) }
        }
    }

    /** True when the provider-backed thumbnail is too small for the requested preview size. */
    private fun isTooSmall(width: Int, height: Int): Boolean =
        maxOf(width, height) < (data.sizePx * MIN_ACCEPTABLE_RATIO).roundToInt()

    /**
     * Bounded original decode. Used when the provider has no thumbnail or returns a much smaller
     * cached thumbnail; capped to keep preview memory bounded.
     */
    private suspend fun decodeBoundedOriginal(signal: CancellationSignal): android.graphics.Bitmap? =
        withContext(Dispatchers.IO) {
            try {
                val source = ImageDecoder.createSource(options.context.contentResolver, data.uri)
                val target = data.sizePx.coerceAtMost(MAX_FALLBACK_EDGE)
                val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    val width = info.size.width
                    val height = info.size.height
                    if (width > 0 && height > 0) {
                        val scale = min(
                            target.toFloat() / width,
                            target.toFloat() / height
                        ).coerceAtMost(1f)
                        decoder.setTargetSize(
                            (width * scale).roundToInt().coerceAtLeast(1),
                            (height * scale).roundToInt().coerceAtLeast(1)
                        )
                    }
                }
                if (signal.isCanceled) {
                    bitmap.recycle()
                    null
                } else {
                    bitmap
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }

    private companion object {
        /** Request/result ratio below which the system thumbnail is considered unusable. */
        const val MIN_ACCEPTABLE_RATIO = 0.75f

        /** Upper bound for the on-demand preview decode (one/two pages at a time). */
        const val MAX_FALLBACK_EDGE = 2048
    }
}

class ThumbnailFetcherFactory : Fetcher.Factory<ThumbnailRequest> {
    override fun create(data: ThumbnailRequest, options: Options, imageLoader: ImageLoader): Fetcher =
        ThumbnailFetcher(data, options)
}
