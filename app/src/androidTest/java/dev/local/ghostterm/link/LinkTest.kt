package dev.local.ghostterm.link

import androidx.test.platform.app.InstrumentationRegistry
import dev.local.ghostterm.core.Grid
import dev.local.ghostterm.core.ReadingPage
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.link.transport.LinkAccess
import dev.local.ghostterm.link.transport.LinkError
import dev.local.ghostterm.link.transport.LinkFailure
import dev.local.ghostterm.link.transport.LinkNative
import dev.local.ghostterm.link.transport.LinkOp
import dev.local.ghostterm.link.transport.LinkStatus
import dev.local.ghostterm.link.transport.ResumeScreen
import dev.local.ghostterm.reader.SavedPage
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class LinkTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun nativeAddressFailureIncludesAStableCodeAndDiagnostic() {
        val failure = assertThrows(LinkFailure::class.java) {
            LinkNative.invoke(ByteArray(32), "x".repeat(4097), LinkOp.Host, "", -1, -1)
        }
        assertEquals(LinkError.Invalid, failure.error)
        assertEquals("invalid address", failure.message)
    }

    @Test fun automaticCleanupKeepsHistoryOtherHostsAndNewShells() {
        val dir = File(context.cacheDir, UUID.randomUUID().toString())
        try {
            val vault = Vault(dir)
            val host = Host("host", "Mac", "ticket")
            val stale = Remote("gone", "old", host.id)
            val other = Remote("other", "another host", "linux")
            val fresh = Remote("fresh", "new", host.id)
            vault.remember(host)
            vault.remember(stale)
            vault.remember(other)
            vault.save(stale.id, stale.label, ReadingPage(listOf("kept"), 0), 1L)
            val checked = listOf(stale, other.copy(host = host.id))
            vault.remember(fresh)
            assertTrue(vault.removeShortcuts(checked))
            assertFalse(vault.removeShortcuts(checked))
            val reopened = Vault(dir)
            assertEquals(setOf(other, fresh), reopened.remotes().toSet())
            assertEquals(listOf(host), reopened.hosts())
            assertEquals(stale.id, reopened.pages().single().id)
        } finally { dir.deleteRecursively() }
    }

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

    @Test fun pendingHistoryHonorsPrivateDeleteAndClearAcrossReopen() = runBlocking {
        val dir = File(context.cacheDir, UUID.randomUUID().toString())
        val vault = Vault(dir)
        val saved = SavedPage("shell", "title", 1L, ReadingPage(listOf("one", "two"), 0))
        suspend fun drain() {
            val completed = CompletableDeferred<Boolean>()
            vault.checkpoint(saved.copy(id = "barrier")) { completed.complete(it) }
            assertTrue(withTimeout(5000) { completed.await() })
        }
        try {
            // Hold the vault monitor so the writer cannot race ahead of these transitions.
            synchronized(vault) {
                vault.checkpoint(saved)
                saved.page.anchor(1, 12)
                vault.checkpoint(saved)
                saved.page.anchor(0, 0)
            }
            drain()
            val restored = Vault(dir).pages().single { it.id == saved.id }.page
            assertEquals(1, restored.row)
            assertEquals(12, restored.offset)
            synchronized(vault) {
                vault.checkpoint(saved)
                vault.privateMode(saved.id, true)
                vault.privateMode(saved.id, false)
                vault.checkpoint(saved.copy(id = "deleted"))
                vault.deletePage("deleted")
                vault.begin("deleted")
            }
            drain()
            assertEquals(listOf("barrier"), Vault(dir).pages().map { it.id })
            synchronized(vault) {
                vault.checkpoint(saved.copy(id = "pending"))
                vault.clear()
                vault.begin("pending")
                vault.begin("barrier")
            }
            drain()
            assertEquals(listOf("barrier"), Vault(dir).pages().map { it.id })

            vault.privateMode(saved.id, true)
            synchronized(vault) {
                vault.privacy.toggle(saved.id)
                // Re-entering Reader while the old page is leaving must see the pending opt-in.
                assertTrue(vault.privacy[saved.id].changing)
                vault.checkpoint(saved)
            }
            withTimeout(5000) { vault.privacy.observe(saved.id).first { it.canSave } }
            drain()
            assertEquals(listOf("barrier"), Vault(dir).pages().map { it.id })
        } finally { dir.deleteRecursively() }
        Unit
    }

    @Test fun restoreOnlySavedShellAndNeverReplayCreate() {
        val dir = File(context.cacheDir, UUID.randomUUID().toString())
        val host = Host("host", "Mac", "ticket")
        val shell = Remote("shell-id", "shell", host.id)
        val page = SavedPage(shell.id, "title", 1L, ReadingPage(listOf("line"), 0))
        try {
            val vault = Vault(dir)
            vault.resume(shell.id, true)
            assertFalse(File(dir, "resume").readBytes().decodeToString().contains(shell.id))
            val reopened = Vault(dir)
            fun restore(remote: Remote) = reopened.restore(listOf(host), listOf(remote), listOf(page))
            assertEquals(Attach(host, shell, false, page, true), restore(shell))
            assertNull(restore(shell.copy(id = "different")))
            assertNull(reopened.restore(emptyList(), listOf(shell), listOf(page)))
            val privateShell = shell.copy(privateHistory = true)
            assertEquals(Attach(host, privateShell, false, null, false), restore(privateShell))
            reopened.resume(null)
            assertFalse(reopened.hasResume())
            assertNull(restore(shell))
        } finally { dir.deleteRecursively() }
    }

    @Test fun wrappedIdentityCannotFallBackToAnUnprotectedKey() {
        val dir = File(context.cacheDir, UUID.randomUUID().toString())
        try {
            val vault = Vault(dir)
            val original = vault.secret()
            val wrapped = ByteArray(60) { 44 }
            vault.replaceDevice(original, wrapped)
            val reopened = Vault(dir)
            assertTrue(reopened.protected())
            assertArrayEquals(wrapped, reopened.envelope())
            assertTrue(runCatching { reopened.secret() }.isFailure)
            assertTrue(runCatching { reopened.replaceDevice(original, original) }.isFailure)
            reopened.replaceDevice(wrapped, original)
            assertFalse(reopened.protected())
            assertArrayEquals(original, reopened.secret())
            assertTrue(runCatching { reopened.resetInvalidIdentity() }.isFailure)
            reopened.replaceDevice(original, wrapped)
            reopened.resume("shell")
            reopened.remember(Host("host", "Mac", "ticket"))
            reopened.save("shell", "title", ReadingPage(listOf("line"), 0), 1L)
            reopened.resetInvalidIdentity()
            assertTrue(reopened.hosts().isEmpty())
            assertTrue(reopened.pages().isEmpty())
            assertFalse(reopened.hasResume())
            assertFalse(reopened.secret().contentEquals(original))
        } finally { dir.deleteRecursively() }
    }

    @Test fun pairedShell() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val invite = args.getString("invite")
        assumeTrue(invite != null)
        val parts = requireNotNull(invite).split(".")
        val vault = Vault(context)
        val key = vault.secret()
        val host = Host(LinkNative.invoke(key, parts[1], LinkOp.Host, "", -1, -1), "Mac", parts[1])
        val device = LinkNative.invoke(key, "", LinkOp.Device, "", -1, -1)
        android.util.Log.i("LinkTest", "Device $device")
        check(LinkNative.invoke(key, host.ticket, LinkOp.Pair, parts[2], -1, -1) == "paired")
        val remote = Remote(UUID.randomUUID().toString(), "check", host.id)
        suspend fun connected(terminal: RemoteTerminal) {
            val state = withTimeout(25_000) { terminal.observe().first { it != LinkStatus.Connecting } }
            assertEquals(LinkStatus.Live, state)
        }
        suspend fun waitFor(terminal: RemoteTerminal, marker: String): String =
            withTimeout(8_000) { terminal.frame.first { marker in it.text() } }.text()
        val owner = LinkAccess(key.copyOf())
        owner.recorder.start()
        try {
            val pid = RemoteTerminal().use { terminal ->
                terminal.start(owner, host, remote, true)
                connected(terminal)
                terminal.resize(Grid(96, 32, 8, 16))
                terminal.typing().toggle()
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
                terminal.start(owner, host, remote, false)
                connected(terminal)
                waitFor(terminal, "SHELL-$pid")
                terminal.send("echo SAME-\$\$\r".encodeToByteArray())
                waitFor(terminal, "SAME-$pid")
                android.util.Log.i("LinkTest", "Restored $pid, 96x32")
                // Android route callbacks are only hints. The same live stream
                // can still be writable before the next onAvailable callback.
                owner.updateRoute(null)
                delay(1800)
                terminal.send("echo ROUTE-\$\$\r".encodeToByteArray())
                waitFor(terminal, "ROUTE-$pid")
                if (args.getString("stall") == "true") {
                    // Pause only the disposable daemon for 4.7 s. A delayed PONG
                    // used to disable input or replace this very attachment.
                    android.util.Log.i("LinkTest", "PAUSE_HOST")
                    delay(550)
                    owner.networkChanged()
                    delay(3300)
                    assertEquals(LinkStatus.Live, terminal.observe().value)
                    assertTrue("SAME-$pid" in terminal.frame.value.text())
                    terminal.send("echo SLOW-\$\$\r".encodeToByteArray())
                    val screen = waitFor(terminal, "SLOW-$pid")
                    assertEquals(1, screen.lines().count { it.trim() == "SLOW-$pid" })
                    assertEquals(LinkStatus.Live, terminal.observe().value)
                    assertTrue(terminal.insertDraft("echo RESUMED-\$\$"))
                    terminal.send("\r".encodeToByteArray())
                    waitFor(terminal, "RESUMED-$pid")
                    android.util.Log.i("LinkTest", "Delayed input arrived once on original attachment for $pid")
                }
            }
            owner.recorder.stop()
            val recording = owner.recorder.report()
            assertTrue(recording.contains("Input to next output"))
            assertTrue(recording.contains("Network NoDefault"))
            assertTrue(recording.contains(" rtt="))
            for (privateText in listOf(device, host.ticket, remote.id, "SHELL-", "ROUTE-", "echo", "stty")) {
                assertFalse(recording.contains(privateText))
            }
            val dir = File(context.cacheDir, UUID.randomUUID().toString())
            try {
                val shortcuts = Vault(dir)
                val old = remote.copy(id = UUID.randomUUID().toString())
                shortcuts.remember(old)
                shortcuts.remember(remote)
                LinkAccess(key.copyOf()).use { access ->
                    assertTrue(pruneShortcuts(shortcuts, access, host, shortcuts.remotes()))
                    assertEquals(listOf(remote), shortcuts.remotes())
                    assertFalse(pruneShortcuts(shortcuts, access, host, shortcuts.remotes()))
                }
            } finally { dir.deleteRecursively() }
            val cycles = args.getString("cycles")?.toInt() ?: 0
            if (cycles > 0) {
                LinkAccess(key.copyOf()).use { access ->
                    repeat(3) { assertTrue(remote.id in access.call(host.ticket, LinkOp.Discover, "").lines()) }
                    ResumeScreen().use { slot ->
                        for (i in 0..cycles) {
                            RemoteTerminal(slot).use { terminal ->
                                terminal.start(access, host, remote, false)
                                connected(terminal)
                                if (i == 0) {
                                    terminal.send("counter=0\r".encodeToByteArray())
                                } else {
                                    val sync = terminal.observeMetrics().value.sync
                                    assertTrue("Attempt $i used $sync", sync.startsWith("Incremental"))
                                    val screen = waitFor(terminal, "MARK-$pid-$i!")
                                    assertFalse("NEVER-REPLAY" in screen)
                                    assertEquals(1, screen.lines().count { it.trim() == "MARK-$pid-$i!" })
                                }
                                if (i < cycles) {
                                    terminal.send("((counter+=1)); echo PRE-\$\$-\$counter; sleep 0.1; echo MARK-\$\$-\$counter'!'\r".encodeToByteArray())
                                    waitFor(terminal, "PRE-$pid-${i + 1}")
                                }
                                terminal.offline()
                                terminal.send("echo NEVER-REPLAY\r".encodeToByteArray())
                                delay(160)
                            }
                        }
                        android.util.Log.i("LinkTest", "Passed $cycles resumes for PID $pid")
                    }
                    RemoteTerminal().use { terminal ->
                        terminal.start(access, host, remote, false)
                        connected(terminal)
                        terminal.send("echo START-\$\$; sleep 0.3; seq 1 10000; echo FINISH-\$\$\r".encodeToByteArray())
                        waitFor(terminal, "START-$pid")
                    }
                    delay(1200)
                    RemoteTerminal().use { terminal ->
                        terminal.start(access, host, remote, false)
                        connected(terminal)
                        waitFor(terminal, "FINISH-$pid")
                        assertTrue(terminal.observeMetrics().value.gap)
                        val lines = checkNotNull(terminal.detachCopy()).lines.map { it.trim() }
                        assertTrue("9900" in lines)
                        assertEquals(1, lines.count { it == "9999" })
                        assertFalse("5000" in lines)
                    }
                }
            }
            args.getString("sshUser")?.let { user ->
                owner.recorder.start()
                RemoteTerminal().use { terminal ->
                    terminal.start(owner, host, remote, false)
                    connected(terminal)
                    compareEcho(context, terminal, user)
                    owner.recorder.stop()
                    assertTrue(owner.recorder.report().contains("Outages 0"))
                    assertFalse(owner.recorder.report().contains("qzjvx"))
                }
            }
        } finally {
            owner.close()
            assertEquals("", owner.recorder.report())
            LinkNative.invoke(key, host.ticket, LinkOp.Terminate, remote.id, -1, -1)
        }
        Unit
    }
}
