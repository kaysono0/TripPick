package app.sweepphoto.testing

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import app.sweepphoto.BuildConfig
import java.io.IOException
import kotlin.concurrent.thread

/**
 * 仅在 `-PseedTestMedia=true` 构建时生效：把 APK 内 assets/selftest 的图片写入
 * `Pictures/SweepPhotoTest/`，供云真机这类空相册环境验证主流程。
 *
 * 正式包 [BuildConfig.SEED_TEST_MEDIA] 为 false，assets 也不打包，这段代码不会执行。
 * 写入用的是 MediaStore 自己的 pending 流程，不需要存储权限；App 仍需媒体读取权限
 * 才能扫描到这些图片。
 */
object TestMediaSeeder {

    private const val TAG = "SweepPhotoSeed"
    private const val RELATIVE_DIR = "Pictures/SweepPhotoTest"
    private const val ASSET_DIR = "selftest"

    fun seedAsync(context: Context) {
        if (!BuildConfig.SEED_TEST_MEDIA) return
        val app = context.applicationContext
        thread(name = "test-media-seed") {
            val names = runCatching { app.assets.list(ASSET_DIR)?.toList().orEmpty() }
                .getOrElse { emptyList() }
            if (names.isEmpty()) {
                Log.i(TAG, "assets/$ASSET_DIR is empty")
                return@thread
            }
            val written = names.count { writeOne(app, it) }
            Log.i(TAG, "seeded $written/${names.size} into $RELATIVE_DIR")
        }
    }

    private fun writeOne(context: Context, name: String): Boolean {
        val resolver = context.contentResolver
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val already = resolver.query(
            collection,
            arrayOf(MediaStore.Images.Media._ID),
            "${MediaStore.Images.Media.DISPLAY_NAME}=?",
            arrayOf(name),
            null
        )?.use { it.count > 0 } ?: false
        if (already) return true

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mimeFor(name))
            put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_DIR)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri: Uri = resolver.insert(collection, values) ?: return false
        return try {
            context.assets.open("$ASSET_DIR/$name").use { input ->
                resolver.openOutputStream(uri)?.use(input::copyTo)
                    ?: error("openOutputStream returned null")
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } catch (e: IOException) {
            Log.w(TAG, "write failed: $name", e)
            resolver.delete(uri, null, null)
            false
        }
    }

    private fun mimeFor(name: String): String =
        when (name.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "heic", "heif" -> "image/heic"
            else -> "image/jpeg"
        }
}
