package dev.local.ghostterm.link

import dev.local.ghostterm.core.ReadingPage
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.link.model.Remote
import dev.local.ghostterm.reader.PageSummary
import dev.local.ghostterm.reader.SavedPage
import dev.local.ghostterm.storage.EncryptedBox
import dev.local.ghostterm.storage.EntryFileStore
import dev.local.ghostterm.storage.KeyProvider
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VaultStorageTest {
    @get:Rule val temp = TemporaryFolder()

    private class CountingKeyProvider : KeyProvider {
        private val keys = ConcurrentHashMap<String, SecretKey>()
        val lookups = AtomicInteger(0)

        override fun getOrCreate(alias: String): SecretKey {
            lookups.incrementAndGet()
            return keys.computeIfAbsent(alias) {
                KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            }
        }
    }

    private class CountingFileStore : EntryFileStore {
        val readsByName = ConcurrentHashMap<String, AtomicInteger>()
        val writesByName = ConcurrentHashMap<String, AtomicInteger>()
        val bytesWrittenByName = ConcurrentHashMap<String, AtomicLong>()
        val failNextWriteFor = ConcurrentHashMap<String, AtomicBoolean>()

        fun resetCounts() {
            readsByName.clear()
            writesByName.clear()
            bytesWrittenByName.clear()
        }

        fun reads(name: String): Int = readsByName[name]?.get() ?: 0
        fun writes(name: String): Int = writesByName[name]?.get() ?: 0
        fun bytesWritten(name: String): Long = bytesWrittenByName[name]?.get() ?: 0L
        fun totalReadsMatching(prefix: String): Int =
            readsByName.entries.filter { it.key.startsWith(prefix) }.sumOf { it.value.get() }

        override fun exists(file: File): Boolean = file.exists()

        override fun read(file: File): ByteArray? {
            if (!file.exists()) return null
            readsByName.computeIfAbsent(file.name) { AtomicInteger(0) }.incrementAndGet()
            return file.readBytes()
        }

        override fun write(file: File, iv: ByteArray, ciphertext: ByteArray) {
            if (failNextWriteFor[file.name]?.compareAndSet(true, false) == true) {
                throw IOException("Simulated disk full for ${file.name}")
            }
            writesByName.computeIfAbsent(file.name) { AtomicInteger(0) }.incrementAndGet()
            bytesWrittenByName.computeIfAbsent(file.name) { AtomicLong(0) }
                .addAndGet((iv.size + ciphertext.size).toLong())
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.outputStream().use {
                it.write(iv)
                it.write(ciphertext)
            }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }

        override fun delete(file: File) {
            file.delete()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun newVault(
        dir: File = temp.root,
        keys: CountingKeyProvider = CountingKeyProvider(),
        files: CountingFileStore = CountingFileStore(),
    ): Vault = Vault(dir, Dispatchers.IO.limitedParallelism(2), keys, files)

    private suspend fun Vault.checkpointAndAwait(saved: SavedPage): Boolean {
        val done = CompletableDeferred<Boolean>()
        checkpoint(saved) { done.complete(it) }
        return withTimeout(5_000) { done.await() }
    }

    @Test fun scrollAnchorCheckpointWritesTinySidecarWithoutRewritingPageBody() = runBlocking {
        val keys = CountingKeyProvider()
        val files = CountingFileStore()
        val vault = newVault(keys = keys, files = files)
        val lines = List(4_000) { "line-$it " + "x".repeat(80) }
        val page = ReadingPage(lines, 0)
        val saved = SavedPage("shell-1", "dev · Mac", 1_700_000_000_000L, page)

        // First checkpoint writes full page body once.
        assertTrue(vault.checkpointAndAwait(saved))
        assertEquals(1, files.writes("page-shell-1"))
        assertEquals(0, files.writes("anchor-shell-1"))
        val initialPageBytes = files.bytesWritten("page-shell-1")
        assertTrue(
            "Compressed v2 page must be much larger than an anchor sidecar yet compact (was $initialPageBytes B)",
            initialPageBytes in 2_000L..64_000L,
        )

        // Subsequent scroll settles with the same page must ONLY write tiny anchor sidecar.
        for (step in 1..10) {
            page.anchor(step * 250, step * 7)
            assertTrue(vault.checkpointAndAwait(saved))
        }
        assertEquals("Page body must never be rewritten on scroll settle", 1, files.writes("page-shell-1"))
        assertEquals(10, files.writes("anchor-shell-1"))
        val avgAnchorBytes = files.bytesWritten("anchor-shell-1") / 10L
        assertTrue("Anchor sidecar must be tiny (was $avgAnchorBytes B)", avgAnchorBytes in 40L..160L)
        assertTrue("Anchor sidecar ($avgAnchorBytes B) must be far smaller than page ($initialPageBytes B)", avgAnchorBytes * 20 < initialPageBytes)

        // Reopen fresh Vault and verify both page(id) and pages() restore the sidecar anchor.
        val reopened = newVault(keys = keys, files = files)
        val byId = requireNotNull(reopened.page("shell-1"))
        assertEquals(2_500, byId.page.row)
        assertEquals(70, byId.page.offset)
        assertEquals(lines, byId.page.lines)

        val all = reopened.pages().single()
        assertEquals(2_500, all.page.row)
        assertEquals(70, all.page.offset)

        // Scrolling a page opened from disk must ALSO take the anchor fast path.
        files.resetCounts()
        byId.page.anchor(3_100, 19)
        assertTrue(reopened.checkpointAndAwait(byId))
        assertEquals(0, files.writes("page-shell-1"))
        assertEquals(1, files.writes("anchor-shell-1"))
    }

    @Test fun legacyPageWithoutSidecarAndIndexLoadsCleanly() = runBlocking {
        val keys = CountingKeyProvider()
        val files = CountingFileStore()
        // Write a legacy page-<id> directly without anchor or index.
        val rawHistoryBox = EncryptedBox(temp.root, "ghost.history.v1", keys, files)
        val legacyJson = JSONObject()
            .put("title", "Legacy Shell")
            .put("time", 42_000L)
            .put("row", 2)
            .put("pixels", 15)
            .put("lines", JSONArray(listOf("l0", "l1", "l2", "l3")))
            .toString().encodeToByteArray()
        rawHistoryBox.write("page-legacy", legacyJson)
        assertFalse(File(temp.root, "anchor-legacy").exists())
        assertFalse(File(temp.root, "index").exists())

        val vault = newVault(keys = keys, files = files)
        assertEquals(listOf(PageSummary("legacy", "Legacy Shell", 42_000L)), vault.pageSummaries())
        assertTrue("Summary lookup must build index for subsequent runs", File(temp.root, "index").exists())

        val loaded = requireNotNull(vault.page("legacy"))
        assertEquals("Legacy Shell", loaded.title)
        assertEquals(42_000L, loaded.time)
        assertEquals(2, loaded.page.row)
        assertEquals(15, loaded.page.offset)

        // Scrolling the legacy page upgrades to sidecar without rewriting page-legacy.
        files.resetCounts()
        loaded.page.anchor(3, 9)
        assertTrue(vault.checkpointAndAwait(loaded))
        assertEquals(0, files.writes("page-legacy"))
        assertEquals(1, files.writes("anchor-legacy"))
        val restored = requireNotNull(newVault(keys = keys, files = files).page("legacy"))
        assertEquals(3, restored.page.row)
        assertEquals(9, restored.page.offset)
    }

    @Test fun staleOrCorruptAnchorSidecarNeverCorruptsSavedPage() {
        val keys = CountingKeyProvider()
        val files = CountingFileStore()
        val vault = newVault(keys = keys, files = files)
        val page = ReadingPage(List(50) { "line-$it" }, 10).apply { anchor(10, 5) }
        vault.save("s1", "Shell 1", page, 2_000L)

        // Write a stale anchor with mismatched captured timestamp (1000L != 2000L).
        val historyBox = EncryptedBox(temp.root, "ghost.history.v1", keys, files)
        val staleAnchor = JSONObject().put("time", 1_000L).put("row", 40).put("pixels", 99)
            .toString().encodeToByteArray()
        historyBox.write("anchor-s1", staleAnchor)

        val loaded = requireNotNull(newVault(keys = keys, files = files).page("s1"))
        assertEquals("Stale anchor row must be ignored", 10, loaded.page.row)
        assertEquals("Stale anchor pixels must be ignored", 5, loaded.page.offset)

        // Corrupt anchor ciphertext must also fall back cleanly to page body anchor.
        File(temp.root, "anchor-s1").writeBytes(ByteArray(32) { 0x7A })
        val afterCorrupt = requireNotNull(newVault(keys = keys, files = files).page("s1"))
        assertEquals(10, afterCorrupt.page.row)
        assertEquals(5, afterCorrupt.page.offset)

        // Saving a brand-new full page must delete any prior anchor sidecar.
        assertTrue(vault.saveAnchor("s1", 2_000L, 30, 12))
        assertTrue(File(temp.root, "anchor-s1").exists())
        vault.save("s1", "Shell 1 refreshed", ReadingPage(List(50) { "new-$it" }, 3), 3_000L)
        assertFalse(File(temp.root, "anchor-s1").exists())
        val refreshed = requireNotNull(vault.page("s1"))
        assertEquals(3, refreshed.page.row)
        assertEquals(0, refreshed.page.offset)
    }

    @Test fun sidecarCleanedUpOnDeletePrivateModeClearPruneAndReset() {
        val keys = CountingKeyProvider()
        val files = CountingFileStore()
        val vault = newVault(keys = keys, files = files)
        val lines = listOf("a", "b", "c")

        // 1. deletePage removes both page and anchor.
        vault.save("d1", "D1", ReadingPage(lines, 0), 100L)
        assertTrue(vault.saveAnchor("d1", 100L, 2, 4))
        assertTrue(File(temp.root, "anchor-d1").exists())
        vault.deletePage("d1")
        assertFalse(File(temp.root, "page-d1").exists())
        assertFalse(File(temp.root, "anchor-d1").exists())

        // 2. privateMode(id, true) removes both page and anchor; saveAnchor rejects private id.
        vault.save("p1", "P1", ReadingPage(lines, 0), 100L)
        assertTrue(vault.saveAnchor("p1", 100L, 1, 2))
        vault.privateMode("p1", true)
        assertFalse(File(temp.root, "page-p1").exists())
        assertFalse(File(temp.root, "anchor-p1").exists())
        assertFalse(vault.saveAnchor("p1", 100L, 1, 2))
        assertFalse(File(temp.root, "anchor-p1").exists())

        // 3. clear() removes all pages, anchors (including any orphan anchor), and index.
        vault.save("c1", "C1", ReadingPage(lines, 0), 100L)
        assertTrue(vault.saveAnchor("c1", 100L, 1, 3))
        File(temp.root, "anchor-orphan").writeBytes(ByteArray(24))
        vault.clear()
        assertFalse(File(temp.root, "page-c1").exists())
        assertFalse(File(temp.root, "anchor-c1").exists())
        assertFalse(File(temp.root, "anchor-orphan").exists())
        assertFalse(File(temp.root, "index").exists())

        // 4. prune() cleans up anchors of evicted pages when exceeding maxFiles (24).
        vault.save("evict-1", "Title 1", ReadingPage(lines, 0), 1L)
        assertTrue(vault.saveAnchor("evict-1", 1L, 1, 1))
        val anchorMtime = File(temp.root, "page-evict-1").lastModified()
        File(temp.root, "page-evict-1").setLastModified(anchorMtime - 30_000L)
        for (i in 2..25) {
            val id = "evict-$i"
            vault.save(id, "Title $i", ReadingPage(lines, 0), i.toLong())
            assertTrue(vault.saveAnchor(id, i.toLong(), 1, i))
            File(temp.root, "page-$id").setLastModified(anchorMtime - (31 - i) * 1_000L)
        }
        // Trigger prune via pageSummaries(); oldest page (evict-1) must be evicted along with anchor-evict-1.
        val summaries = vault.pageSummaries()
        assertEquals(24, summaries.size)
        assertFalse(File(temp.root, "page-evict-1").exists())
        assertFalse(File(temp.root, "anchor-evict-1").exists())
        assertTrue(File(temp.root, "anchor-evict-25").exists())

        // 5. resetInvalidIdentity() removes all pages, anchors, index, and book.
        val seed = vault.secret()
        vault.replaceDevice(seed, ByteArray(60) { 9 })
        vault.remember(Host("h1", "Mac", "ticket"))
        vault.resetInvalidIdentity()
        assertTrue(vault.hosts().isEmpty())
        assertTrue(vault.pageSummaries().isEmpty())
        assertTrue(temp.root.listFiles().orEmpty().none { it.name.startsWith("anchor-") || it.name.startsWith("page-") })
        assertFalse(File(temp.root, "index").exists())
    }

    @Test fun publicPrivatePublicRoundTripRewritesFullPageThenResumesSidecar() = runBlocking {
        val keys = CountingKeyProvider()
        val files = CountingFileStore()
        val vault = newVault(keys = keys, files = files)
        val page = ReadingPage(List(200) { "line-$it" }, 0)
        val saved = SavedPage("roundtrip", "Shell", 500L, page)

        assertTrue(vault.checkpointAndAwait(saved))
        page.anchor(10, 4)
        assertTrue(vault.checkpointAndAwait(saved))
        assertEquals(1, files.writes("page-roundtrip"))
        assertEquals(1, files.writes("anchor-roundtrip"))

        vault.privateMode("roundtrip", true)
        assertFalse(File(temp.root, "page-roundtrip").exists())
        assertFalse(File(temp.root, "anchor-roundtrip").exists())

        vault.privateMode("roundtrip", false)
        files.resetCounts()
        page.anchor(20, 8)
        assertTrue(vault.checkpointAndAwait(saved))
        assertEquals("Re-enabling save must write full page body", 1, files.writes("page-roundtrip"))
        assertEquals(0, files.writes("anchor-roundtrip"))

        page.anchor(30, 12)
        assertTrue(vault.checkpointAndAwait(saved))
        assertEquals("Subsequent scroll must resume anchor fast path", 1, files.writes("page-roundtrip"))
        assertEquals(1, files.writes("anchor-roundtrip"))

        val restored = requireNotNull(newVault(keys = keys, files = files).page("roundtrip"))
        assertEquals(30, restored.page.row)
        assertEquals(12, restored.page.offset)
    }

    @Test fun overlongIdAtPageBoundaryFallsBackWithoutCrashing() = runBlocking {
        val keys = CountingKeyProvider()
        val files = CountingFileStore()
        val vault = newVault(keys = keys, files = files)
        // "page-" (5) + 95 chars = 100 (valid), "anchor-" (7) + 95 chars = 102 (exceeds 100-char limit).
        val boundaryId = "a".repeat(95)
        val page = ReadingPage(listOf("one", "two", "three"), 0)
        val saved = SavedPage(boundaryId, "Boundary", 777L, page)

        assertTrue(vault.checkpointAndAwait(saved))
        page.anchor(2, 5)
        assertTrue(vault.checkpointAndAwait(saved))
        val loaded = requireNotNull(vault.page(boundaryId))
        assertEquals(2, loaded.page.row)
        assertEquals(5, loaded.page.offset)
        vault.deletePage(boundaryId)
        assertNull(vault.page(boundaryId))
    }

    @Test fun singleFilePageLookupReadsOnlyTargetAndHandlesMissExpiryAndCorruption() {
        val keys = CountingKeyProvider()
        val files = CountingFileStore()
        val vault = newVault(keys = keys, files = files)
        for (i in 1..10) {
            vault.save("p$i", "Page $i", ReadingPage(listOf("content-$i"), 0), i * 100L)
        }
        val coldVault = newVault(keys = keys, files = files)
        files.resetCounts()

        // Cold hit reads ONLY page-p5 (and never touches any other page-*).
        val hit = requireNotNull(coldVault.page("p5"))
        assertEquals("Page 5", hit.title)
        assertEquals(1, files.reads("page-p5"))
        assertEquals(1, files.totalReadsMatching("page-"))

        // Miss does 0 reads.
        files.resetCounts()
        assertNull(vault.page("missing"))
        assertEquals(0, files.totalReadsMatching("page-"))

        // Corrupt page-p3 returns null without breaking page-p4.
        File(temp.root, "page-p3").writeBytes(ByteArray(40) { 0x13 })
        assertNull(vault.page("p3"))
        assertEquals("Page 4", vault.page("p4")?.title)

        // Expired (>7 days old) page returns null and cleans up its page + anchor files.
        assertTrue(vault.saveAnchor("p1", 100L, 0, 5))
        val expiredFile = File(temp.root, "page-p1")
        expiredFile.setLastModified(expiredFile.lastModified() - 8L * 86_400_000L)
        assertNull(vault.page("p1"))
        assertFalse(File(temp.root, "page-p1").exists())
        assertFalse(File(temp.root, "anchor-p1").exists())
    }

    @Test fun loadHubUsesSummaryIndexWithoutDecryptingPageBodies() {
        val keys = CountingKeyProvider()
        val files = CountingFileStore()
        val vault = newVault(keys = keys, files = files)
        val host = Host("h1", "Mac", "ticket-1")
        vault.remember(host)
        for (i in 1..24) {
            val remote = Remote("r$i", "Shell $i", host.id)
            vault.remember(remote)
            vault.save(remote.id, "Shell $i · Mac", ReadingPage(List(100) { "row $it" }, 0), i * 1_000L)
        }
        vault.resume("r7", reading = true)

        // Warm loadHub(restoreSession = false): 0 page-* reads, 0 book reads!
        files.resetCounts()
        val warm = vault.loadHub(restoreSession = false)
        assertTrue(warm.state.hostsLoaded)
        assertEquals(24, warm.state.pages.size)
        assertEquals(0, files.totalReadsMatching("page-"))
        assertEquals(0, files.reads("book"))

        // Cold loadHub(restoreSession = false) on a reopened Vault: reads ONLY index + book, 0 page-* reads!
        val coldVault = newVault(keys = keys, files = files)
        files.resetCounts()
        val cold = coldVault.loadHub(restoreSession = false)
        assertEquals(24, cold.state.pages.size)
        assertEquals(1, files.reads("index"))
        assertEquals(1, files.reads("book"))
        assertEquals(0, files.totalReadsMatching("page-"))

        // Cold loadHub(restoreSession = true): reads ONLY the single resumed page-r7 (not all 24)!
        val restoreVault = newVault(keys = keys, files = files)
        files.resetCounts()
        val restored = restoreVault.loadHub(restoreSession = true)
        assertEquals("r7", restored.restored?.remote?.id)
        assertEquals(true, restored.restored?.reading)
        assertEquals("Shell 7 · Mac", restored.restored?.cached?.title)
        assertEquals(1, files.reads("page-r7"))
        assertEquals(1, files.totalReadsMatching("page-"))

        // Corrupt index transparently rebuilds from page files, then caches again.
        File(temp.root, "index").writeBytes(ByteArray(32) { 0x55 })
        val rebuildVault = newVault(keys = keys, files = files)
        files.resetCounts()
        assertEquals(24, rebuildVault.pageSummaries().size)
        assertEquals(24, files.totalReadsMatching("page-"))
        files.resetCounts()
        assertEquals(24, newVault(keys = keys, files = files).pageSummaries().size)
        assertEquals(0, files.totalReadsMatching("page-"))
    }

    @Test fun bookCacheInvalidatesOnMutatorsSurvivesWriteFailureAndClearsOnLock() {
        val keys = CountingKeyProvider()
        val files = CountingFileStore()
        val vault = newVault(keys = keys, files = files)
        val host = Host("h1", "Mac", "ticket-1")
        val r1 = Remote("r1", "Shell 1", host.id)
        val r2 = Remote("r2", "Shell 2", host.id)
        vault.remember(host)
        vault.remember(r1)
        vault.remember(r2)

        // Repeated warm reads do 0 disk reads of "book".
        files.resetCounts()
        repeat(10) {
            assertEquals(listOf(host), vault.hosts())
            assertEquals(setOf(r1, r2), vault.remotes().toSet())
        }
        assertEquals(0, files.reads("book"))

        // Rename, privateMode, removeShortcuts, forget all keep cache coherent.
        vault.rename(r1.copy(label = "Renamed 1"))
        assertEquals("Renamed 1", vault.remotes().single { it.id == "r1" }.label)
        vault.privateMode("r1", true)
        assertTrue(vault.remotes().single { it.id == "r1" }.privateHistory)
        assertTrue(vault.removeShortcuts(listOf(r2)))
        assertEquals(listOf("r1"), vault.remotes().map { it.id })

        // Failed book write must NEVER poison the in-memory cache.
        files.failNextWriteFor["book"] = AtomicBoolean(true)
        assertThrows(IOException::class.java) { vault.rename(r1.copy(label = "Should Not Stick")) }
        assertEquals("Renamed 1", vault.remotes().single { it.id == "r1" }.label)

        // clearMemoryCache() (called on biometric lock) drops all cached book & summary data from RAM.
        vault.save("r1-copy", "Copy", ReadingPage(listOf("secret"), 0), 10L)
        vault.pageSummaries()
        files.resetCounts()
        vault.clearMemoryCache()
        assertEquals(listOf(host), vault.hosts())
        assertEquals(1, files.reads("book"))
        assertEquals(1, vault.pageSummaries().size)
        assertEquals(1, files.reads("index"))
    }

    @Test fun hasResumeDoesNotBlockWhileVaultMonitorIsHeld() {
        val vault = newVault()
        vault.resume("shell-1", reading = false)
        val monitorHeld = CountDownLatch(1)
        val releaseMonitor = CountDownLatch(1)
        val holder = Thread {
            synchronized(vault) {
                monitorHeld.countDown()
                releaseMonitor.await(5, TimeUnit.SECONDS)
            }
        }
        holder.start()
        assertTrue(monitorHeld.await(5, TimeUnit.SECONDS))
        try {
            assertTrue(vault.hasResume())
        } finally {
            releaseMonitor.countDown()
            holder.join(5_000)
        }
    }

    @Test fun batchShortcutPruneCoalesces15HostsWithBoundedConcurrency() = runBlocking {
        val keys = CountingKeyProvider()
        val files = CountingFileStore()
        val vault = newVault(keys = keys, files = files)

        val hosts = (1..15).map { Host("h$it", "Host $it", "ticket-$it") }
        val staleRemotes = hosts.flatMap { h ->
            listOf(Remote("stale-${h.id}-a", "Stale A", h.id), Remote("stale-${h.id}-b", "Stale B", h.id))
        }
        val liveRemotes = hosts.map { h -> Remote("live-${h.id}", "Live", h.id) }
        hosts.forEach(vault::remember)
        (staleRemotes + liveRemotes).forEach(vault::remember)

        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val removeCalls = AtomicInteger(0)
        val prunedCallbacks = AtomicInteger(0)
        files.resetCounts()

        pruneShortcutsBatch(
            hosts = hosts,
            saved = staleRemotes + liveRemotes,
            io = vault.io,
            discover = { host ->
                val cur = inFlight.incrementAndGet()
                maxInFlight.accumulateAndGet(cur, ::maxOf)
                try {
                    listOf("live-${host.id}")
                } finally {
                    inFlight.decrementAndGet()
                }
            },
            remove = { batch ->
                removeCalls.incrementAndGet()
                vault.removeShortcuts(batch)
            },
            maxConcurrency = 4,
            coalesceMs = 500L,
        ) {
            prunedCallbacks.incrementAndGet()
        }

        assertTrue("Concurrency must stay bounded <= 4 (was ${maxInFlight.get()})", maxInFlight.get() <= 4)
        assertEquals("All 15 hosts must coalesce into 1 removeShortcuts call", 1, removeCalls.get())
        assertEquals("Book must be written once for the whole batch", 1, files.writes("book"))
        assertEquals("onPruned must fire once for the whole batch", 1, prunedCallbacks.get())
        assertEquals(liveRemotes.map { it.id }.toSet(), vault.remotes().map { it.id }.toSet())
    }

    @Test fun batchShortcutPruneIsolatesErrorsAndUnreachableHostsWithoutBlockingReachableOnes() = runBlocking {
        val vault = newVault()
        val reachableHosts = (1..8).map { Host("ok-$it", "OK $it", "t-$it") }
        val failingHosts = (1..3).map { Host("err-$it", "Err $it", "t-e-$it") }
        val stalledHosts = (1..2).map { Host("hang-$it", "Hang $it", "t-h-$it") }
        val allHosts = reachableHosts + failingHosts + stalledHosts

        val saved = allHosts.map { Remote("stale-${it.id}", "Shell", it.id) }
        allHosts.forEach(vault::remember)
        saved.forEach(vault::remember)

        val neverReturns = CompletableDeferred<List<String>>()
        val prunedOnce = CompletableDeferred<Unit>()
        val prunedCount = AtomicInteger(0)

        val job = launch {
            pruneShortcutsBatch(
                hosts = allHosts,
                saved = saved,
                io = vault.io,
                discover = { host ->
                    when {
                        host.id.startsWith("err-") -> throw IOException("Host unreachable")
                        host.id.startsWith("hang-") -> neverReturns.await()
                        else -> emptyList()
                    }
                },
                remove = vault::removeShortcuts,
                maxConcurrency = 6,
                coalesceMs = 20L,
            ) {
                prunedCount.incrementAndGet()
                prunedOnce.complete(Unit)
            }
        }

        // Reachable hosts must be pruned promptly while stalled hosts are still hung!
        withTimeout(5_000) { prunedOnce.await() }
        assertTrue("Stalled hosts must still be running when reachable hosts flush", job.isActive)
        val remainingIds = vault.remotes().map { it.id }.toSet()
        for (h in reachableHosts) {
            assertFalse("Reachable host ${h.id} stale shortcut must be pruned", "stale-${h.id}" in remainingIds)
        }
        for (h in failingHosts + stalledHosts) {
            assertTrue("Unreachable/failing host ${h.id} shortcut must remain untouched", "stale-${h.id}" in remainingIds)
        }

        // Cancelling the batch cancels stalled hosts cleanly without swallowing CancellationException.
        job.cancel()
        job.join()
        assertEquals(1, prunedCount.get())
    }

    @Test fun batchShortcutPrunePropagatesCancellationAndPreservesNewlyAddedShortcut() = runBlocking {
        val vault = newVault()
        val host = Host("h1", "Mac", "ticket-1")
        val stale = Remote("old", "Old", host.id)
        val fresh = Remote("fresh", "Fresh", host.id)
        vault.remember(host)
        vault.remember(stale)

        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Boolean>()
        val job = launch {
            try {
                pruneShortcutsBatch(
                    hosts = listOf(host),
                    saved = listOf(stale),
                    io = vault.io,
                    discover = {
                        started.complete(Unit)
                        gate.await()
                        emptyList()
                    },
                    remove = vault::removeShortcuts,
                ) {}
                cancelled.complete(false)
            } catch (_: CancellationException) {
                cancelled.complete(true)
            }
        }
        withTimeout(5_000) { started.await() }
        job.cancel()
        assertTrue(withTimeout(5_000) { cancelled.await() })

        // Verify a shortcut added concurrently while discovery was running is preserved.
        pruneShortcutsBatch(
            hosts = listOf(host),
            saved = listOf(stale),
            io = vault.io,
            discover = {
                vault.remember(fresh)
                emptyList()
            },
            remove = vault::removeShortcuts,
            coalesceMs = 0L,
        ) {}
        assertEquals(listOf(fresh.id), vault.remotes().map { it.id })
    }

    @Suppress("UNCHECKED_CAST")
    private fun clearCommittedLinesWeakRef(vault: Vault, id: String) {
        val archiveField = Vault::class.java.getDeclaredField("archive").apply { isAccessible = true }
        val archive = archiveField.get(vault)
        val mapField = archive.javaClass.getDeclaredField("committedPages").apply { isAccessible = true }
        val committedMap = mapField.get(archive) as Map<String, Any>
        val entry = requireNotNull(committedMap[id]) { "Expected committedPages[$id] to exist" }
        val linesField = entry.javaClass.getDeclaredField("lines").apply { isAccessible = true }
        val weakRef = linesField.get(entry) as java.lang.ref.WeakReference<*>
        weakRef.clear()
    }

    @Test fun warmReadPageSkipsDiskAndDecryptWhileApplyingAndFallingBackOnAnchorSidecar() = runBlocking {
        val keys = CountingKeyProvider()
        val files = CountingFileStore()
        val vault = newVault(keys = keys, files = files)
        val lines = List(5_000) { "warm-line-$it " + "w".repeat(80) }
        val initialPage = ReadingPage(lines, 42).apply { anchor(42, 17) }
        val saved = SavedPage("warm-1", "dev · Mac", 1_700_000_000_000L, initialPage)

        assertTrue(vault.checkpointAndAwait(saved))
        assertEquals(1, files.writes("page-warm-1"))
        files.resetCounts()

        // Warm hit: 0 page-* reads, preserves initialRow/initialPixels and shares immutable lines list.
        val warm1 = requireNotNull(vault.page("warm-1"))
        assertEquals(0, files.reads("page-warm-1"))
        assertEquals(0, files.totalReadsMatching("page-"))
        assertEquals("dev · Mac", warm1.title)
        assertEquals(1_700_000_000_000L, warm1.time)
        assertEquals(42, warm1.page.row)
        assertEquals(17, warm1.page.offset)
        assertSame(lines, warm1.page.lines)

        // Mutating the returned ReadingPage must not leak into subsequent warm reads.
        warm1.page.anchor(999, 31)
        val warm2 = requireNotNull(vault.page("warm-1"))
        assertEquals(0, files.reads("page-warm-1"))
        assertNotSame(warm1.page, warm2.page)
        assertEquals(42, warm2.page.row)
        assertEquals(17, warm2.page.offset)

        // Anchor sidecar updates must apply on warm hit without reading page-warm-1.
        assertTrue(vault.checkpointAndAwait(warm1))
        files.resetCounts()
        val withAnchor = requireNotNull(vault.page("warm-1"))
        assertEquals(0, files.reads("page-warm-1"))
        assertEquals(1, files.reads("anchor-warm-1"))
        assertEquals(999, withAnchor.page.row)
        assertEquals(31, withAnchor.page.offset)
        assertSame(lines, withAnchor.page.lines)

        // Warm pages() also skips reading page-warm-1.
        files.resetCounts()
        val allWarm = vault.pages().single()
        assertEquals(0, files.reads("page-warm-1"))
        assertEquals(999, allWarm.page.row)
        assertEquals(31, allWarm.page.offset)

        // Corrupted anchor sidecar falls back cleanly to initialRow/initialPixels on warm hit.
        File(temp.root, "anchor-warm-1").writeBytes(ByteArray(32) { 0x5C })
        files.resetCounts()
        val afterCorruptAnchor = requireNotNull(vault.page("warm-1"))
        assertEquals(0, files.reads("page-warm-1"))
        assertEquals(42, afterCorruptAnchor.page.row)
        assertEquals(17, afterCorruptAnchor.page.offset)

        // Missing anchor sidecar falls back cleanly to initialRow/initialPixels on warm hit.
        assertTrue(File(temp.root, "anchor-warm-1").delete())
        files.resetCounts()
        val afterMissingAnchor = requireNotNull(vault.page("warm-1"))
        assertEquals(0, files.reads("page-warm-1"))
        assertEquals(0, files.reads("anchor-warm-1"))
        assertEquals(42, afterMissingAnchor.page.row)
        assertEquals(17, afterMissingAnchor.page.offset)
    }

    @Test fun warmReadPageFallsBackToDiskOnClearedWeakRefStatChangeAndCorruption() {
        val keys = CountingKeyProvider()
        val files = CountingFileStore()
        val vault = newVault(keys = keys, files = files)
        val lines = List(4_000) { "fallback-line-$it " + "f".repeat(64) }
        val page = ReadingPage(lines, 12).apply { anchor(12, 6) }
        vault.save("fb", "Fallback Shell", page, 9_000L)
        assertTrue(vault.saveAnchor("fb", 9_000L, 88, 14))

        // Confirm warm hit first.
        files.resetCounts()
        val warm = requireNotNull(vault.page("fb"))
        assertEquals(0, files.reads("page-fb"))
        assertEquals(88, warm.page.row)
        assertEquals(14, warm.page.offset)

        // 1. Cleared WeakReference with matching stat falls back to disk and re-warms cache.
        clearCommittedLinesWeakRef(vault, "fb")
        files.resetCounts()
        val afterWeakClear = requireNotNull(vault.page("fb"))
        assertEquals(1, files.reads("page-fb"))
        assertEquals("Fallback Shell", afterWeakClear.title)
        assertEquals(9_000L, afterWeakClear.time)
        assertEquals(88, afterWeakClear.page.row)
        assertEquals(14, afterWeakClear.page.offset)
        assertEquals(lines, afterWeakClear.page.lines)

        // Hold strong reference to reloaded lines; next read must be warm again.
        val reloadedLines = afterWeakClear.page.lines
        files.resetCounts()
        val rewarmed = requireNotNull(vault.page("fb"))
        assertEquals(0, files.reads("page-fb"))
        assertSame(reloadedLines, rewarmed.page.lines)

        // 2. External FileStat change (mtime bump) forces disk read and refreshes cached stat.
        val pageFile = File(temp.root, "page-fb")
        assertTrue(pageFile.setLastModified(pageFile.lastModified() + 5_000L))
        files.resetCounts()
        val afterStatChange = requireNotNull(vault.page("fb"))
        assertEquals(1, files.reads("page-fb"))
        assertEquals(88, afterStatChange.page.row)
        assertEquals(14, afterStatChange.page.offset)
        val statRefreshedLines = afterStatChange.page.lines

        files.resetCounts()
        assertSame(statRefreshedLines, requireNotNull(vault.page("fb")).page.lines)
        assertEquals(0, files.reads("page-fb"))

        // 3. clearMemoryCache() forces cold read on next lookup.
        vault.clearMemoryCache()
        files.resetCounts()
        val afterClearCache = requireNotNull(vault.page("fb"))
        assertEquals(1, files.reads("page-fb"))
        assertEquals(88, afterClearCache.page.row)
        assertEquals(14, afterClearCache.page.offset)

        // 4. Corrupt page file on disk changes stat and returns null instead of stale cache.
        pageFile.writeBytes(ByteArray(40) { 0x33 })
        files.resetCounts()
        assertNull(vault.page("fb"))
        assertEquals(1, files.reads("page-fb"))
    }

    @Suppress("UNCHECKED_CAST")
    private fun hasCommittedPage(vault: Vault, id: String): Boolean {
        val archiveField = Vault::class.java.getDeclaredField("archive").apply { isAccessible = true }
        val archive = archiveField.get(vault)
        val mapField = archive.javaClass.getDeclaredField("committedPages").apply { isAccessible = true }
        val committedMap = mapField.get(archive) as Map<String, Any>
        return id in committedMap
    }

    private fun deflateV2(writePayload: (DataOutputStream) -> Unit): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x02)
        val deflater = Deflater(Deflater.BEST_SPEED)
        try {
            val deflaterOut = DeflaterOutputStream(out, deflater, 8 * 1024)
            val data = DataOutputStream(deflaterOut)
            writePayload(data)
            data.flush()
            deflaterOut.finish()
        } finally {
            deflater.end()
        }
        return out.toByteArray()
    }

    @Test fun v2BinaryDeflateRoundTripCoversEmptyAsciiUnicodeLargeAndWarmColdReads() {
        val keys = CountingKeyProvider()
        val files = CountingFileStore()
        val vault = newVault(keys = keys, files = files)
        val rawHistoryBox = EncryptedBox(temp.root, "ghost.history.v1", keys, files)

        // 1. Empty page.
        vault.save("empty", "", ReadingPage(emptyList(), 0), 0L)
        val emptyRaw = requireNotNull(rawHistoryBox.read("page-empty"))
        assertEquals(0x02.toByte(), emptyRaw[0])
        val emptyWarm = requireNotNull(vault.page("empty"))
        assertEquals("", emptyWarm.title)
        assertEquals(0L, emptyWarm.time)
        assertEquals(0, emptyWarm.page.row)
        assertEquals(0, emptyWarm.page.offset)
        assertEquals(emptyList<String>(), emptyWarm.page.lines)
        val emptyCold = requireNotNull(newVault(keys = keys, files = files).page("empty"))
        assertEquals("", emptyCold.title)
        assertEquals(0L, emptyCold.time)
        assertEquals(emptyList<String>(), emptyCold.page.lines)

        // 2. ASCII, control characters, quotes, backslashes, and empty lines.
        val asciiLines = listOf(
            "",
            "plain ascii line",
            "quotes \"and\" \\backslashes\\ and tabs\t!",
            "\u001B[31mANSI red\u001B[0m\u0000nul\nnewline\r\ncrlf",
            "last line",
        )
        val asciiPage = ReadingPage(asciiLines, 3).apply { anchor(3, 19) }
        vault.save("ascii", "ASCII Shell", asciiPage, 123_456_789L)
        assertEquals(0x02.toByte(), requireNotNull(rawHistoryBox.read("page-ascii"))[0])
        val asciiCold = requireNotNull(newVault(keys = keys, files = files).page("ascii"))
        assertEquals("ASCII Shell", asciiCold.title)
        assertEquals(123_456_789L, asciiCold.time)
        assertEquals(3, asciiCold.page.row)
        assertEquals(19, asciiCold.page.offset)
        assertEquals(asciiLines, asciiCold.page.lines)

        // 3. Unicode, emoji, CJK, combining marks, and a >64 KiB single line (streaming large-string path).
        val hugeUnicodeLine = "🚀日本語e\u0301🔥".repeat(8_000)
        val unicodeLines = listOf(
            "Hello 世界 🌍",
            "Family emoji: 👨‍👩‍👧‍👦 + flags 🇯🇵🇮🇳",
            "Combining: cafe\u0301 naive\u0308",
            hugeUnicodeLine,
        )
        val unicodePage = ReadingPage(unicodeLines, 2).apply { anchor(2, 41) }
        vault.save("unicode", "日本語 · 🚀 Mac", unicodePage, 987_654_321L)
        val unicodeCold = requireNotNull(newVault(keys = keys, files = files).page("unicode"))
        assertEquals("日本語 · 🚀 Mac", unicodeCold.title)
        assertEquals(987_654_321L, unicodeCold.time)
        assertEquals(2, unicodeCold.page.row)
        assertEquals(41, unicodeCold.page.offset)
        assertEquals(unicodeLines, unicodeCold.page.lines)

        // 4. Large 6,000-line page: compression ratio, warm cache hit, cold read, and anchor sidecar.
        val largeLines = List(6_000) { i ->
            "2026-12-30T18:53:${"%02d".format(i % 60)} INFO [worker-${i % 8}] request=$i status=200 payload=ok"
        }
        val rawTextBytes = largeLines.sumOf { it.encodeToByteArray().size }
        val largePage = ReadingPage(largeLines, 1_234).apply { anchor(1_234, 27) }
        vault.save("large", "Prod · Mac", largePage, 5_000_000L)
        val onDiskBytes = File(temp.root, "page-large").length()
        assertTrue(
            "v2 deflate must shrink 6,000 log lines well below raw size ($onDiskBytes B vs $rawTextBytes B)",
            onDiskBytes < rawTextBytes / 4,
        )

        // Warm cache read skips disk read and preserves initialRow & initialPixels.
        files.resetCounts()
        val warmLarge = requireNotNull(vault.page("large"))
        assertEquals(0, files.reads("page-large"))
        assertEquals("Prod · Mac", warmLarge.title)
        assertEquals(5_000_000L, warmLarge.time)
        assertEquals(1_234, warmLarge.page.row)
        assertEquals(27, warmLarge.page.offset)
        assertSame(largeLines, warmLarge.page.lines)

        // Apply anchor sidecar and verify both warm and cold reads honor it.
        assertTrue(vault.saveAnchor("large", 5_000_000L, 4_567, 89))
        files.resetCounts()
        val warmAnchored = requireNotNull(vault.page("large"))
        assertEquals(0, files.reads("page-large"))
        assertEquals(4_567, warmAnchored.page.row)
        assertEquals(89, warmAnchored.page.offset)

        vault.clearMemoryCache()
        files.resetCounts()
        val coldLarge = requireNotNull(vault.page("large"))
        assertEquals(1, files.reads("page-large"))
        assertEquals("Prod · Mac", coldLarge.title)
        assertEquals(5_000_000L, coldLarge.time)
        assertEquals(4_567, coldLarge.page.row)
        assertEquals(89, coldLarge.page.offset)
        assertEquals(largeLines, coldLarge.page.lines)
    }

    @Test fun v1JsonBackwardCompatibilityLoadsCleanlyWithAnchorSidecar() {
        val keys = CountingKeyProvider()
        val files = CountingFileStore()
        val rawHistoryBox = EncryptedBox(temp.root, "ghost.history.v1", keys, files)

        val v1Lines = listOf("v1 line 0", "unicode 日本語 🚀", "quotes \"ok\" \\path\\", "v1 line 3")
        val v1Json = JSONObject()
            .put("title", "Legacy v1 · Mac")
            .put("time", 777_000L)
            .put("row", 1)
            .put("pixels", 8)
            .put("lines", JSONArray(v1Lines))
            .toString()
            .encodeToByteArray()
        assertEquals('{'.code.toByte(), v1Json[0])
        rawHistoryBox.write("page-v1compat", v1Json)

        val anchorJson = JSONObject()
            .put("time", 777_000L)
            .put("row", 3)
            .put("pixels", 22)
            .toString()
            .encodeToByteArray()
        rawHistoryBox.write("anchor-v1compat", anchorJson)

        val vault = newVault(keys = keys, files = files)
        files.resetCounts()
        val loaded = requireNotNull(vault.page("v1compat"))
        assertEquals(1, files.reads("page-v1compat"))
        assertEquals("Legacy v1 · Mac", loaded.title)
        assertEquals(777_000L, loaded.time)
        assertEquals(3, loaded.page.row)
        assertEquals(22, loaded.page.offset)
        assertEquals(v1Lines, loaded.page.lines)

        // Subsequent read hits warm cache without re-reading v1 JSON from disk.
        files.resetCounts()
        val warm = requireNotNull(vault.page("v1compat"))
        assertEquals(0, files.reads("page-v1compat"))
        assertEquals(3, warm.page.row)
        assertEquals(22, warm.page.offset)
        assertSame(loaded.page.lines, warm.page.lines)

        // Re-saving upgrades the on-disk format seamlessly to v2 (0x02).
        vault.save("v1compat", "Upgraded v2 · Mac", ReadingPage(v1Lines, 2), 888_000L)
        assertEquals(0x02.toByte(), requireNotNull(rawHistoryBox.read("page-v1compat"))[0])
        val upgraded = requireNotNull(newVault(keys = keys, files = files).page("v1compat"))
        assertEquals("Upgraded v2 · Mac", upgraded.title)
        assertEquals(888_000L, upgraded.time)
        assertEquals(2, upgraded.page.row)
        assertEquals(v1Lines, upgraded.page.lines)
    }

    @Test fun oversizedIncompressiblePayloadFailsFastWithoutPartialDiskWrite() = runBlocking {
        val keys = CountingKeyProvider()
        val files = CountingFileStore()
        val vault = newVault(keys = keys, files = files)

        // Save an existing healthy page first so we can verify an oversized overwrite leaves it intact.
        val healthyLines = listOf("healthy-0", "healthy-1")
        vault.save("keep", "Healthy", ReadingPage(healthyLines, 1), 100L)

        // Build ~12 MB of incompressible pseudo-random printable ASCII (~10 MB+ compressed -> exceeds 8 MiB cap).
        val rng = Random(1337L)
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789!@#\$%^&*()-_=+[]{}|;:,.<>?/~"
        val chars = CharArray(128)
        val oversizedLines = List(96_000) {
            for (j in chars.indices) chars[j] = alphabet[rng.nextInt(alphabet.length)]
            String(chars)
        }
        val oversizedPage = ReadingPage(oversizedLines, 0)

        // 1. Brand-new oversized save throws IllegalArgumentException and writes nothing to disk.
        files.resetCounts()
        assertThrows(IllegalArgumentException::class.java) {
            vault.save("too-big", "Too Big", oversizedPage, 200L)
        }
        assertEquals(0, files.writes("page-too-big"))
        assertFalse(File(temp.root, "page-too-big").exists())
        assertFalse(File(temp.root, "page-too-big.tmp").exists())
        assertFalse(File(temp.root, "anchor-too-big").exists())
        assertNull(vault.page("too-big"))
        assertEquals(listOf("keep"), vault.pageSummaries().map { it.id })

        // 2. Oversized overwrite on an existing page fails fast without clobbering prior valid page.
        assertThrows(IllegalArgumentException::class.java) {
            vault.save("keep", "Clobber Attempt", oversizedPage, 300L)
        }
        val intact = requireNotNull(newVault(keys = keys, files = files).page("keep"))
        assertEquals("Healthy", intact.title)
        assertEquals(100L, intact.time)
        assertEquals(healthyLines, intact.page.lines)

        // 3. Async checkpoint reports false cleanly without writing any partial file.
        assertFalse(vault.checkpointAndAwait(SavedPage("too-big-cp", "Too Big CP", 400L, oversizedPage)))
        assertFalse(File(temp.root, "page-too-big-cp").exists())
    }

    @Test fun corruptAndMaliciousV2PayloadsReturnNullAndEvictWarmCache() {
        val keys = CountingKeyProvider()
        val files = CountingFileStore()
        val vault = newVault(keys = keys, files = files)
        val rawHistoryBox = EncryptedBox(temp.root, "ghost.history.v1", keys, files)

        // Keep an independent healthy page to verify bad entries never affect other pages.
        vault.save("healthy", "Healthy Shell", ReadingPage(listOf("ok-1", "ok-2"), 1), 1_000L)

        // Create one valid v2 payload to derive truncated and trailing-byte variants.
        vault.save("template", "Template", ReadingPage(listOf("alpha", "beta", "gamma"), 1), 2_000L)
        val validV2 = requireNotNull(rawHistoryBox.read("page-template"))
        assertEquals(0x02.toByte(), validV2[0])

        // Streamed 70 MiB zero decompression bomb (compresses to ~70 KiB on disk).
        val zeroBomb = deflateV2 { data ->
            val zeros = ByteArray(8 * 1024)
            repeat(9_000) { data.write(zeros) } // 72 MiB > 64 MiB cap
        }

        // Streamed 70 MiB valid-structure decompression bomb (70,000 lines x 1,024 'A's = ~71.7 MiB).
        val validLineBomb = deflateV2 { data ->
            val lineCount = 70_000
            val repeated = ByteArray(1_024) { 'A'.code.toByte() }
            data.writeLong(5_000L)
            data.writeInt(0)
            data.writeInt(0)
            data.writeInt(4)
            data.write("bomb".encodeToByteArray())
            data.writeInt(lineCount)
            repeat(lineCount) {
                data.writeInt(repeated.size)
                data.write(repeated)
            }
        }

        val badCases: List<Pair<String, ByteArray>> = listOf(
            "empty-payload" to ByteArray(0),
            "unknown-magic" to byteArrayOf(0x03, 0x78, 0x9C.toByte(), 0x03, 0x00, 0x00, 0x00, 0x00, 0x01),
            "header-only" to byteArrayOf(0x02),
            "corrupt-deflate" to byteArrayOf(0x02, 0x78, 0x9C.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x00, 0x00),
            "truncated-trailer" to validV2.copyOf(validV2.size - 4),
            "truncated-mid-stream" to validV2.copyOf(maxOf(2, validV2.size / 2)),
            "trailing-compressed-byte" to (validV2 + byteArrayOf(0x42)),
            "trailing-decompressed-byte" to deflateV2 { data ->
                data.writeLong(1L)
                data.writeInt(0)
                data.writeInt(0)
                data.writeInt(1)
                data.writeByte('T'.code)
                data.writeInt(1)
                data.writeInt(2)
                data.write("hi".encodeToByteArray())
                data.writeByte(0x7F) // unexpected trailing byte
            },
            "negative-title-len" to deflateV2 { data ->
                data.writeLong(1L)
                data.writeInt(0)
                data.writeInt(0)
                data.writeInt(-1)
            },
            "huge-title-len" to deflateV2 { data ->
                data.writeLong(1L)
                data.writeInt(0)
                data.writeInt(0)
                data.writeInt(100_000_000)
            },
            "negative-line-count" to deflateV2 { data ->
                data.writeLong(1L)
                data.writeInt(0)
                data.writeInt(0)
                data.writeInt(0)
                data.writeInt(-5)
            },
            "huge-line-count-max-int" to deflateV2 { data ->
                data.writeLong(1L)
                data.writeInt(0)
                data.writeInt(0)
                data.writeInt(0)
                data.writeInt(Int.MAX_VALUE)
            },
            "huge-line-count-500m" to deflateV2 { data ->
                data.writeLong(1L)
                data.writeInt(0)
                data.writeInt(0)
                data.writeInt(0)
                data.writeInt(500_000_000)
            },
            "negative-line-len" to deflateV2 { data ->
                data.writeLong(1L)
                data.writeInt(0)
                data.writeInt(0)
                data.writeInt(0)
                data.writeInt(1)
                data.writeInt(-1)
            },
            "huge-line-len-50m-truncated" to deflateV2 { data ->
                data.writeLong(1L)
                data.writeInt(0)
                data.writeInt(0)
                data.writeInt(0)
                data.writeInt(1)
                data.writeInt(50_000_000)
                data.write("short".encodeToByteArray())
            },
            "truncated-line-body" to deflateV2 { data ->
                data.writeLong(1L)
                data.writeInt(0)
                data.writeInt(0)
                data.writeInt(0)
                data.writeInt(1)
                data.writeInt(100)
                data.write("only-10-by".encodeToByteArray())
            },
            "decompression-bomb-zeros" to zeroBomb,
            "decompression-bomb-valid-lines" to validLineBomb,
        )

        var mtimeBump = 2_000L
        for ((caseName, payload) in badCases) {
            val id = "bad-$caseName"
            // Pre-warm committedPages[id] so we prove corruption also cleans up the warm cache entry.
            vault.save(id, "Prewarm $caseName", ReadingPage(listOf("prewarm"), 0), 10L)
            assertTrue("Expected $id in warm cache before corruption", hasCommittedPage(vault, id))

            rawHistoryBox.write("page-$id", payload)
            val file = File(temp.root, "page-$id")
            file.setLastModified(file.lastModified() + mtimeBump)
            mtimeBump += 2_000L

            assertNull("Expected corrupt/malicious case '$caseName' to return null", vault.page(id))
            assertFalse(
                "Expected committedPages[$id] to be evicted after failed decode of '$caseName'",
                hasCommittedPage(vault, id),
            )
            // Fresh cold vault must also return null cleanly.
            assertNull("Cold vault must reject '$caseName'", newVault(keys = keys, files = files).page(id))
        }

        // Healthy sibling page remains completely readable.
        val healthy = requireNotNull(vault.page("healthy"))
        assertEquals("Healthy Shell", healthy.title)
        assertEquals(listOf("ok-1", "ok-2"), healthy.page.lines)
    }
}
