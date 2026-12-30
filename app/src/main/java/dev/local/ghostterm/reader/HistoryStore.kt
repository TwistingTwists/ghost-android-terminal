package dev.local.ghostterm.reader

import androidx.compose.runtime.staticCompositionLocalOf
import dev.local.ghostterm.core.ReadingPage

internal data class SavedPage(val id: String, val title: String, val time: Long, val page: ReadingPage)

internal data class PageSummary(val id: String, val title: String, val time: Long)

/** Reader controls. Only the store may commit or reset persisted policy. */
internal interface ReaderPrivacy {
    enum class Mode { Public, MakingPrivate, Private, EnablingSave }
    data class Status(val mode: Mode, val failed: Boolean = false) {
        val changing get() = mode == Mode.MakingPrivate || mode == Mode.EnablingSave
        val canSave get() = mode == Mode.Public
    }

    operator fun get(id: String): Status
    fun observe(id: String): kotlinx.coroutines.flow.Flow<Status>
    fun toggle(id: String)
}

internal interface HistoryStore {
    val privacy: ReaderPrivacy
    fun begin(id: String)
    fun isPrivate(id: String): Boolean
    fun privateMode(id: String, enabled: Boolean)
    /** Queue the latest anchor. Superseded or private checkpoints need no completion. */
    fun checkpoint(saved: SavedPage, report: (Boolean) -> Unit = {})
}

internal val LocalHistoryStore = staticCompositionLocalOf<HistoryStore> { error("History store missing") }
