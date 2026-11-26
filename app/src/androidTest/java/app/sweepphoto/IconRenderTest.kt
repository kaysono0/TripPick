package app.sweepphoto

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * Every vendored Hugeicons VectorDrawable must inflate and draw visible pixels.
 * Catches malformed pathData/fill/stroke attributes that would otherwise fail only at runtime.
 */
@RunWith(AndroidJUnit4::class)
class IconRenderTest {
    @Test
    fun allVendoredIconsRender() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val icons = listOf(
            R.drawable.ic_arrow_left,
            R.drawable.ic_close,
            R.drawable.ic_chevron_down,
            R.drawable.ic_chevron_up,
            R.drawable.ic_delete,
            R.drawable.ic_delete_forever,
            R.drawable.ic_restore,
            R.drawable.ic_more_vertical,
            R.drawable.ic_info,
            R.drawable.ic_settings,
            R.drawable.ic_share,
            R.drawable.ic_pause,
            R.drawable.ic_play,
            R.drawable.ic_refresh,
            R.drawable.ic_auto_select,
            R.drawable.ic_keep_all,
            R.drawable.ic_check,
            R.drawable.ic_compare,
            R.drawable.ic_swap,
            R.drawable.ic_edit,
            R.drawable.ic_undo,
            R.drawable.ic_calendar,
            R.drawable.ic_album,
        )
        val size = 96
        val pad = 24
        val cols = 6
        val rows = (icons.size + cols - 1) / cols
        val sheet = Bitmap.createBitmap(
            cols * (size + pad) + pad,
            rows * (size + pad) + pad,
            Bitmap.Config.ARGB_8888,
        )
        val canvas = Canvas(sheet)
        canvas.drawColor(0xFFFAF9F6.toInt())

        icons.forEachIndexed { i, id ->
            val drawable = ContextCompat.getDrawable(ctx, id) ?: error("drawable null: $id")
            val left = pad + (i % cols) * (size + pad)
            val top = pad + (i / cols) * (size + pad)
            drawable.setBounds(left, top, left + size, top + size)
            drawable.setTint(0xFF1B1F24.toInt())
            drawable.draw(canvas)

            val probe = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(Canvas(probe))
            val visible = (0 until size).sumOf { y ->
                (0 until size).count { x -> (probe.getPixel(x, y) ushr 24) > 0 }
            }
            assertTrue("icon $id draws no visible pixels", visible > 50)
            probe.recycle()
        }

        val out = File(ctx.filesDir, "icon-sheet.png")
        FileOutputStream(out).use { sheet.compress(Bitmap.CompressFormat.PNG, 100, it) }
        sheet.recycle()
        println("WROTE ${out.absolutePath}")
    }
}
