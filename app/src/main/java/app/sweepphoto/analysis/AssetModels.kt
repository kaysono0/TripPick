package app.sweepphoto.analysis

import android.content.Context
import android.content.res.AssetFileDescriptor
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** Maps uncompressed APK assets (models/ICC profiles) without copying the full model into heap. */
object AssetModels {
    fun map(context: Context, assetPath: String): ByteBuffer {
        context.assets.openFd(assetPath).use { descriptor: AssetFileDescriptor ->
            FileInputStream(descriptor.fileDescriptor).use { stream ->
                return stream.channel.map(
                    FileChannel.MapMode.READ_ONLY,
                    descriptor.startOffset,
                    descriptor.length
                )
            }
        }
    }
}
