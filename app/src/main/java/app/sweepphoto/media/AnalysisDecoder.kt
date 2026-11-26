package app.sweepphoto.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import app.sweepphoto.analysis.AnalysisVersions
import app.sweepphoto.analysis.PhotoRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Analysis-only format scope. Static JPEG/PNG/HEIF are analysed (ADR-0001/ADR-0018); every other
 * container and the motion/compound variants stay protected from deletion until separately verified.
 */
class UnsupportedAnalysisFormatException(message: String) : IOException(message)

/**
 * Production analysis decoder (ADR-0001, ADR-0018): `ImageDecoder` with `ALLOCATOR_SOFTWARE`, target
 * longest edge 1536, tone/color handling that ends in sRGB, EXIF orientation applied by ImageDecoder
 * for all 1–8.
 *
 * Color path:
 * - JPEG/PNG carry their ICC profile in-band (APP2/iCCP); the bitmap keeps its source color space
 *   and the native resize-first chain converts it to sRGB with LittleCMS (the verified D4 path).
 * - HEIF/HEIC embed the profile in the container (`colr` ICC/nclx), which [EmbeddedIcc] does not
 *   parse yet. The platform color management is used instead: the decode target is sRGB and the
 *   native transform skips ICC conversion, so P3 HEIC data is never silently treated as sRGB.
 *
 * The sRGB resize/ICC chain and 4-worker preprocessing stay in [app.sweepphoto.analysis.NativeImageTransformer].
 * No list/preview decoding goes through this class.
 */
class AnalysisDecoder(private val context: Context) {

    class DecodedPhoto internal constructor(
        val bitmap: Bitmap,
        /** Orientation to pass to the native transform: ImageDecoder already applied it. */
        val orientation: Int,
        /** Original EXIF/container orientation (1–8), kept for diagnostics/evidence. */
        val sourceOrientation: Int,
        val sourceColorSpaceName: String,
        /** ICC bytes only when the native LCMS chain will convert them; null for platform-sRGB. */
        val sourceIcc: ByteArray?,
        val sourceWidth: Int,
        val sourceHeight: Int,
        val decodePath: String
    ) : AutoCloseable {
        override fun close() {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    suspend fun decode(photo: PhotoRef): DecodedPhoto =
        decode(photo, AnalysisVersions.DECODE_TARGET_EDGE)

    /**
     * Decodes the photo bounded by [targetLongEdge]. Phase A keeps the production 1536 chain; Phase B
     * (eye/blur defect checks) re-decodes group members at the frozen 1024 analysis-preview long edge
     * (ADR-0017/ADR-0019). EXIF orientation and ICC handling are identical to the 1536 path.
     */
    suspend fun decode(photo: PhotoRef, targetLongEdge: Int): DecodedPhoto = withContext(Dispatchers.IO) {
        require(targetLongEdge > 0) { "targetLongEdge must be positive: $targetLongEdge" }
        if (photo.localFile != null) {
            decodeFile(File(photo.localFile), targetLongEdge)
        } else {
            decodeUri(Uri.parse(photo.uri), targetLongEdge)
        }
    }

    fun decodeFile(
        file: File,
        targetLongEdge: Int = AnalysisVersions.DECODE_TARGET_EDGE
    ): DecodedPhoto {
        // Harness-only path (production uses content URIs). Keep a signature check so a fixture of an
        // unverified container (RAW/AVIF/…) cannot silently enter the analysis chain.
        if (!hasSupportedSignature(file)) {
            throw UnsupportedAnalysisFormatException("Unsupported file signature: ${file.name}")
        }
        return decode(
            label = file.name,
            openStream = { FileInputStream(file) },
            source = ImageDecoder.createSource(file),
            readOrientation = {
                ExifInterface(file).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            },
            targetLongEdge = targetLongEdge
        )
    }

    fun decodeUri(
        uri: Uri,
        targetLongEdge: Int = AnalysisVersions.DECODE_TARGET_EDGE
    ): DecodedPhoto {
        val resolver = context.contentResolver
        val mimeType = resolver.getType(uri)
        // Unknown MIME is protected rather than guessed: only verified analysis formats are decoded.
        if (!AnalysisFormats.isSupportedMime(mimeType)) {
            throw UnsupportedAnalysisFormatException("Unsupported analysis MIME: $mimeType")
        }
        return decode(
            label = "content:$uri",
            openStream = { resolver.openInputStream(uri) },
            source = ImageDecoder.createSource(resolver, uri),
            readOrientation = {
                resolver.openInputStream(uri)?.use {
                    ExifInterface(it).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )
                } ?: ExifInterface.ORIENTATION_NORMAL
            },
            targetLongEdge = targetLongEdge
        )
    }

    private fun hasSupportedSignature(file: File): Boolean {
        val magic = ByteArray(16)
        val read = file.inputStream().use { it.read(magic) }
        return AnalysisFormats.isSupportedFileHeader(magic.copyOf(read))
    }

    private fun decode(
        label: String,
        openStream: () -> InputStream?,
        source: ImageDecoder.Source,
        readOrientation: () -> Int,
        targetLongEdge: Int
    ): DecodedPhoto {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStream = openStream() ?: throw IOException("Source missing: $label")
        boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("Invalid bounds: $label")
        val sourceSpace = bounds.outColorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB)

        var orientation = readOrientation()
        if (orientation !in 1..8) orientation = ExifInterface.ORIENTATION_NORMAL
        val orientedWidth = if (orientation >= 5) bounds.outHeight else bounds.outWidth
        val orientedHeight = if (orientation >= 5) bounds.outWidth else bounds.outHeight
        val scale = min(1.0, targetLongEdge / max(orientedWidth, orientedHeight).toDouble())
        val targetWidth = max(1, (orientedWidth * scale).roundToInt())
        val targetHeight = max(1, (orientedHeight * scale).roundToInt())

        // Read the in-band ICC profile before decoding: it decides whether the native LittleCMS path
        // converts the bitmap or the platform has to produce sRGB pixels itself.
        val embeddedIcc = try {
            EmbeddedIcc.read(openStream)
        } catch (error: IOException) {
            throw IOException("ICC read failed: $label", error)
        }
        val colorPath = when {
            embeddedIcc != null -> ColorPath.Lcms
            sourceSpace.isSrgb -> ColorPath.SourceSrgb
            else -> ColorPath.PlatformSrgb
        }
        val targetSpace = when (colorPath) {
            ColorPath.Lcms, ColorPath.SourceSrgb -> sourceSpace
            ColorPath.PlatformSrgb -> ColorSpace.get(ColorSpace.Named.SRGB)
        }

        val bitmap = try {
            ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                decoder.setTargetSize(targetWidth, targetHeight)
                // LCMS path keeps the source space; otherwise the decode already ends in sRGB.
                decoder.setTargetColorSpace(targetSpace)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = false
            }
        } catch (error: ImageDecoder.DecodeException) {
            throw IOException("Decode failed: $label", error)
        }

        // ImageDecoder already applied EXIF/container orientation; native must not rotate a second time.
        return DecodedPhoto(
            bitmap = bitmap,
            orientation = ExifInterface.ORIENTATION_NORMAL,
            sourceOrientation = orientation,
            sourceColorSpaceName = sourceSpace.name,
            sourceIcc = if (colorPath == ColorPath.Lcms) embeddedIcc else null,
            sourceWidth = bounds.outWidth,
            sourceHeight = bounds.outHeight,
            decodePath = "ImageDecoder-target-$targetLongEdge;" +
                "sourceExif=$orientation;color=${colorPath.diagnostic}"
        )
    }

    /** Kept small so diagnostics/evidence can say which color-management path ran. */
    private enum class ColorPath(val diagnostic: String) {
        /** In-band ICC profile converted by the verified native LittleCMS chain. */
        Lcms("lcms"),

        /** Source space already sRGB, no conversion needed. */
        SourceSrgb("source-srgb"),

        /** Container color profile (e.g. HEIF `colr` P3) converted to sRGB by the platform decode. */
        PlatformSrgb("platform-srgb")
    }

}
