package dev.local.ghostterm.reader

import dev.local.ghostterm.core.ReadingPage
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * One queue per store. A pending checkpoint owns its anchor and shares immutable lines.
 *
 * Idle --submit--> Pending --take under store lock--> Writing --finish--> Idle
 *                    |   ^
 *                    +---+ replace the same ID until the worker takes it
 *                    +---discard / clear---> Idle
 *
 * Submitting never waits for encrypted IO. The writer takes the store lock before claiming a
 * record, so a delete or privacy change can discard even a worker already waiting for the lock.
 * While writing, new submissions queue the next anchor. Only the store can commit to disk.
 */
internal class HistoryCheckpoints(
    private val owner: Any,
    io: CoroutineDispatcher,
    private val write: (SavedPage) -> Unit,
) {
    private class Pending(val saved: SavedPage, val report: (Boolean) -> Unit)
    private val scope = CoroutineScope(SupervisorJob() + io.limitedParallelism(1))
    private val pending = mutableMapOf<String, Pending>()

    fun submit(saved: SavedPage, report: (Boolean) -> Unit) {
        val id = saved.id
        val page = saved.page
        val snapshot = ReadingPage(page.lines, page.row).apply { anchor(page.row, page.offset) }
        val next = Pending(saved.copy(page = snapshot), report)
        if (synchronized(pending) { pending.put(id, next) } != null) return
        scope.launch {
            val (record, success) = synchronized(owner) {
                val record = synchronized(pending) { pending.remove(id) } ?: return@launch
                record to runCatching { write(record.saved) }.isSuccess
            }
            record.report(success)
        }
    }

    /** The store invalidates under its own lock, in the same critical section as deletion. */
    fun discard(id: String) {
        synchronized(pending) { pending.remove(id) }
    }

    fun clear(): Set<String> = synchronized(pending) {
        pending.keys.toSet().also { pending.clear() }
    }
}
