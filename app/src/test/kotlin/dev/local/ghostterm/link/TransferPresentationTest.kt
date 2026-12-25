package dev.local.ghostterm.link

import dev.local.ghostterm.ui.link.conciseFileName
import dev.local.ghostterm.ui.link.transferPresentation
import dev.local.ghostterm.ui.link.transferProgressLabel
import dev.local.ghostterm.ui.link.transferSize
import dev.local.ghostterm.ui.notices.NoticeTone
import java.util.Locale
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
        val incoming = offer(name = "backup.bin", size = 1536L, sending = false)
        val outgoing = offer(name = "upload.bin", size = 1536L, sending = true)
        val offered = transferPresentation(TransferState.Offered(outgoing))
        assertEquals("Send to the host inbox?", offered.status)
        assertEquals("Ready to send", offered.badge)
        assertEquals("1.5 KiB", offered.size)
        assertEquals(NoticeTone.Info, offered.tone)

        val paused = transferPresentation(TransferState.Paused(incoming))
        assertEquals("Paused", paused.badge)
        assertEquals(NoticeTone.Warning, paused.tone)

        val verified = transferPresentation(TransferState.Verified(incoming))
        assertEquals("Ready to save", verified.badge)
        assertEquals(NoticeTone.Success, verified.tone)

        val failed = transferPresentation(
            TransferState.Failed("Interrupted. Check the host and retry.", TransferState.Paused(incoming)),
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
    fun batchProgressFormatsReceivingAndSavingBadgesCleanly() {
        val file = offer(name = "photo.jpg", size = 2048L, sending = false)
        val copyingBatch = transferPresentation(
            TransferState.Copying(file, bytes = 1024L, attemptId = 2L, batch = BatchProgress(2, 3)),
        )
        assertEquals("Receiving 2/3", copyingBatch.badge)
        assertEquals("Receiving 2/3…", copyingBatch.status)

        val exportingBatch = transferPresentation(
            TransferState.Exporting(file, batch = BatchProgress(2, 3)),
        )
        assertEquals("Saving 2/3", exportingBatch.badge)
        assertEquals("Saving 2/3…", exportingBatch.status)

        val singleExporting = transferPresentation(TransferState.Exporting(file))
        assertEquals("Saving", singleExporting.badge)
        assertEquals("Saving on phone…", singleExporting.status)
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

    @Test
    fun transferSizeMatchesLocaleUsStringFormatAcrossBoundariesAndSampledRanges() {
        fun reference(bytes: Long): String {
            val value = bytes.coerceAtLeast(0L)
            return when {
                value < 1024L -> "$value B"
                value < 1024L * 1024L -> String.format(Locale.US, "%.1f KiB", value / 1024.0)
                else -> String.format(Locale.US, "%.1f MiB", value / (1024.0 * 1024.0))
            }
        }

        // Negative values clamp to 0 B.
        assertEquals("0 B", transferSize(Long.MIN_VALUE))
        assertEquals("0 B", transferSize(-1024L))

        // Exhaustive check around B -> KiB boundary (including exact .25/.75 half-up ties).
        for (v in 0L..4096L) {
            assertEquals("Mismatch at $v", reference(v), transferSize(v))
        }

        // Exhaustive check around KiB -> MiB boundary (including 1048575 -> "1024.0 KiB").
        val mib = 1024L * 1024L
        for (v in (mib - 2048L)..(mib + 2048L)) {
            assertEquals("Mismatch at $v", reference(v), transferSize(v))
        }

        // Sampled values across 0..256 MiB including exact MiB ties (0.25, 0.75, etc.).
        val maxTransfer = 256L * mib
        var v = mib
        while (v <= maxTransfer) {
            for (delta in listOf(0L, 1L, 52428L, 52429L, 262144L, 524288L, 786432L, 996147L, 996148L, mib - 1L)) {
                val sample = v + delta
                assertEquals("Mismatch at $sample", reference(sample), transferSize(sample))
            }
            v += 7L * mib + 131_072L
        }
        assertEquals("256.0 MiB", transferSize(maxTransfer))

        // Large values must not overflow Long arithmetic.
        assertEquals(reference(Long.MAX_VALUE), transferSize(Long.MAX_VALUE))
    }
}
