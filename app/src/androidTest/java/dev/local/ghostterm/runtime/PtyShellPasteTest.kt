package dev.local.ghostterm.runtime

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.SessionCommand
import dev.local.ghostterm.core.Shell
import java.io.File
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Paste as the pty receives it. A real [PtyShell] runs a child in raw mode that copies the next N
 * input bytes to a file, so the assertion is on the exact bytes the shell would have read rather
 * than on how the grid happened to draw them.
 */
@RunWith(AndroidJUnit4::class)
class PtyShellPasteTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private var shell: Shell? = null

    @After
    fun close() {
        shell?.close()
        shell = null
    }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        throw AssertionError("Timed out waiting for $what")
    }

    /**
     * Starts a raw-mode child that copies the next [count] input bytes to a fresh file. Raw mode is
     * what makes the capture faithful: no echo, no line editing, no CR/NL translation. The READY
     * line is drawn by this terminal's own parser, so seeing it means the bracketed paste mode (when
     * enabled) has already been consumed before the paste is sent.
     */
    private fun startCapture(count: Int, bracketed: Boolean): Pair<Shell, File> {
        val output = File(context.cacheDir, "paste-${System.nanoTime()}.bin")
        val script = buildString {
            append("/system/bin/stty raw -echo; ")
            if (bracketed) append("printf '\\033[?2004h'; ")
            append("printf 'READY\\r\\n'; ")
            append("/system/bin/head -c $count > '${output.path}'")
        }
        val opened = PtyShell.open(
            SessionCommand(
                listOf("/system/bin/sh", "-c", script),
                mapOf("PATH" to "/system/bin", "HOME" to context.filesDir.path),
            ),
            Grid(80, 24),
        )
        opened.start { }
        shell = opened
        waitUntil("the child to be ready") { opened.frame.value.text().contains("READY") }
        return opened to output
    }

    private fun pasteAndRead(text: String, count: Int, bracketed: Boolean): ByteArray {
        val (session, output) = startCapture(count, bracketed)
        session.paste(text)
        waitUntil("the child to receive $count bytes") { output.length() >= count }
        return output.readBytes()
    }

    @Test
    fun pastedSequenceArrivesAsTheSafeEncoding() {
        val bytes = pasteAndRead("\u001b[0;47;48m", count = 10, bracketed = false)

        assertArrayEquals(" [0;47;48m".encodeToByteArray(), bytes)
        assertTrue(bytes.none { it == 0x1b.toByte() })
    }

    @Test
    fun plainTextPasteIsUnchanged() {
        assertArrayEquals(
            "hello world".encodeToByteArray(),
            pasteAndRead("hello world", count = 11, bracketed = false),
        )
    }

    @Test
    fun multiLinePasteKeepsItsLines() {
        assertArrayEquals(
            "line1\rline2\r".encodeToByteArray(),
            pasteAndRead("line1\nline2\n", count = 12, bracketed = false),
        )
    }

    @Test
    fun bracketedPasteWrapsTheSafeEncoding() {
        val expected = "\u001b[200~ [0;47;48m\u001b[201~".encodeToByteArray()

        assertArrayEquals(
            expected,
            pasteAndRead("\u001b[0;47;48m", count = expected.size, bracketed = true),
        )
    }
}