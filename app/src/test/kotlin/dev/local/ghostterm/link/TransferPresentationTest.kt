package dev.local.ghostterm.link

import dev.local.ghostterm.ui.link.conciseFileName
import dev.local.ghostterm.ui.link.transferPresentation
import dev.local.ghostterm.ui.link.transferProgressLabel
import dev.local.ghostterm.ui.link.transferSize
import dev.local.ghostterm.ui.notices.NoticeTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferPresentationTest {
    private fun offer(
        name: String = "notes.txt",
        size: Long = 1024L,
        sending: Boolean = true,
    ) = FileOffer("""{"name":"$name","size":$size,"hash":"${"a".repeat(64)}"}""", sending)

    @Test
    fun humanSizesAndProgressAreBoundedAndReadable() {
        assertEquals("0 B", transferSize(0L))
        assertEquals("1023 B", transferSize(1023L))
        assertEquals("1.0 KiB", transferSize(1024L))
        assertEquals("1.5 KiB", transferSize(1536L))
        assertEquals("1.5 MiB", transferSize(1572864L))
        assertEquals("0 B", transferSize(-1L))

        assertEquals("512.0 KiB of 1.0 MiB · 50%", transferProgressLabel(524288L, 1048576L))
        assertEquals("1.0 MiB of 1.0 MiB · 100%", transferProgressLabel(2097152L, 1048576L))
    }

    @Test
    fun zeroTotalProgressFallsBackToCopiedSize() {
        assertEquals("0 B", transferProgressLabel(0L, 0L))
        assertEquals("2.0 KiB", transferProgressLabel(2048L, 0L))
    }

    @Test
    fun conciseNamesKeepBothEndsAndExtensionWithinLimit() {
        val short = "report.pdf"
        assertEquals(short, conciseFileName(short))

        val long = "quarterly-build-artifact-2026-12-20-final.tar.gz"
        val concise = conciseFileName(long, maxChars = 28)
        assertTrue(concise.length <= 28)
        assertTrue(concise.startsWith("quarterly"))
        assertTrue(concise.endsWith(".tar.gz"))
        assertTrue(concise.contains('…'))

        val noExtension = "a".repeat(80)
        val shortened = conciseFileName(noExtension, maxChars = 20)
        assertEquals(20, shortened.length)
        assertTrue(shortened.contains('…'))
    }

    @Test
    fun copyingUsesHumanProgressFileNameAndPauseTone() {
        val file = offer(name = "quarterly-build-artifact-2026-12-20-final.tar.gz", size = 2L * 1024L * 1024L)
        val presentation = transferPresentation(
            TransferState.Copying(item = file, bytes = 1024L * 1024L, attemptId = 7L),
        )
        assertEquals("Sending…", presentation.status)
        assertEquals("Sending", presentation.badge)
        assertEquals(conciseFileName(file.name), presentation.fileName)
        assertEquals("2.0 MiB", presentation.size)
        assertEquals(0.5f, presentation.progress)
        assertEquals("1.0 MiB of 2.0 MiB · 50%", presentation.progressText)
        assertEquals(NoticeTone.Progress, presentation.tone)
        assertFalse(presentation.detail.orEmpty().contains("bytes"))
        assertFalse(presentation.detail.orEmpty().contains("files/<"))
    }

    @Test
    fun restingAndFailureStatesSharePresentationAcrossSurfaces() {
        val file = offer(name = "backup.bin", size = 1536L, sending = false)
        val offered = transferPresentation(TransferState.Offered(file))
        assertEquals("Receive this file?", offered.status)
        assertEquals("Incoming file", offered.badge)
        assertEquals("1.5 KiB", offered.size)
        assertEquals(NoticeTone.Info, offered.tone)

        val paused = transferPresentation(TransferState.Paused(file))
        assertEquals("Paused", paused.badge)
        assertEquals(NoticeTone.Warning, paused.tone)

        val verified = transferPresentation(TransferState.Verified(file))
        assertEquals("Ready to save", verified.badge)
        assertEquals(NoticeTone.Success, verified.tone)

        val failed = transferPresentation(
            TransferState.Failed("Interrupted. Check the host and retry.", TransferState.Paused(file)),
        )
        assertEquals("Interrupted. Check the host and retry.", failed.status)
        assertEquals("Transfer failed", failed.badge)
        assertEquals("backup.bin", failed.fileName)
        assertEquals("1.5 KiB", failed.size)
        assertEquals(NoticeTone.Error, failed.tone)

        val checkFailed = transferPresentation(
            TransferState.Failed("Interrupted. Check the host and retry.", TransferState.Idle(), fromCheck = true),
        )
        assertNull(checkFailed.fileName)
        assertNull(checkFailed.detail)
    }

    @Test
    fun pendingSendOfferKeepsExplicitConfirmationCopy() {
        val file = offer(name = "draft (1).pdf", size = 50L, sending = true)
        assertEquals("draft (1).pdf", file.name)
        val presentation = transferPresentation(TransferState.Offered(file))
        assertEquals("Send to the host inbox?", presentation.status)
        assertEquals("Ready to send", presentation.badge)
        assertEquals("50 B", presentation.size)
    }
}
