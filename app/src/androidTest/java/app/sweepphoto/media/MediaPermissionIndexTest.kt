package app.sweepphoto.media

import android.Manifest
import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.sweepphoto.data.IndexState
import app.sweepphoto.data.MediaIndexRepository
import app.sweepphoto.data.db.Availability
import app.sweepphoto.data.db.PhotoDecision
import app.sweepphoto.data.db.PhotoDecisionEntity
import app.sweepphoto.data.db.SweepPhotoDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The provider is the system boundary; indexing and decision persistence use real Room. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 34)
class MediaPermissionIndexTest {
    @Test
    fun refreshedPartialSelectionUpdatesIndexedPhotosAndOnlyChangesRevisionForNewVisibility() = runBlocking {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val provider = VisiblePhotosProvider()
        val context = PermissionContext(base, ContentResolver.wrap(provider)).apply {
            permission = MediaPermissionState.PARTIAL
        }
        val db = Room.inMemoryDatabaseBuilder(base, SweepPhotoDatabase::class.java).build()
        val repository = MediaIndexRepository(context, db.mediaItemDao())
        try {
            provider.visibleIds = listOf(1L)
            repository.refresh()
            val first = withTimeout(5_000) { repository.indexState.first { it is IndexState.Done } } as IndexState.Done

            repository.refresh()
            val unchanged = withTimeout(5_000) { repository.indexState.first { it is IndexState.Done } } as IndexState.Done
            assertEquals(first.visibilityRevision, unchanged.visibilityRevision)

            provider.visibleIds = listOf(2L)
            repository.refresh()
            val changed = withTimeout(5_000) { repository.indexState.first { it is IndexState.Done } } as IndexState.Done
            assertEquals(first.visibilityRevision + 1, changed.visibilityRevision)
            val dateKey = db.mediaItemDao().daySummaries(Availability.AVAILABLE).single().dateKey
            assertEquals(listOf(2L), repository.photosForDay(dateKey).first().map { it.mediaId })
            db.mediaItemDao().updateAvailability(MediaStore.VOLUME_EXTERNAL_PRIMARY, 1L, Availability.MISSING, 123L)

            context.permission = MediaPermissionState.NONE
            repository.cancel()
            assertEquals(IndexState.Idle, repository.indexState.value)
            assertTrue(repository.invalidateRevokedAccess())
            assertEquals(emptyList<Long>(), repository.photosForDay(dateKey).first().map { it.mediaId })
            assertEquals(Availability.INACCESSIBLE, db.mediaItemDao().existingItems().single { it.mediaId == 2L }.availability)
            assertEquals(Availability.MISSING, db.mediaItemDao().existingItems().single { it.mediaId == 1L }.availability)

            context.permission = MediaPermissionState.FULL
            provider.visibleIds = listOf(2L)
            repository.ensureIndexed()
            withTimeout(5_000) { repository.indexState.first { it is IndexState.Done } }
            assertEquals(listOf(2L), repository.photosForDay(dateKey).first().map { it.mediaId })
            // An old revoke task arriving after access was restored must leave the new index alone.
            assertFalse(repository.invalidateRevokedAccess())
            assertEquals(listOf(2L), repository.photosForDay(dateKey).first().map { it.mediaId })
        } finally {
            repository.cancel()
            db.close()
        }
    }

    @Test
    fun changingPartialSelectionHidesOldRowsWithoutClaimingDeletionOrLosingDecisions() = runBlocking {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val provider = VisiblePhotosProvider()
        val context = PermissionContext(base, ContentResolver.wrap(provider))
        val db = Room.inMemoryDatabaseBuilder(base, SweepPhotoDatabase::class.java).build()
        try {
            val dao = db.mediaItemDao()
            val indexer = MediaStoreIndexer(context, dao)
            provider.visibleIds = listOf(1L, 2L)
            indexer.scan { _, _ -> }
            val keep = PhotoDecisionEntity(
                volumeName = MediaStore.VOLUME_EXTERNAL_PRIMARY,
                mediaId = 1L,
                sourceRevision = "unchanged-source",
                decision = PhotoDecision.KEEP,
                decidedAtMs = 123L,
                decisionRevision = 1,
                originGroupId = null
            )
            db.photoDecisionDao().upsert(keep)
            val pending = keep.copy(mediaId = 2L, decision = PhotoDecision.PENDING)
            db.photoDecisionDao().upsert(pending)

            context.permission = MediaPermissionState.PARTIAL
            provider.visibleIds = listOf(2L)
            val reduced = indexer.scan { _, _ -> }

            assertEquals(0, reduced.missing)
            assertEquals(listOf(2L), dao.photosByMediaIds(listOf(1L, 2L)).map { it.mediaId })
            assertFalse(dao.existingItems().any { it.availability == Availability.MISSING })
            assertEquals(Availability.INACCESSIBLE, dao.existingItems().single { it.mediaId == 1L }.availability)
            assertEquals(keep, db.photoDecisionDao().find(keep.volumeName, keep.mediaId))

            // The enum remains PARTIAL, but the selected media set changes.
            provider.visibleIds = listOf(1L)
            indexer.scan { _, _ -> }
            assertEquals(listOf(1L), dao.photosByMediaIds(listOf(1L, 2L)).map { it.mediaId })
            assertEquals(keep, db.photoDecisionDao().find(keep.volumeName, keep.mediaId))
            assertEquals(pending, db.photoDecisionDao().find(pending.volumeName, pending.mediaId))

            context.permission = MediaPermissionState.FULL
            provider.visibleIds = listOf(1L, 2L)
            indexer.scan { _, _ -> }
            assertEquals(setOf(1L, 2L), dao.photosByMediaIds(listOf(1L, 2L)).map { it.mediaId }.toSet())
            assertEquals(keep, db.photoDecisionDao().find(keep.volumeName, keep.mediaId))
            assertEquals(pending, db.photoDecisionDao().find(pending.volumeName, pending.mediaId))
        } finally {
            db.close()
        }
    }

    private class PermissionContext(base: Context, private val resolver: ContentResolver) : ContextWrapper(base) {
        var permission = MediaPermissionState.FULL
        override fun getApplicationContext(): Context = this
        override fun getContentResolver(): ContentResolver = resolver
        override fun checkPermission(permission: String, pid: Int, uid: Int): Int = when {
            permission == Manifest.permission.READ_MEDIA_IMAGES && this.permission == MediaPermissionState.FULL ->
                PackageManager.PERMISSION_GRANTED
            permission == Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED && this.permission == MediaPermissionState.PARTIAL ->
                PackageManager.PERMISSION_GRANTED
            else -> PackageManager.PERMISSION_DENIED
        }
    }

    private class VisiblePhotosProvider : ContentProvider() {
        var visibleIds = listOf<Long>()
        override fun onCreate(): Boolean = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
            MatrixCursor(requireNotNull(projection)).apply {
                visibleIds.forEach { id ->
                    addRow(projection.map { column ->
                        when (column) {
                            MediaStore.MediaColumns._ID -> id
                            MediaStore.MediaColumns.VOLUME_NAME -> MediaStore.VOLUME_EXTERNAL_PRIMARY
                            MediaStore.MediaColumns.MIME_TYPE -> "image/jpeg"
                            MediaStore.MediaColumns.WIDTH, MediaStore.MediaColumns.HEIGHT -> 100
                            MediaStore.MediaColumns.SIZE -> 1024L
                            MediaStore.MediaColumns.DATE_TAKEN -> 1_700_000_000_000L
                            MediaStore.MediaColumns.DATE_ADDED -> 1_700_000_000L
                            MediaStore.MediaColumns.GENERATION_MODIFIED -> 1L
                            else -> null
                        }
                    }.toTypedArray())
                }
            }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("read only")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = error("read only")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = error("read only")
    }
}
