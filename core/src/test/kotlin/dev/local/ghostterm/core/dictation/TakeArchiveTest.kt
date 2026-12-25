package dev.local.ghostterm.core.dictation

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class TakeArchiveTest {
    @Test
    fun openWriteCloseHappyPath() {
        val sink = RecordingSink()
        var opens = 0
        val archive = TakeArchive { rate ->
            opens++
            assertEquals(16_000, rate)
            sink
        }

        assertEquals(TakeArchiveState.Unopened, archive.state)
        assertNull(archive.capture)

        archive.write(shortArrayOf(1, 2), 16_000)
        assertTrue(archive.state is TakeArchiveState.Open)
        assertSame(sink, (archive.state as TakeArchiveState.Open).sink)
        assertNull(archive.capture)

        archive.write(shortArrayOf(3, 4, 5), 16_000)
        assertEquals(1, opens)
        assertEquals(5, sink.samples)

        val capture = archive.close()
        assertEquals(AudioCapture("take.pcm", 16_000, 5L), capture)
        assertEquals(TakeArchiveState.Closed(capture), archive.state)
        assertEquals(capture, archive.capture)
        assertEquals(1, sink.closes)
    }

    @Test
    fun openFailureTransitionsToFailedAndNeverReopens() {
        var opens = 0
        val archive = TakeArchive { _ ->
            opens++
            throw IOException("Disk full.")
        }

        archive.write(shortArrayOf(1), 16_000)
        assertEquals(TakeArchiveState.Failed, archive.state)
        assertEquals(1, opens)

        archive.write(shortArrayOf(2), 16_000)
        assertEquals(TakeArchiveState.Failed, archive.state)
        assertEquals(1, opens)

        assertNull(archive.close())
        assertEquals(TakeArchiveState.Closed(null), archive.state)
        assertNull(archive.capture)
    }

    @Test
    fun midTakeWriteFailureClosesOnceAndNeverReopens() {
        val sink = RecordingSink(failOnWriteNumber = 2)
        var opens = 0
        val archive = TakeArchive { _ ->
            opens++
            sink
        }

        archive.write(shortArrayOf(1), 16_000)
        archive.write(shortArrayOf(2), 16_000)
        assertEquals(TakeArchiveState.Failed, archive.state)
        assertEquals(1, opens)
        assertEquals(1, sink.closes)

        archive.write(shortArrayOf(3), 16_000)
        assertEquals(TakeArchiveState.Failed, archive.state)
        assertEquals(1, opens)
        assertEquals(2, sink.writeAttempts)
        assertEquals(1, sink.closes)

        assertNull(archive.close())
        assertEquals(TakeArchiveState.Closed(null), archive.state)
        assertEquals(1, sink.closes)
    }

    @Test
    fun closeIsIdempotentAcrossAllStates() {
        val unopened = TakeArchive { RecordingSink() }
        assertNull(unopened.close())
        assertNull(unopened.close())
        assertEquals(TakeArchiveState.Closed(null), unopened.state)

        val sink = RecordingSink()
        val opened = TakeArchive { sink }
        opened.write(shortArrayOf(7, 8), 16_000)
        val first = opened.close()
        val second = opened.close()
        assertEquals(first, second)
        assertEquals(AudioCapture("take.pcm", 16_000, 2L), first)
        assertEquals(1, sink.closes)
    }

    @Test
    fun writeAfterClosedIsIgnored() {
        var opens = 0
        val sink = RecordingSink()
        val archive = TakeArchive {
            opens++
            sink
        }

        assertNull(archive.close())
        archive.write(shortArrayOf(1, 2), 16_000)
        assertEquals(0, opens)
        assertEquals(TakeArchiveState.Closed(null), archive.state)

        val opened = TakeArchive {
            opens++
            sink
        }
        opened.write(shortArrayOf(1), 16_000)
        val capture = opened.close()
        opened.write(shortArrayOf(2, 3), 16_000)
        assertEquals(1, opens)
        assertEquals(1, sink.writeAttempts)
        assertEquals(capture, opened.capture)
    }

    @Test
    fun cancellationExceptionOnFirstOrLaterWriteKeepsSinkOpenForClose() {
        val firstSink = RecordingSink(cancelOnWriteNumber = 1)
        val firstArchive = TakeArchive { firstSink }
        try {
            firstArchive.write(shortArrayOf(1), 16_000)
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected.
        }
        assertTrue(firstArchive.state is TakeArchiveState.Open)
        assertEquals(0, firstSink.closes)
        val firstCapture = firstArchive.close()
        assertEquals(1, firstSink.closes)
        assertEquals(TakeArchiveState.Closed(firstCapture), firstArchive.state)

        val secondSink = RecordingSink(cancelOnWriteNumber = 2)
        val secondArchive = TakeArchive { secondSink }
        secondArchive.write(shortArrayOf(1, 2), 16_000)
        try {
            secondArchive.write(shortArrayOf(3), 16_000)
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected.
        }
        assertTrue(secondArchive.state is TakeArchiveState.Open)
        assertEquals(0, secondSink.closes)
        val secondCapture = secondArchive.close()
        assertEquals(1, secondSink.closes)
        assertEquals(AudioCapture("take.pcm", 16_000, 2L), secondCapture)
    }

    @Test
    fun cancellationExceptionOnOpenLeavesUnopenedAndCloseFailureReturnsNull() {
        val cancelledOpen = TakeArchive { throw CancellationException("Cancelled open.") }
        try {
            cancelledOpen.write(shortArrayOf(1), 16_000)
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected.
        }
        assertEquals(TakeArchiveState.Unopened, cancelledOpen.state)

        val failingClose = TakeArchive {
            object : AudioSink {
                override fun write(pcm: ShortArray) = Unit
                override fun close(): AudioCapture = throw IOException("Close failed.")
            }
        }
        failingClose.write(shortArrayOf(1), 16_000)
        assertNull(failingClose.close())
        assertEquals(TakeArchiveState.Closed(null), failingClose.state)
    }

    private class RecordingSink(
        private val failOnWriteNumber: Int = -1,
        private val cancelOnWriteNumber: Int = -1,
    ) : AudioSink {
        var writeAttempts = 0
        var samples = 0
        var closes = 0

        override fun write(pcm: ShortArray) {
            writeAttempts++
            if (writeAttempts == cancelOnWriteNumber) throw CancellationException("Cancelled write.")
            if (writeAttempts == failOnWriteNumber) throw IOException("Write failed.")
            samples += pcm.size
        }

        override fun close(): AudioCapture {
            closes++
            return AudioCapture("take.pcm", 16_000, samples.toLong())
        }
    }
}
