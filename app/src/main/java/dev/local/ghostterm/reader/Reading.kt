package dev.local.ghostterm.reader

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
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

/**
 * Content source for the shared graphite [Reader].
 *
 * ```
 *   ReaderSource
 *   ├── Snapshot(title, text, takenAt, onCopy)   transient single-frame capture
 *   └── SavedHistory(saved, status, store, ...)  anchored, persistable scrollback
 * ```
 */
internal sealed interface ReaderSource {
    val title: String
    val subtitle: String

    data class Snapshot(
        override val title: String,
        val text: String,
        val takenAt: String,
        val onCopy: (String) -> Unit,
        val banner: (@Composable () -> Unit)? = null,
    ) : ReaderSource {
        override val subtitle: String get() = "Snapshot · $takenAt"
    }

    data class SavedHistory(
        val saved: SavedPage,
        val status: String,
        val store: HistoryStore,
        val refresh: (() -> Unit)? = null,
        val sessions: (() -> Unit)? = null,
        val onRead: () -> Unit = {},
        val newOutput: Boolean = false,
    ) : ReaderSource {
        override val title: String get() = saved.title
        override val subtitle: String get() = status
    }
}

@Composable
internal fun Reader(
    source: ReaderSource,
    font: Float,
    back: () -> Unit,
    backEnabled: Boolean = true,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(source) { keyboard?.hide() }
    BackHandler(enabled = backEnabled, onBack = back)
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            if (source is ReaderSource.Snapshot) source.banner?.invoke()
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = back) {
                    Text(if (source is ReaderSource.Snapshot) "‹ Back to live" else "‹ Back")
                }
                Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                    Text(source.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                    Text(
                        source.subtitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                when (source) {
                    is ReaderSource.Snapshot -> TextButton(onClick = { source.onCopy(source.text) }) { Text("Copy") }
                    is ReaderSource.SavedHistory -> source.sessions?.let { open ->
                        TextButton(onClick = open) { Text("Sessions") }
                    }
                }
            }
            HorizontalDivider()
            when (source) {
                is ReaderSource.Snapshot -> SnapshotBody(source.text, font)
                is ReaderSource.SavedHistory -> SavedHistoryBody(source, font)
            }
        }
    }
}

@Composable
private fun ColumnScope.SnapshotBody(text: String, font: Float) {
    Box(
        Modifier.fillMaxWidth().weight(1f)
            .verticalScroll(rememberScrollState())
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        SelectionContainer {
            Text(
                text,
                fontFamily = FontFamily.Monospace,
                softWrap = false,
                fontSize = font.sp,
                lineHeight = (font * 1.35f).sp,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun ColumnScope.SavedHistoryBody(source: ReaderSource.SavedHistory, font: Float) {
    val saved = source.saved
    val page = saved.page
    val store = source.store
    val touched by rememberUpdatedState(source.onRead)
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
        store.begin(saved.id)
        snapshotFlow { list.isScrollInProgress }.filter { !it }.collect { checkpoint() }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { checkpoint() }
    DisposableEffect(page) { onDispose { checkpoint() } }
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
        val refresh = source.refresh
        if (refresh != null && source.newOutput) FilledTonalButton(onClick = refresh) { Text("New output ↓") }
        else if (refresh != null) TextButton(onClick = refresh) { Text("Refresh from server") }
    }
}
