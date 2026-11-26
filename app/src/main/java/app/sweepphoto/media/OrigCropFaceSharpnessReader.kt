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
import app.sweepphoto.analysis.BlurEvaluator
import app.sweepphoto.analysis.FaceRoiGeometry
import app.sweepphoto.analysis.OrigCropSharpness
import app.sweepphoto.analysis.OrigCropSharpnessSource
import app.sweepphoto.analysis.PhotoRef
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Bounded full-resolution sRGB face sharpness reader (Option 2 `OrigCrop`).
 *
 * Uses [BitmapRegionDecoder] so only a square region around the detected face (further capped by
 * power-of-2 `inSampleSize` above `MAX_ORIG_CROP_DECODE_EDGE = 1536`) is decoded into ARGB_8888
 * sRGB memory, avoiding full-frame 12–50MP allocations.
 *
 * Lifecycle mirrors [FullResNimaSampler]: `File` path first, then `ParcelFileDescriptor` with
 * `decoder.recycle()` guaranteed to run before `pfd.close()`, falling back to [InputStream] only
 * when path/fd region decoder construction fails. Never swallows `SecurityException` or
 * `CancellationException`.
 */
class OrigCropFaceSharpnessReader(private val context: Context) : OrigCropSharpnessSource {

    override fun measure(
        photo: PhotoRef,
        leftEye1024X: Double,
        leftEye1024Y: Double,
        rightEye1024X: Double,
        rightEye1024Y: Double,
        previewWidth: Int,
        previewHeight: Int,
        sourceWidth: Int,
        sourceHeight: Int,
        sourceOrientation: Int
    ): OrigCropSharpness? {
        val handle = openRegionDecoder(photo) ?: return null
        return try {
            handle.use {
                val decoder = it.decoder
                val rawWidth = if (decoder.width > 0) decoder.width else sourceWidth
                val rawHeight = if (decoder.height > 0) decoder.height else sourceHeight
                val plan = FaceRoiGeometry.planOrigCrop(
                    leftEye1024X = leftEye1024X,
                    leftEye1024Y = leftEye1024Y,
                    rightEye1024X = rightEye1024X,
                    rightEye1024Y = rightEye1024Y,
                    previewWidth = previewWidth,
                    previewHeight = previewHeight,
                    rawWidth = rawWidth,
                    rawHeight = rawHeight,
                    sourceOrientation = sourceOrientation
                ) ?: return null

                val options = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
                    inSampleSize = plan.inSampleSize
                }
                val regionRect = Rect(
                    plan.rawRect.left,
                    plan.rawRect.top,
                    plan.rawRect.right,
                    plan.rawRect.bottom
                )
                val crop = decoder.decodeRegion(regionRect, options) ?: return null
                try {
                    if (crop.config != Bitmap.Config.ARGB_8888 || crop.width < 3 || crop.height < 3) {
                        return null
                    }
                    val eyeCoords = plan.eyeCoordsInDecodedCrop(crop.width, crop.height)
                    val sharpness = BlurEvaluator.computeFaceSobelP999(
                        bitmap = crop,
                        leftEyeX = eyeCoords[0],
                        leftEyeY = eyeCoords[1],
                        rightEyeX = eyeCoords[2],
                        rightEyeY = eyeCoords[3],
                        mirrored = plan.mirrored
                    ) ?: return null
                    if (!sharpness.isFinite()) return null
                    OrigCropSharpness(
                        sharpness = sharpness,
                        origEyeDistancePx = plan.origEyeDistancePx
                    )
                } finally {
                    if (!crop.isRecycled) crop.recycle()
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
