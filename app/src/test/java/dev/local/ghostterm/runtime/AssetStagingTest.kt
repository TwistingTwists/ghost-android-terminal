package dev.local.ghostterm.runtime

import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Verifies APK-stamped asset staging: warm restarts skip re-extraction while APK upgrades, missing
 * files, lost execute bits, null stamps, and partial extractions recover cleanly.
 */
class AssetStagingTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun warmRestartSkipsExtractionWhenApkStampMatches() {
        val dir = temporary.newFolder("files")
        val payloads = mutableMapOf("oxmgr-bin" to "binary-v1".toByteArray(), "skill.md" to "# v1".toByteArray())
        val opens = AtomicInteger(0)

        fun staging(stamp: String?) = AssetStaging(
            targetDir = dir,
            openAsset = { name ->
                opens.incrementAndGet()
                ByteArrayInputStream(payloads.getValue(name))
            },
            apkStamp = { stamp },
        )

        val first = staging("87:1000")
        val bin1 = first.file("oxmgr-bin", executable = true)
        val doc1 = first.file("skill.md", executable = false)
        assertEquals("binary-v1", bin1.readText())
        assertTrue(bin1.canExecute())
        assertEquals("# v1", doc1.readText())
        assertEquals(2, opens.get())

        // Warm restart with same APK versionCode + lastUpdateTime: zero asset opens.
        val warm = staging("87:1000")
        assertEquals("binary-v1", warm.file("oxmgr-bin", executable = true).readText())
        assertEquals("# v1", warm.file("skill.md", executable = false).readText())
        assertEquals(2, opens.get())
    }

    @Test
    fun apkVersionOrTimestampUpgradeReExtractsAssets() {
        val dir = temporary.newFolder("files")
        val payloads = mutableMapOf("oxmgr-bin" to "v1".toByteArray(), "setup.sh" to "setup-v1".toByteArray())
        val opens = AtomicInteger(0)

        fun staging(stamp: String?) = AssetStaging(
            targetDir = dir,
            openAsset = { name ->
                opens.incrementAndGet()
                ByteArrayInputStream(payloads.getValue(name))
            },
            apkStamp = { stamp },
        )

        staging("87:1000").file("oxmgr-bin", executable = true)
        staging("87:1000").file("setup.sh", executable = true)
        assertEquals(2, opens.get())

        // Upgrade APK (new versionCode): LoginShell extracts oxmgr-bin first, then SetupTools later
        // extracts setup.sh — per-asset stamps ensure setup.sh is NOT skipped!
        payloads["oxmgr-bin"] = "v2".toByteArray()
        payloads["setup.sh"] = "setup-v2".toByteArray()
        val upgraded = staging("88:2000")
        assertEquals("v2", upgraded.file("oxmgr-bin", executable = true).readText())
        assertEquals(3, opens.get())
        assertEquals("setup-v2", upgraded.file("setup.sh", executable = true).readText())
        assertEquals(4, opens.get())

        // Same versionCode with new lastUpdateTime (e.g. local debug reinstall) also re-extracts.
        payloads["oxmgr-bin"] = "v2-reinstall".toByteArray()
        assertEquals("v2-reinstall", staging("88:3000").file("oxmgr-bin", executable = true).readText())
        assertEquals(5, opens.get())
    }

    @Test
    fun recoversFromMissingFileLostExecBitAndNullStamp() {
        val dir = temporary.newFolder("files")
        val opens = AtomicInteger(0)

        fun staging(stamp: String?) = AssetStaging(
            targetDir = dir,
            openAsset = {
                opens.incrementAndGet()
                ByteArrayInputStream("payload".toByteArray())
            },
            apkStamp = { stamp },
        )

        val bin = staging("87:1000").file("tool", executable = true)
        assertEquals(1, opens.get())

        // Deleted target file while stamp remains: re-extracts.
        assertTrue(bin.delete())
        val restored = staging("87:1000").file("tool", executable = true)
        assertTrue(restored.isFile && restored.canExecute())
        assertEquals(2, opens.get())

        // Lost executable bit: re-extracts and restores +x.
        assertTrue(restored.setExecutable(false, false))
        val reExec = staging("87:1000").file("tool", executable = true)
        assertTrue(reExec.canExecute())
        assertEquals(3, opens.get())

        // Null APK stamp (PackageManager unavailable): always extracts safely.
        staging(null).file("tool", executable = true)
        staging(null).file("tool", executable = true)
        assertEquals(5, opens.get())
    }

    @Test
    fun fileOncePreservesUserEditsAcrossUpgradesAndHandlesConcurrency() {
        val dir = temporary.newFolder("files")
        val dotfiles = File(dir, "dotfiles").apply { mkdirs() }
        val target = File(dotfiles, "ghost-shell.zsh")
        val opens = AtomicInteger(0)

        val staging = AssetStaging(
            targetDir = dir,
            openAsset = {
                opens.incrementAndGet()
                ByteArrayInputStream("# default\n".toByteArray())
            },
            apkStamp = { "87:1000" },
        )
        staging.fileOnce("ghost-shell.zsh", target)
        assertEquals("# default\n", target.readText())
        target.writeText("# user edit\n")
        staging.fileOnce("ghost-shell.zsh", target)
        assertEquals("# user edit\n", target.readText())
        assertEquals(1, opens.get())

        // Concurrent calls to file() must stay atomic and valid.
        val pool = Executors.newFixedThreadPool(4)
        val latch = CountDownLatch(1)
        try {
            val futures = (0 until 8).map {
                pool.submit<String> {
                    latch.await()
                    staging.file("concurrent-asset", executable = true).readText()
                }
            }
            latch.countDown()
            for (future in futures) assertEquals("# default\n", future.get())
        } finally {
            pool.shutdownNow()
        }
    }
}
