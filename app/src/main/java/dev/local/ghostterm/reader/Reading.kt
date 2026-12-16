package dev.local.ghostterm.reader

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.ReadingPage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter

internal class ReaderState(val page: ReadingPage, val list: LazyListState) {
    fun updateAnchor() = page.anchor(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
}

internal val ReaderStateKey = SemanticsPropertyKey<ReaderState>("ReaderState")

/** Saved scrollback is text. Live Reader retains a painted terminal frame. */
internal object ReaderSource {
    data class SavedHistory(
        val saved: SavedPage,
        val status: String,
        val store: HistoryStore,
        val refresh: (() -> Unit)? = null,
        val sessions: (() -> Unit)? = null,
        val onRead: () -> Unit = {},
        val newOutput: Boolean = false,
    )
}

@Composable
internal fun Reader(
    source: ReaderSource.SavedHistory,
    font: Float,
    back: () -> Unit,
    backEnabled: Boolean = true,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(source) { keyboard?.hide() }
    BackHandler(enabled = backEnabled, onBack = back)
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = back) {
                    Text("‹ Back")
                }
                Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                    Text(source.saved.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                    Text(
                        source.status,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                source.sessions?.let { open ->
                    TextButton(onClick = open) { Text("Sessions") }
                }
            }
            HorizontalDivider()
            SavedHistoryBody(source, font)
        }
    }
}

@Composable
private fun ColumnScope.SavedHistoryBody(source: ReaderSource.SavedHistory, font: Float) {
    val saved = source.saved
    val page = saved.page
    val store = source.store
    val touched by rememberUpdatedState(source.onRead)
    val list = key(page) { rememberLazyListState(page.row, page.offset) }
    val reader = remember(page, list) { ReaderState(page, list) }
    val policy = store.privacy
    val status by key(store, saved.id) {
        remember { policy.observe(saved.id) }.collectAsStateWithLifecycle(policy[saved.id])
    }
    val failed = remember(store, page) { MutableStateFlow(false) }
    val saveFailed by failed.collectAsStateWithLifecycle()
    fun checkpoint() {
        reader.updateAnchor()
        if (status.canSave) store.checkpoint(saved) { success -> failed.value = !success }
    }
    LaunchedEffect(store, page) { store.begin(saved.id) }
    LaunchedEffect(store, page, status.mode) {
        if (status.canSave) snapshotFlow { list.isScrollInProgress }.filter { !it }.collect { checkpoint() }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { checkpoint() }
    DisposableEffect(store, page) { onDispose { checkpoint() } }
    SelectionContainer(Modifier.weight(1f).fillMaxWidth().pointerInput(page) {
        awaitPointerEventScope {
            while (true) if (awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed }) touched()
        }
    }) {
        LazyColumn(
            state = reader.list,
            modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp).semantics { this[ReaderStateKey] = reader },
        ) {
            items(page.lines.size) { index ->
                Text(page.lines[index].ifEmpty { " " }, fontFamily = FontFamily.Monospace,
                    fontSize = font.sp, lineHeight = (font * 1.35f).sp,
                    color = MaterialTheme.colorScheme.onSurface)
            }
        }
    }
    HorizontalDivider()
    if (status.failed || saveFailed) Text("Couldn’t save this copy", color = MaterialTheme.colorScheme.error)
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(enabled = !status.changing, onClick = {
            reader.updateAnchor()
            failed.value = false
            policy.toggle(saved.id)
        }) {
            Text(when (status.mode) {
                HistoryPrivacy.Mode.Public -> "Make private"
                HistoryPrivacy.Mode.Private -> "Private · save?"
                HistoryPrivacy.Mode.MakingPrivate -> "Making private…"
                HistoryPrivacy.Mode.EnablingSave -> "Enabling save…"
            })
        }
        Spacer(Modifier.weight(1f))
        val refresh = source.refresh
        if (refresh != null && source.newOutput) {
            FilledTonalButton(enabled = !status.changing, onClick = refresh) { Text("New output ↓") }
        } else if (refresh != null) {
            TextButton(enabled = !status.changing, onClick = refresh) { Text("Refresh from server") }
        }
    }
}
