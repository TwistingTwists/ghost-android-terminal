package dev.local.ghostterm.reader

import androidx.compose.runtime.staticCompositionLocalOf
import dev.local.ghostterm.core.ReadingPage

internal data class SavedPage(val id: String, val title: String, val time: Long, val page: ReadingPage)

internal interface HistoryStore {
    fun begin(id: String)
    fun isPrivate(id: String): Boolean
    fun privateMode(id: String, enabled: Boolean)
    fun save(id: String, title: String, page: ReadingPage, captured: Long)
}

internal val LocalHistoryStore = staticCompositionLocalOf<HistoryStore> { error("History store missing") }
