package app.sweepphoto.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ColorSpace
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import app.sweepphoto.analysis.NimaInput
import app.sweepphoto.analysis.PhotoRef
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Low-memory full-resolution sRGB NIMA sampler (ADR-0026).
 *
 * Uses [BitmapRegionDecoder] with horizontal strips capped at [NimaInput.MAX_STRIP_BYTES] (4 MiB)
 * and `inPreferredColorSpace = sRGB`, sampling the exact Pillow nearest 224×224 coordinates from
 * full-resolution sensor pixels instead of the 1536 pre-scaled bitmap.
 *
 * Prefers seekable path / [ParcelFileDescriptor] region decoding so MediaStore streams are not
 * copied into memory, falling back to [InputStream] region decoding only if fd open/decoder creation
 * fails. Returns `null` when region decoding is unsupported or fails on a container (caller falls
 * back to the 1536 bytes). [SecurityException] and [CancellationException] are never swallowed.
 */
class FullResNimaSampler(private val context: Context) {

    fun sampleSrgbBytes(
        photo: PhotoRef,
        sourceOrientation: Int,
        shouldCancel: () -> Boolean = { false }
    ): ByteArray? {
        if (shouldCancel()) throw CancellationException("FullResNimaSampler cancelled")
        val handle = openRegionDecoder(photo) ?: return null
        return try {
            handle.use {
                val decoder = it.decoder
                val rawWidth = decoder.width
                val rawHeight = decoder.height
                if (rawWidth <= 0 || rawHeight <= 0) return null

                val options = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
                }

                NimaInput.sampleStrips(rawWidth, rawHeight, sourceOrientation) { top, bottom, consume ->
                    if (shouldCancel()) {
                        throw CancellationException("FullResNimaSampler cancelled")
                    }
                    val strip = decoder.decodeRegion(Rect(0, top, rawWidth, bottom), options)
                        ?: throw IOException("decodeRegion returned null for [$top, $bottom)")
                    try {
                        val expectedHeight = bottom - top
                        if (strip.config != Bitmap.Config.ARGB_8888) {
                            throw IOException("Unsupported strip config ${strip.config}")
                        }
                        if (strip.width != rawWidth || strip.height != expectedHeight) {
                            throw IOException(
                                "Unexpected strip size ${strip.width}x${strip.height}, " +
                                    "expected ${rawWidth}x$expectedHeight"
                            )
                        }
                        consume { localRow, dstArgb ->
                            strip.getPixels(dstArgb, 0, rawWidth, 0, localRow, rawWidth, 1)
                        }
                    } finally {
                        if (!strip.isRecycled) strip.recycle()
                    }
                }
            }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: UnsupportedOperationException) {
            null
        }
    }

    private fun openRegionDecoder(photo: PhotoRef): DecoderHandle? {
        if (photo.localFile != null) {
            val path = File(photo.localFile).absolutePath
            val pathDecoder = tryRecoverable { createPathDecoder(path) }
            if (pathDecoder != null) {
                return DecoderHandle(pathDecoder) { pathDecoder.recycle() }
            }
        } else {
            val pfd = tryRecoverable {
                context.contentResolver.openFileDescriptor(Uri.parse(photo.uri), "r")
            }
            if (pfd != null) {
                var transferred = false
                try {
                    val fdDecoder = tryRecoverable { createFdDecoder(pfd) }
                    if (fdDecoder != null) {
                        // Keep ParcelFileDescriptor open until after decoder.recycle() so region
                        // reads never hit EBADF on OEM implementations that do not dup the fd.
                        transferred = true
                        return DecoderHandle(fdDecoder) {
                            try {
                                fdDecoder.recycle()
                            } finally {
                                closeQuietly(pfd)
                            }
                        }
                    }
                } finally {
                    if (!transferred) closeQuietly(pfd)
                }
            }
        }

        val stream = tryRecoverable { openInputStream(photo) } ?: return null
        val streamDecoder = tryRecoverable { stream.use { createStreamDecoder(it) } } ?: return null
        return DecoderHandle(streamDecoder) { streamDecoder.recycle() }
    }

    private inline fun <T> tryRecoverable(block: () -> T?): T? =
        try {
            block()
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: UnsupportedOperationException) {
            null
        }

    private fun openInputStream(photo: PhotoRef): InputStream? =
        if (photo.localFile != null) {
            FileInputStream(File(photo.localFile))
        } else {
            context.contentResolver.openInputStream(Uri.parse(photo.uri))
        }

    private fun createPathDecoder(path: String): BitmapRegionDecoder? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            BitmapRegionDecoder.newInstance(path)
        } else {
            @Suppress("DEPRECATION")
            BitmapRegionDecoder.newInstance(path, false)
        }

    private fun createFdDecoder(pfd: ParcelFileDescriptor): BitmapRegionDecoder? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            BitmapRegionDecoder.newInstance(pfd)
        } else {
            @Suppress("DEPRECATION")
            BitmapRegionDecoder.newInstance(pfd.fileDescriptor, false)
        }

    private fun createStreamDecoder(stream: InputStream): BitmapRegionDecoder? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            BitmapRegionDecoder.newInstance(stream)
        } else {
            @Suppress("DEPRECATION")
            BitmapRegionDecoder.newInstance(stream, false)
        }

    private fun closeQuietly(pfd: ParcelFileDescriptor) {
        try {
            pfd.close()
        } catch (_: IOException) {
        }
    }

    private class DecoderHandle(
        val decoder: BitmapRegionDecoder,
        private val release: () -> Unit
    ) : AutoCloseable {
        override fun close() = release()
    }
}
