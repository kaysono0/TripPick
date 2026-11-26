package app.sweepphoto.media

import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.MediaStore
import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.MediaItemDao
import app.sweepphoto.data.db.MediaItemEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.ZoneId
import kotlin.coroutines.coroutineContext

/**
 * Streams MediaStore image metadata into Room in batches. Only metadata is read; pixels are never
 * decoded here (DEVELOPMENT §3.2).
 *
 * Only a successful FULL-permission scan can establish missing items. Partial selections hide
 * inaccessible rows without changing user decisions or claiming the originals disappeared.
 */
class MediaStoreIndexer(
    private val context: Context,
    private val dao: MediaItemDao
) {

    data class ScanResult(
        val scanned: Int,
        val changed: Int,
        val missing: Int,
        val durationMs: Long,
        val visibleMediaKeys: Set<String>
    )

    private val contentResolver = context.contentResolver

    suspend fun scan(onProgress: suspend (scanned: Int, changed: Int) -> Unit): ScanResult =
        withContext(Dispatchers.IO) {
            val startedAt = System.nanoTime()
            val initialPermission = MediaPermissions.current(context)
            if (initialPermission == MediaPermissionState.NONE) throw SecurityException("No photo access")
            val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            val selection = "${MediaStore.MediaColumns.IS_PENDING} = 0 AND " +
                "${MediaStore.MediaColumns.IS_TRASHED} = 0"
            val existing = dao.existingItems().associateBy { it.mediaKey }
            val seen = HashSet<String>(existing.size)
            val versionByVolume = HashMap<String, String?>()
            val collectionByVolume = HashMap<String, Uri>()
            val zone = ZoneId.systemDefault()
            val indexedAtMs = System.currentTimeMillis()
            var scanned = 0
            var changed = 0
            val batch = ArrayList<MediaItemEntity>(BATCH_SIZE)

            val cursor = contentResolver.query(collection, PROJECTION, selection, null, null)
                ?: throw IOException("MediaStore 查询返回空游标")

            cursor.use { c ->
                val idIndex = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val volumeIndex = c.getColumnIndexOrThrow(MediaStore.MediaColumns.VOLUME_NAME)
                val mimeIndex = c.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                val widthIndex = c.getColumnIndexOrThrow(MediaStore.MediaColumns.WIDTH)
                val heightIndex = c.getColumnIndexOrThrow(MediaStore.MediaColumns.HEIGHT)
                val sizeIndex = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val takenIndex = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_TAKEN)
                val addedIndex = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                val generationIndex = c.getColumnIndexOrThrow(MediaStore.MediaColumns.GENERATION_MODIFIED)
                val bucketIdIndex = c.getColumnIndexOrThrow(MediaStore.MediaColumns.BUCKET_ID)
                val bucketNameIndex = c.getColumnIndexOrThrow(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)

                while (c.moveToNext()) {
                    coroutineContext.ensureActive()
                    val mediaId = c.getLong(idIndex)
                    val volume = c.stringValue(volumeIndex) ?: MediaStore.VOLUME_EXTERNAL_PRIMARY
                    val mediaKey = "$volume:$mediaId"
                    seen += mediaKey

                    val generation = c.stringValue(generationIndex)
                    val prior = existing[mediaKey]
                    val isChanged = prior == null ||
                        prior.generationModified != generation ||
                        prior.availability != Availability.AVAILABLE

                    if (isChanged) {
                        val mimeType = c.stringValue(mimeIndex)
                        val date = MediaMetadata.deriveDate(
                            takenAtMs = c.longOrNull(takenIndex),
                            addedAtSeconds = c.longOrNull(addedIndex),
                            zone = zone
                        )
                        val volumeUri = collectionByVolume.getOrPut(volume) {
                            MediaStore.Images.Media.getContentUri(volume)
                        }
                        val providerVersion = versionByVolume.getOrPut(volume) {
                            runCatching { MediaStore.getVersion(context, volume) }.getOrNull()
                        }
                        batch += MediaItemEntity(
                            volumeName = volume,
                            mediaId = mediaId,
                            uri = ContentUris.withAppendedId(volumeUri, mediaId).toString(),
                            providerVersion = providerVersion,
                            generationModified = generation,
                            sizeBytes = c.longOrNull(sizeIndex) ?: 0L,
                            mimeType = mimeType,
                            width = c.getInt(widthIndex),
                            height = c.getInt(heightIndex),
                            takenAtMs = date.effectiveAtMs,
                            dateKey = date.dateKey,
                            dateSource = date.dateSource,
                            utcOffsetSeconds = null,
                            bucketId = c.longOrNull(bucketIdIndex),
                            bucketName = c.stringValue(bucketNameIndex),
                            formatSafety = MediaMetadata.classifyFormat(mimeType),
                            availability = Availability.AVAILABLE,
                            indexedAtMs = indexedAtMs
                        )
                        changed++
                    }

                    scanned++
                    if (batch.size >= BATCH_SIZE) {
                        dao.upsertAll(batch.toList())
                        batch.clear()
                        onProgress(scanned, changed)
                    }
                }
            }

            coroutineContext.ensureActive()
            if (batch.isNotEmpty()) {
                dao.upsertAll(batch)
            }

            val currentPermission = MediaPermissions.current(context)
            if (currentPermission == MediaPermissionState.NONE) throw SecurityException("Photo access revoked")
            val canEstablishMissing = initialPermission == MediaPermissionState.FULL &&
                currentPermission == MediaPermissionState.FULL
            val invisible = existing.values.filter {
                it.mediaKey !in seen && it.availability != Availability.MISSING
            }
            if (canEstablishMissing) {
                dao.markMissing(invisible, indexedAtMs)
            } else {
                invisible.forEach {
                    coroutineContext.ensureActive()
                    dao.updateAvailability(it.volumeName, it.mediaId, Availability.INACCESSIBLE, indexedAtMs)
                }
            }
            onProgress(scanned, changed)

            ScanResult(
                scanned = scanned,
                changed = changed,
                missing = if (canEstablishMissing) invisible.size else 0,
                durationMs = (System.nanoTime() - startedAt) / 1_000_000,
                visibleMediaKeys = seen
            )
        }

    private fun Cursor.longOrNull(index: Int): Long? =
        if (isNull(index)) null else getLong(index)

    /** MediaStore column types differ across providers/OS versions; coerce to a stable string. */
    private fun Cursor.stringValue(index: Int): String? = when (getType(index)) {
        Cursor.FIELD_TYPE_NULL -> null
        Cursor.FIELD_TYPE_INTEGER -> getLong(index).toString()
        Cursor.FIELD_TYPE_FLOAT -> getDouble(index).toString()
        else -> getString(index)
    }

    private companion object {
        const val BATCH_SIZE = 200

        val PROJECTION = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.VOLUME_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.GENERATION_MODIFIED,
            MediaStore.MediaColumns.BUCKET_ID,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME
        )
    }
}
