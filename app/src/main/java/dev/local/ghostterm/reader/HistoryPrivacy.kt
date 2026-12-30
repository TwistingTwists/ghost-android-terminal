package dev.local.ghostterm.reader

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Store-owned policy shared by every reader of an ID. A privacy operation never owns a page.
 * Public -> MakingPrivate -> Private -> EnablingSave -> Public. On failure, restore the prior
 * policy and expose the error. Only a mounted reader observes success and submits its own anchor.
 */
internal class HistoryPrivacy(
    private val owner: Any,
    io: CoroutineDispatcher,
    private val persist: (String, Boolean) -> Unit,
) : ReaderPrivacy {
    private val scope = CoroutineScope(SupervisorJob() + io)
    private val states = MutableStateFlow<Map<String, ReaderPrivacy.Status>>(emptyMap())
    private val public = ReaderPrivacy.Status(ReaderPrivacy.Mode.Public)

    override operator fun get(id: String) = states.value[id] ?: public
    override fun observe(id: String) = states.map { it[id] ?: public }.distinctUntilChanged()

    override fun toggle(id: String) {
        val before = this[id]
        if (before.changing) return
        val pending = ReaderPrivacy.Status(
            if (before.canSave) ReaderPrivacy.Mode.MakingPrivate else ReaderPrivacy.Mode.EnablingSave,
        )
        states.update { if ((it[id] ?: public) == before) it + (id to pending) else it }
        if (this[id] !== pending) return
        scope.launch {
            synchronized(owner) {
                // A direct policy change, deletion or reset supersedes this request.
                if (get(id) !== pending) return@synchronized
                try {
                    persist(id, before.canSave)
                } catch (_: Exception) {
                    set(id, before.copy(failed = true))
                }
            }
        }
    }

    fun committed(id: String, privateMode: Boolean) =
        set(id, if (privateMode) ReaderPrivacy.Status(ReaderPrivacy.Mode.Private) else public)

    fun cancelPending(id: String) {
        when (get(id).mode) {
            ReaderPrivacy.Mode.EnablingSave -> committed(id, true)
            ReaderPrivacy.Mode.MakingPrivate -> committed(id, false)
            else -> Unit
        }
    }

    fun reset() { states.value = emptyMap() }

    private fun set(id: String, status: ReaderPrivacy.Status) {
        states.update { if (status == public) it - id else it + (id to status) }
    }
}
