package dev.local.ghostterm.ui.terminal

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RenderNode
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.ScrollBounds
import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalRendererTest {
    private val renderer = TerminalRenderer(InstrumentationRegistry.getInstrumentation().targetContext, 13f)
    private val height = renderer.rowHeight
    private fun stripe(color: Int) = listOf(Cell("", Color.WHITE, color, 0))
    private val frame = Frame(
        listOf(stripe(Color.RED), stripe(Color.BLUE)), Color.BLACK, null,
        scrollBounds = ScrollBounds(1, 3, generation = 0, origin = 0),
    )

    @Test fun softwareCanvasFillsBothEdgesClipsAndRestoresTransform() {
        val image = Bitmap.createBitmap(32, height * 2 + 1, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        val edge = stripe(Color.GREEN)
        renderer.draw(canvas, frame, false, 1f, edge)
        assertEquals(Color.GREEN, image.getPixel(0, 0))
        assertEquals(Color.RED, image.getPixel(0, 1))
        assertEquals(Color.BLACK, image.getPixel(0, height * 2))
        renderer.draw(canvas, frame, false, -1f, edge)
        assertEquals(Color.RED, image.getPixel(0, 0))
        assertEquals(Color.BLUE, image.getPixel(0, height - 1))
        assertEquals(Color.GREEN, image.getPixel(0, height * 2 - 1))
        assertEquals(Color.BLACK, image.getPixel(0, height * 2))
        renderer.draw(canvas, frame, false, -1f, null)
        assertEquals(Color.BLUE, image.getPixel(0, height * 2 - 1))
    }

    @Test fun twoRowPreviewSuppliesTheIncomingPixelsBeforeTheWorkerCommits() {
        val image = Bitmap.createBitmap(32, height * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        val next = frame.copy(rows = listOf(stripe(Color.GREEN), stripe(Color.YELLOW)), scrollBounds = ScrollBounds(3, 3, generation = 0, origin = 0))
        renderer.draw(canvas, frame, false, -height - 1f, frame.rows[0], next)
        assertEquals(Color.BLUE, image.getPixel(0, 0))
        assertEquals(Color.GREEN, image.getPixel(0, height - 1))
        assertEquals(Color.YELLOW, image.getPixel(0, height * 2 - 1))
        renderer.draw(canvas, next, false, height + 1f, next.rows[1], frame)
        assertEquals(Color.RED, image.getPixel(0, 0))
        assertEquals(Color.BLUE, image.getPixel(0, 1))
        assertEquals(Color.GREEN, image.getPixel(0, height * 2 - 1))
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    fun hardwareRecordingsFollowContentAcrossScrollReversalResizeAndRelease() {
        val target = RenderNode("test")
        fun render(screen: Frame, shift: Float = 0f, edge: List<Cell>? = null): Int {
            val canvas = target.beginRecording(256, height * 3)
            return try {
                renderer.draw(canvas, screen, true, shift, edge)
            } finally {
                target.endRecording()
            }
        }
        assertEquals(0, render(frame))
        assertEquals(2, render(frame.copy(cursor = 0 to 1)))
        val next = frame.copy(rows = listOf(frame.rows[1], stripe(Color.GREEN)), scrollBounds = ScrollBounds(2, 3, generation = 0, origin = 0))
        assertEquals(2, render(next, 2f, frame.rows[0]))
        assertEquals(3, render(next, 1f, frame.rows[0]))
        assertEquals(2, render(frame))
        // A prune lowers the offset of the same rows: their positions, and recordings, stay.
        assertEquals(2, render(frame.copy(scrollBounds = ScrollBounds(0, 2, generation = 1, origin = 1))))
        assertEquals(1, render(frame.copy(rows = listOf(stripe(Color.YELLOW), frame.rows[1]))))
        assertEquals(0, render(frame.copy(background = Color.WHITE)))
        assertEquals(0, render(frame.copy(rows = frame.rows.take(1))))
        renderer.release()
        assertEquals(0, render(frame.copy(rows = frame.rows.take(1))))
        renderer.release()
    }
}
