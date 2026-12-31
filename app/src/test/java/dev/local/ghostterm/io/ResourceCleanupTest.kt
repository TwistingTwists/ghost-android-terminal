package dev.local.ghostterm.io

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResourceCleanupTest {
    @Test fun cancellationWaitsForAnAdmittedReleaseAndDisposalCanFollowCancellation() {
        val pending = ArrayDeque<Runnable>()
        val io = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                pending.addLast(block)
            }
        }
        val parent = Job()
        val scope = CoroutineScope(parent + Dispatchers.Unconfined)
        var released = 0
        scope.releaseOn(io) { released++ }
        parent.cancel()
        assertFalse(parent.isCompleted)
        assertEquals(0, released)
        pending.removeFirst().run()
        assertTrue(parent.isCompleted)
        assertEquals(1, released)

        // ViewModel.onCleared can run after viewModelScope has already been cancelled.
        scope.releaseOn(io) { released++ }
        assertEquals(1, released)
        pending.removeFirst().run()
        assertEquals(2, released)
        assertTrue(pending.isEmpty())
    }
}
