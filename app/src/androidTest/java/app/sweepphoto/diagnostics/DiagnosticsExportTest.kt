package app.sweepphoto.diagnostics

import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileFilter
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class DiagnosticsExportTest {
    @Test
    fun exportReadsLogFilesOffTheMainThread() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fileReadThread = AtomicReference<Thread>()
        val directory = object : File(context.cacheDir, "export-test-log") {
            override fun listFiles(filter: FileFilter?): Array<File>? {
                fileReadThread.set(Thread.currentThread())
                return super.listFiles(filter)
            }
        }
        val exporter = DiagnosticsExporter(context, OperationLog(directory))
        withContext(Dispatchers.Main) { exporter.export() }
        assertNotNull("The export must collect the local operation log", fileReadThread.get())
        assertNotSame(
            "Export must not read local log files on the UI thread",
            Looper.getMainLooper().thread,
            fileReadThread.get()
        )
    }

    @Test
    fun exportPrunesOnlyExpiredDiagnosticArchives() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val now = System.currentTimeMillis()
        val directory = File(context.cacheDir, "diagnostics").apply { mkdirs() }
        val old = File(directory, "sweepphoto-diagnostics-expired.zip").apply {
            writeText("expired")
            setLastModified(now - 8L * 24 * 60 * 60 * 1000)
        }
        val fresh = File(directory, "sweepphoto-diagnostics-recent.zip").apply { writeText("shared") }
        val unrelated = File(directory, "other-export.zip").apply {
            writeText("unrelated")
            setLastModified(now - 8L * 24 * 60 * 60 * 1000)
        }
        try {
            DiagnosticsExporter(context, OperationLog(File(context.cacheDir, "export-test-log")))
                .export()
            assertFalse("Expired own archives must be pruned", old.exists())
            assertTrue("Recent shares must remain readable", fresh.exists())
            assertTrue("Other exports must remain untouched", unrelated.exists())
        } finally {
            old.delete()
            fresh.delete()
            unrelated.delete()
        }
    }
}
