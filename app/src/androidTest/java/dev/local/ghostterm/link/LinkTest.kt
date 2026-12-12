package dev.local.ghostterm.link

import androidx.test.platform.app.InstrumentationRegistry
import dev.local.ghostterm.core.ReadingPage
import dev.local.ghostterm.core.Grid
import java.util.UUID
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class LinkTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun encryptedRestoreAndPrivateMode() {
        val id = UUID.randomUUID().toString()
        val page = ReadingPage(listOf("secret-marker", "second"), 0)
        page.anchor(1, 11)
        val vault = Vault(context)
        val file = File(context.noBackupFilesDir, "ghost-link/page-$id")
        try {
            vault.save(id, "test", page, 1000L)
            assertFalse(file.readBytes().decodeToString().contains("secret-marker"))
            val copy = Vault(context).pages().first { it.id == id }.page
            assertEquals(page.lines, copy.lines)
            assertEquals(1, copy.row)
            assertEquals(11, copy.offset)
            vault.privateMode(id, true)
            vault.save(id, "test", page, 1000L)
            assertFalse(file.exists())
        } finally { vault.deletePage(id) }
    }

    @Test fun pairedShell() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val invite = args.getString("invite")
        assumeTrue(invite != null)
        val parts = requireNotNull(invite).split(".")
        val vault = Vault(context)
        val key = vault.secret()
        val host = Host(LinkNative.call(key, parts[1], "host", "", -1, -1), "Mac", parts[1])
        val device = LinkNative.call(key, "", "device", "", -1, -1)
        android.util.Log.i("LinkTest", "Device $device")
        check(LinkNative.call(key, host.ticket, "pair", parts[2], -1, -1) == "paired")
        val remote = Remote(UUID.randomUUID().toString(), "check", host.id)
        suspend fun connected(terminal: RemoteTerminal) {
            val state = withTimeout(25_000) { terminal.observe().first { it != "Connecting…" } }
            assertEquals("", state)
        }
        suspend fun waitFor(terminal: RemoteTerminal, marker: String): String =
            withTimeout(8_000) { terminal.frame.first { marker in it.text() } }.text()
        try {
            val pid = RemoteTerminal().use { terminal ->
                terminal.start(vault, host, remote, true)
                connected(terminal)
                terminal.resize(Grid(96, 32, 8, 16))
                terminal.send("printf 'SHELL-%s\\n' \"\$\$\"; stty size\r".encodeToByteArray())
                val output = waitFor(terminal, "32 96")
                val pid = requireNotNull(Regex("SHELL-([0-9]+)").find(output)).groupValues[1]
                terminal.history.freeze()
                terminal.history.refresh()
                withTimeout(8000) { terminal.history.observe().first { it == null } }
                pid
            }
            delay(750)
            RemoteTerminal().use { terminal ->
                terminal.start(vault, host, remote, false)
                connected(terminal)
                waitFor(terminal, "SHELL-$pid")
                terminal.send("echo SAME-\$\$\r".encodeToByteArray())
                waitFor(terminal, "SAME-$pid")
                android.util.Log.i("LinkTest", "Restored $pid, 96x32")
            }
        } finally {
            LinkNative.call(key, host.ticket, "terminate", remote.id, -1, -1)
        }
        Unit
    }
}
