package app.sweepphoto.data.db

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

/**
 * D2 acceptance support: the app-side index must handle 20,000 metadata rows without loading
 * bitmaps or unbounded lists. This test exercises the same DAO/batching path the indexer uses.
 */
@RunWith(AndroidJUnit4::class)
class MediaItemDaoTest {

    private lateinit var db: SweepPhotoDatabase
    private lateinit var dao: MediaItemDao

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, SweepPhotoDatabase::class.java).build()
        dao = db.mediaItemDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun twentyThousandMetadataItemsIndexAndQueryByDay() = runBlocking {
        val startDate = LocalDate.parse("2026-01-01")
        val items = (0 until 20_000).map { index ->
            entity(
                mediaId = index.toLong(),
                dateKey = startDate.plusDays((index / 200).toLong()).toString()
            )
        }
        items.chunked(200).forEach { batch -> dao.upsertAll(batch) }

        val days = dao.observeDaySummaries(Availability.AVAILABLE).first()
        assertEquals(100, days.size)
        assertEquals(20_000, days.sumOf { it.photoCount })

        val firstDay = days.first().dateKey
        val dayPhotos = dao.observePhotosForDay(firstDay, Availability.AVAILABLE).first()
        assertEquals(200, dayPhotos.size)
        assertEquals(20_000, dao.observePhotoCount(Availability.AVAILABLE).first())
    }

    @Test
    fun missingReconciliationHidesButKeepsRows() = runBlocking {
        dao.upsertAll((0L until 10L).map { entity(it, "2026-10-23") })

        dao.markMissing(dao.existingItems().take(3), indexedAtMs = 42L)

        assertEquals(7, dao.observePhotoCount(Availability.AVAILABLE).first())
        assertEquals(3, dao.existingItems().count { it.availability == Availability.MISSING })
        assertEquals(7, dao.observeDaySummaries(Availability.AVAILABLE).first().single().photoCount)
    }

    private fun entity(mediaId: Long, dateKey: String) = MediaItemEntity(
        volumeName = "external_primary",
        mediaId = mediaId,
        uri = "content://media/external/images/media/$mediaId",
        providerVersion = "1",
        generationModified = "1",
        sizeBytes = 1024,
        mimeType = "image/jpeg",
        width = 100,
        height = 100,
        takenAtMs = 1_700_000_000_000,
        dateKey = dateKey,
        dateSource = DateSource.TAKEN,
        utcOffsetSeconds = null,
        bucketId = 1,
        bucketName = "Camera",
        formatSafety = FormatSafety.STATIC_VERIFIED,
        availability = Availability.AVAILABLE,
        indexedAtMs = 1_700_000_000_000
    )
}
