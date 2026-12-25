package dev.local.ghostterm.reader

import androidx.compose.runtime.staticCompositionLocalOf
import dev.local.ghostterm.core.ReadingPage

internal data class SavedPage(val id: String, val title: String, val time: Long, val page: ReadingPage)

internal data class PageSummary(val id: String, val title: String, val time: Long)

/** Reader controls. Only the store may commit or reset persisted policy. */
internal interface ReaderPrivacy {
    operator fun get(id: String): HistoryPrivacy.Status
    fun observe(id: String): kotlinx.coroutines.flow.Flow<HistoryPrivacy.Status>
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
