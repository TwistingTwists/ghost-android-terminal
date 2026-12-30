package dev.local.ghostterm.runtime

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.local.ghostterm.core.Frame
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.lightBackground
import dev.local.ghostterm.vt.DetachedVt
import dev.local.ghostterm.vt.LiveVt
import java.io.FileInputStream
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
            assertEquals("colours above 15 stay built in", before.colour(10), light.colour(10))
            assertEquals(before.text(), light.text())

            ThemeNative.setLight(false)
            val after = shown()
            assertEquals(before.background, after.background)
            assertEquals(before.rows, after.rows)
        }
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
