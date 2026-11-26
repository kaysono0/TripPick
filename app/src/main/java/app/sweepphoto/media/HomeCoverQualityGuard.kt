package app.sweepphoto.media

import android.content.ContentResolver
import android.graphics.Bitmap
import android.net.Uri
import android.util.LruCache
import android.util.Size
import app.sweepphoto.data.workspace.HomeCoverPixelStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Bounded, local pixel guard for home cover candidates (SWP-001-20261026-29): decodes only the
 * system thumbnail at [THUMB_PX] (never the original, no app disk cache) and rejects images that
 * are too monochrome to be a good cover (receipts/documents, blank walls, floors). Results are
 * memoised per process so repeated home summary loads do not decode again.
 */
class HomeCoverQualityGuard(private val contentResolver: ContentResolver) {

    private val cache = LruCache<String, Boolean>(256)

    suspend fun isCoverPhoto(uri: String): Boolean {
        cache.get(uri)?.let { return it }
        val suitable = withContext(Dispatchers.IO) { measure(uri) }
        cache.put(uri, suitable)
        return suitable
    }

    private fun measure(uri: String): Boolean = try {
        val bitmap = contentResolver.loadThumbnail(
            Uri.parse(uri),
            Size(THUMB_PX, THUMB_PX),
            null
        )
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        bitmap.recycle()
        HomeCoverPixelStats.isCoverPhoto(HomeCoverPixelStats.of(pixels))
    } catch (_: Exception) {
        // Unreadable/vanished photo: don't feature it on the cover.
        false
    }

    private companion object {
        const val THUMB_PX = 96
    }
}
