package dev.local.ghostterm.runtime

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.local.ghostterm.core.Cell
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.lightBackground
import dev.local.ghostterm.vt.DetachedVt
import dev.local.ghostterm.vt.LiveVt
import java.io.FileInputStream
import kotlin.math.pow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The light theme on the real terminal engine: its colours, and what programs are told. */
@RunWith(AndroidJUnit4::class)
class TerminalThemeTest {
    private val paper = 0xfff9f5d7.toInt()
    private val ink = 0xff3c3836.toInt()
    private val grid = Grid(20, 4)
    private val sample = "plain \u001b[31mred\u001b[0m \u001b[38;5;196mcube\u001b[0m"

    /** A pipe standing in for the program: what the engine writes to it is what the program hears. */
    private class Program : AutoCloseable {
        private val pipe = ParcelFileDescriptor.createPipe()
        private val input = FileInputStream(pipe[0].fileDescriptor)
        val fd get() = pipe[1].fd
        fun heard(): String = ByteArray(input.available()).also { if (it.isNotEmpty()) input.read(it) }
            .decodeToString().replace("\u001b", "^")
        override fun close() = pipe.forEach { it.close() }
    }

    // The flag belongs to the process, so no test may leave it on for the next one.
    @After fun dark() = ThemeNative.setLight(false)

    private fun live(program: Program, test: LiveVt.() -> Unit) =
        LiveVt.open(program.fd, grid, NativeVtBackend).use(test)

    private fun LiveVt.feed(text: String) = feed(text.encodeToByteArray())
    private fun LiveVt.shown(): Frame = checkNotNull(frame())
    private fun Frame.colour(column: Int) = rows[0][column].foreground

    @Test fun lightRecoloursAnOpenScreenAndDarkRestoresIt() = Program().use { program ->
        live(program) {
            feed(sample)
            val before = shown()
            assertFalse(before.lightBackground)

            ThemeNative.setLight(true)
            val light = shown()
            assertTrue(light.lightBackground)
            assertEquals(paper, light.background)
            assertEquals(paper, light.rows[0][0].background)
            assertEquals(ink, light.colour(0))
            assertEquals(0xffcc241d.toInt(), light.colour(6))
            assertReadable("cube red", light.rows[0][10], 4.5)
            assertEquals(before.text(), light.text())

            ThemeNative.setLight(false)
            val after = shown()
            assertEquals(before.background, after.background)
            assertEquals(before.rows, after.rows)
        }
    }

    private fun draw(text: String): Frame =
        DetachedVt.create(grid.columns, grid.rows, NativeVtBackend).use { vt ->
            vt.feed(text.encodeToByteArray())
            checkNotNull(vt.frame())
        }

    private fun cell(text: String): Cell = draw(text).rows[0][0]

    private fun luminance(colour: Int): Double = listOf(16 to 0.2126, 8 to 0.7152, 0 to 0.0722).sumOf { (shift, weight) ->
        val c = (colour shr shift and 0xff) / 255.0
        weight * if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    private fun contrast(cell: Cell): Double {
        val (dark, bright) = listOf(luminance(cell.foreground), luminance(cell.background)).sorted()
        return (bright + 0.05) / (dark + 0.05)
    }

    private fun assertReadable(what: String, cell: Cell, atLeast: Double) =
        assertTrue("$what has contrast ${contrast(cell)}", contrast(cell) >= atLeast - 0.01)

    @Test fun everyIndexedColourReadsOnPaperAndOnPaintedCells() {
        ThemeNative.setLight(true)
        for (colour in 0..255) {
            assertReadable("$colour on paper", cell("\u001b[38;5;${colour}mx"), 4.5)
            for (behind in listOf(1, 3, 4, 8, 11, 196, 226, 236, 244, 250)) {
                if (colour == behind) continue
                assertReadable("$colour on $behind", cell("\u001b[38;5;$colour;48;5;${behind}mx"), 4.5)
            }
        }
        assertReadable("default text on a dark panel", cell("\u001b[48;5;236mx"), 4.5)
        assertReadable("reversed yellow", cell("\u001b[33;7mx"), 4.5)
    }

    @Test fun yellowAndGreenKeepTheirHue() {
        ThemeNative.setLight(true)
        val yellow = cell("\u001b[38;2;255;255;0mx").foreground
        assertTrue(yellow shr 16 and 0xff > (yellow and 0xff) + 60)
        assertTrue(yellow shr 8 and 0xff > (yellow and 0xff) + 60)
        val green = cell("\u001b[38;2;0;255;0mx").foreground
        assertTrue(green shr 8 and 0xff > maxOf(green shr 16 and 0xff, green and 0xff) + 60)
    }

    @Test fun readablePairsAndTheDarkThemeAreLeftAlone() {
        val herdr = "\u001b[38;2;60;56;54;48;2;235;219;178mx"
        val pale = "\u001b[38;2;255;255;0;48;2;249;245;215mx"
        assertEquals(0xffffff00.toInt(), cell(pale).foreground)
        ThemeNative.setLight(true)
        assertEquals(0xff3c3836.toInt(), cell(herdr).foreground)
        assertEquals(0xffebdbb2.toInt(), cell(herdr).background)
        assertReadable("pale yellow", cell(pale), 4.5)
    }

    @Test fun dimTextArrivesAlreadyFadedAndReadable() {
        val faint = 32
        assertEquals(faint, cell("\u001b[2mx").style and faint)
        ThemeNative.setLight(true)
        for (colour in listOf("2", "2;33", "2;92", "2;38;5;226")) {
            val dim = cell("\u001b[${colour}mx")
            assertEquals("the renderer must not fade it again", 0, dim.style and faint)
            assertReadable("dim $colour", dim, 3.5)
        }
        assertTrue("dim stays quieter than plain text", contrast(cell("\u001b[2mx")) < contrast(cell("x")))
    }

    @Test fun hiddenTextAndJoiningShapesKeepTheirColour() {
        ThemeNative.setLight(true)
        val hidden = cell("\u001b[38;2;255;255;0;48;2;255;255;0mx")
        assertEquals(hidden.background, hidden.foreground)
        for (shape in listOf("\u2588", "\u2584", "\ue0b0")) {
            assertEquals(0xffffff00.toInt(), cell("\u001b[38;2;255;255;0m$shape").foreground)
        }
        assertReadable("box line", cell("\u001b[38;2;255;255;0m\u2500"), 3.0)
    }

    @Test fun anEngineCreatedWhileLightStartsLight() {
        ThemeNative.setLight(true)
        DetachedVt.create(grid.columns, grid.rows, NativeVtBackend).use { vt ->
            assertEquals(paper, checkNotNull(vt.frame()).background)
        }
    }

    @Test fun aQueryIsAnsweredInBothThemes() = Program().use { program ->
        live(program) {
            feed("\u001b[?996n")
            assertEquals("^[?997;1n", program.heard())
            ThemeNative.setLight(true)
            feed("\u001b[?996n")
            assertEquals("^[?997;2n", program.heard())
        }
    }

    @Test fun onlySubscribersHearAboutAChange() = Program().use { program ->
        live(program) {
            ThemeNative.setLight(true)
            shown()
            assertEquals("", program.heard())
        }
        ThemeNative.setLight(false)
        live(program) {
            feed("\u001b[?2031h")
            shown()
            program.heard()
            ThemeNative.setLight(true)
            shown()
            assertEquals("^[?997;2n", program.heard())
            shown()
            assertEquals("told once", "", program.heard())
            ThemeNative.setLight(false)
            shown()
            assertEquals("^[?997;1n", program.heard())
        }
    }

    @Test fun aChangeMissedWhileDetachedIsToldOnAttach() = Program().use { program ->
        val live = LiveVt.open(program.fd, grid, NativeVtBackend)
        live.feed("\u001b[?2031h")
        live.frame()
        program.heard()
        live.park().use { parked ->
            ThemeNative.setLight(true)
            assertEquals(paper, checkNotNull(parked.frame()).background)
            assertEquals("", program.heard())
            parked.attach(program.fd).use { assertEquals("^[?997;2n", program.heard()) }
        }
    }

    @Test fun aReplayedSubscriptionIsToldOnAttach() = Program().use { program ->
        ThemeNative.setLight(true)
        DetachedVt.create(grid.columns, grid.rows, NativeVtBackend).use { replay ->
            replay.feed("\u001b[?2031h\u001b[?996n".encodeToByteArray())
            replay.frame()
            replay.attach(program.fd).use { assertEquals("^[?997;2n", program.heard()) }
        }
    }
}
