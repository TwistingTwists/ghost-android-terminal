package dev.local.ghostterm.reader

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import dev.local.ghostterm.ui.input.terminalIo
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal class ReaderState(val page: ReadingPage, val list: LazyListState) {
    fun updateAnchor() = page.anchor(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
}

internal val ReaderStateKey = SemanticsPropertyKey<ReaderState>("ReaderState")

internal val writes = CoroutineScope(SupervisorJob() + terminalIo.limitedParallelism(1))

@Composable
internal fun Reading(
    saved: SavedPage, font: Float, status: String,
    back: () -> Unit, refresh: (() -> Unit)?, sessions: (() -> Unit)? = null, onRead: () -> Unit = {}, newOutput: Boolean = false,
    store: HistoryStore = LocalHistoryStore.current,
) {
    val page = saved.page
    val keyboard = LocalSoftwareKeyboardController.current
    val touched by rememberUpdatedState(onRead)
    val list = rememberLazyListState(page.row, page.offset)
    val reader = remember(page, list) { ReaderState(page, list) }
    var privateMode by remember(saved.id) { mutableStateOf(store.isPrivate(saved.id)) }
    val failed = remember(saved.id) { MutableStateFlow(false) }
    val saveFailed by failed.collectAsStateWithLifecycle()
    fun checkpoint() {
        if (privateMode) return
        reader.updateAnchor()
        writes.launch {
            failed.value = runCatching { store.save(saved.id, saved.title, page, saved.time) }.isFailure
        }
    }
    LaunchedEffect(page) {
        keyboard?.hide()
        store.begin(saved.id)
        snapshotFlow { list.isScrollInProgress }.filter { !it }.collect { checkpoint() }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { checkpoint() }
    DisposableEffect(page) { onDispose { checkpoint() } }
    BackHandler(onBack = back)
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = back) { Text("‹ Back") }
            Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                Text(saved.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                Text(status, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
            }
            if (sessions != null) TextButton(onClick = sessions) { Text("Sessions") }
        }
        HorizontalDivider()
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
        if (saveFailed) Text("Couldn’t save this copy", color = MaterialTheme.colorScheme.error)
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = {
                runCatching { store.privateMode(saved.id, !privateMode) }
                    .onSuccess {
                        privateMode = !privateMode
                        failed.value = false
                        if (!privateMode) checkpoint()
                    }
                    .onFailure { failed.value = true }
            }) { Text(if (privateMode) "Private · save?" else "Make private") }
            Spacer(Modifier.weight(1f))
            if (refresh != null && newOutput) FilledTonalButton(onClick = refresh) { Text("New output ↓") }
            else if (refresh != null) TextButton(onClick = refresh) { Text("Refresh from server") }
        }
    }
}
