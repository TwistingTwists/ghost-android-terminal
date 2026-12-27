package dev.local.ghostterm.ui.link

import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.async.NoticeReceipt
import dev.local.ghostterm.link.DOWNLOADS_SUBDIR
import dev.local.ghostterm.link.FileOffer
import dev.local.ghostterm.link.FilePickOp
import dev.local.ghostterm.link.FilePickerController
import dev.local.ghostterm.link.HostTransfer
import dev.local.ghostterm.link.HostTransferEntry
import dev.local.ghostterm.link.PickerState
import dev.local.ghostterm.link.SavedTransfer
import dev.local.ghostterm.link.TransferNotice
import dev.local.ghostterm.link.TransferState
import dev.local.ghostterm.link.model.Host
import dev.local.ghostterm.ui.notices.LiveChip
import dev.local.ghostterm.ui.notices.NoticeAction
import dev.local.ghostterm.ui.notices.NoticeCandidate
import dev.local.ghostterm.ui.notices.NoticeHostBar
import dev.local.ghostterm.ui.notices.NoticeSourceOrder
import dev.local.ghostterm.ui.notices.NoticeTone
import dev.local.ghostterm.ui.theme.Champagne
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.SelectedInk
import dev.local.ghostterm.ui.theme.glass
import kotlinx.coroutines.CancellationException

/**
 * Thin launcher adapter backed by [LinkWorkspace]'s retained [FilePickerController].
 * Launches the system document picker only after the controller accepts a single active request.
 */
internal class FilePicker(
    private val controller: FilePickerController<Uri>,
    private val onLaunchOpen: () -> Unit,
    private val onLaunchSave: (String) -> Unit,
) {
    val state: PickerState<Uri> get() = controller.state
    val pickerActive: Boolean get() = controller.pickerActive

    fun open(hostId: String): Boolean {
        if (!controller.beginPick(hostId, FilePickOp.OPEN_SOURCE)) return false
        return try {
            onLaunchOpen()
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            controller.invalidateHost(hostId)
            false
        }
    }

    fun save(hostId: String, fileName: String): Boolean {
        if (!controller.beginPick(hostId, FilePickOp.SAVE_DESTINATION)) return false
        return try {
            onLaunchSave(fileName)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            controller.invalidateHost(hostId)
            false
        }
    }

    fun consume(hostId: String, op: FilePickOp): Uri? = controller.consume(hostId, op)
}

internal val CurrentPicker = staticCompositionLocalOf<FilePicker?> { null }

private val FilesCardShape = RoundedCornerShape(14.dp)
private val FilesRowShape = RoundedCornerShape(10.dp)
private val FilesTopBarShape = RoundedCornerShape(bottomStart = 20.dp, bottomEnd = 20.dp)
private val FilesBottomBarShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
private val FilesPillShape = RoundedCornerShape(999.dp)

@Composable
internal fun HostFilesButton(host: Host, incomingCount: Int = 0, onOpen: () -> Unit) {
    val shape = MaterialTheme.shapes.small
    TextButton(
        onClick = onOpen,
        modifier = Modifier.glass(role = GlassRole.Raised, shape = shape),
        shape = shape,
        colors = ButtonDefaults.textButtonColors(
            containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.primary,
        ),
    ) {
        Text(if (incomingCount > 0) "Files ($incomingCount)" else "Files")
    }
}

/** Collects every existing transfer owner's current receipt without allocating new owners. */
@Composable
internal fun collectTransferReceipts(
    entries: List<HostTransferEntry>,
): List<Pair<HostTransferEntry, NoticeReceipt<TransferNotice>>> = buildList {
    for (entry in entries) {
        val receipt = key(entry.host.id, entry.transfer) {
            entry.transfer.observeNotice().collectAsStateWithLifecycle().value
        }
        if (receipt != null && !transferNoticeDuplicatesState(receipt.value) { entry.transfer.state }) {
            add(entry to receipt)
        }
    }
}

internal fun transferLiveChip(
    entry: HostTransferEntry,
    onOpenHost: ((String) -> Unit)?,
    isHostActive: (String) -> Boolean = { true },
): LiveChip? {
    if (entry.transfer.isClosed || !isHostActive(entry.host.id)) return null
    return buildTransferChip(entry, onOpenHost, isHostActive)
}

private fun buildTransferChip(
    entry: HostTransferEntry,
    onOpenHost: ((String) -> Unit)?,
    isHostActive: (String) -> Boolean,
): LiveChip? {
    val state = entry.transfer.state
    val isActiveState = state !is TransferState.Idle &&
        state !is TransferState.Checking &&
        !(state is TransferState.Failed && state.fromCheck)
    if (isActiveState) {
        val presentation = transferPresentation(state)
        val action = if (state is TransferState.Copying) {
            NoticeAction("Pause") {
                if (isHostActive(entry.host.id) && !entry.transfer.isClosed) {
                    entry.transfer.pauseAttempt(state.attemptId)
                }
            }
        } else {
            onOpenHost?.let { open -> NoticeAction("Files") { open(entry.host.id) } }
        }
        return LiveChip(
            key = "transfer-${entry.host.id}",
            text = "${presentation.badge} · ${entry.host.label}",
            detail = presentation.detail,
            progress = presentation.progress,
            tone = presentation.tone,
            action = action,
            hostId = entry.host.id,
            source = NoticeSourceOrder.TRANSFER,
            isTransfer = true,
        )
    }
    val incoming = entry.transfer.incomingOffers
    if (incoming.isEmpty()) return null
    if (incoming.size == 1) {
        val offer = incoming.single()
        return LiveChip(
            key = "transfer-${entry.host.id}",
            text = "Incoming ${conciseFileName(offer.name, maxChars = 22)}",
            detail = "${transferSize(offer.size)} · ${entry.host.label}",
            progress = null,
            tone = NoticeTone.Info,
            action = NoticeAction("Accept") {
                if (isHostActive(entry.host.id) && !entry.transfer.isClosed) {
                    entry.transfer.acceptIncoming(offer)
                }
            },
            dismiss = {
                if (isHostActive(entry.host.id) && !entry.transfer.isClosed) {
                    entry.transfer.declineIncoming(offer)
                }
            },
            dismissDescription = "Decline file",
            hostId = entry.host.id,
            source = NoticeSourceOrder.TRANSFER,
            isTransfer = true,
        )
    }
    val first = incoming.first()
    val extra = incoming.size - 1
    val totalSize = incoming.sumOf { it.size.coerceAtLeast(0L) }
    return LiveChip(
        key = "transfer-${entry.host.id}",
        text = "${incoming.size} incoming · ${entry.host.label}",
        detail = "${conciseFileName(first.name, maxChars = 20)} +$extra · ${transferSize(totalSize)}",
        progress = null,
        tone = NoticeTone.Info,
        action = onOpenHost?.let { open -> NoticeAction("Open") { open(entry.host.id) } },
        hostId = entry.host.id,
        source = NoticeSourceOrder.TRANSFER,
        isTransfer = true,
    )
}

internal fun toTransferNoticeCandidate(
    host: Host,
    task: HostTransfer,
    receipt: NoticeReceipt<TransferNotice>,
    onOpenHost: ((String) -> Unit)?,
): NoticeCandidate {
    val openAction = onOpenHost?.let { open -> NoticeAction("Files") { open(host.id) } }
    val copy = transferNoticeCopy(host.label, receipt.value, openAction)
    return NoticeCandidate(
        id = receipt.id,
        admittedAtMs = receipt.admittedAtMs,
        source = NoticeSourceOrder.TRANSFER,
        hostId = host.id,
        text = copy.text,
        detail = copy.detail,
        tone = copy.tone,
        omitted = receipt.omitted,
        action = copy.action,
        dismiss = { task.dismissNotice(receipt.id) },
        present = task::presentNotice,
        hide = task::hideNotice,
    )
}

private fun transferNoticeCopy(
    hostLabel: String,
    notice: TransferNotice,
    openAction: NoticeAction?,
): TransferNoticeCopy = when (notice) {
    is TransferNotice.Sent -> TransferNoticeCopy(
        text = "Sent ${conciseFileName(notice.fileName)}",
        detail = hostLabel,
        tone = NoticeTone.Success,
        action = null,
    )
    is TransferNotice.Exported -> TransferNoticeCopy(
        text = if (notice.count > 1) "Saved ${notice.count} files" else "Saved ${conciseFileName(notice.fileName)}",
        detail = if (notice.inDownloads) "Downloads/$DOWNLOADS_SUBDIR · $hostLabel" else hostLabel,
        tone = NoticeTone.Success,
        action = null,
    )
    is TransferNotice.Offered -> {
        val name = conciseFileName(notice.offer.name)
        TransferNoticeCopy(
            text = if (notice.offer.sending) "Send $name?" else "Incoming $name",
            detail = "${transferSize(notice.offer.size)} · $hostLabel",
            tone = NoticeTone.Info,
            action = openAction,
        )
    }
    is TransferNotice.Failed -> TransferNoticeCopy(
        text = notice.message,
        detail = notice.retry.file?.name?.let { "${conciseFileName(it)} · $hostLabel" } ?: hostLabel,
        tone = NoticeTone.Error,
        action = openAction,
    )
}

private data class TransferNoticeCopy(
    val text: String,
    val detail: String?,
    val tone: NoticeTone,
    val action: NoticeAction?,
)

internal fun activeTransferHostIds(
    entries: List<HostTransferEntry>,
    receipts: List<Pair<HostTransferEntry, NoticeReceipt<TransferNotice>>>,
    isHostActive: (String) -> Boolean = { true },
): List<String> {
    val liveIds = entries
        .filter { entry ->
            !entry.transfer.isClosed &&
                isHostActive(entry.host.id) &&
                (
                    entry.transfer.incomingOffers.isNotEmpty() ||
                        transferLiveChip(entry, onOpenHost = null, isHostActive = isHostActive) != null
                    )
        }
        .map { it.host.id }
    val receiptIds = receipts
        .filter { !it.first.transfer.isClosed && isHostActive(it.first.host.id) }
        .map { it.first.host.id }
    return (liveIds + receiptIds).distinct().sorted()
}

private fun offerKey(offer: FileOffer): Triple<String, Long, String> =
    Triple(offer.name, offer.size, offer.hash)

private fun fileTypeTag(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "apk", "aab" -> "APK"
        "pdf" -> "PDF"
        "log", "out", "err" -> "LOG"
        "png", "jpg", "jpeg", "webp", "gif", "heic", "svg" -> "IMG"
        "zip", "tar", "gz", "tgz", "xz", "bz2", "7z", "zst" -> "ZIP"
        "txt", "md", "json", "yaml", "yml", "toml", "csv", "xml", "sh", "kt", "rs", "py", "ts", "js" -> "TXT"
        else -> "FILE"
    }
}

@Composable
internal fun HostFilesDialog(
    host: Host,
    task: HostTransfer,
    picker: FilePicker?,
    onClose: () -> Unit,
) {
    LaunchedEffect(task) {
        task.checkOnOpen()
    }
    val readyForThisHost = (picker?.state as? PickerState.Ready<Uri>)?.takeIf { it.hostId == host.id }
    val resting = task.state !is TransferState.Working
    LaunchedEffect(task, resting, readyForThisHost) {
        val ready = readyForThisHost ?: return@LaunchedEffect
        if (!resting) return@LaunchedEffect
        val uri = picker.consume(host.id, ready.op) ?: return@LaunchedEffect
        when (ready.op) {
            FilePickOp.OPEN_SOURCE -> task.refresh(source = uri, destination = null)
            FilePickOp.SAVE_DESTINATION -> task.refresh(source = null, destination = uri)
        }
    }
    val state = task.state
    val presentation = transferPresentation(state)
    val queued = task.queuedIncomingOffers
    val saved = task.savedFiles
    val available = state.available()
    val canAcceptSingle = available != null &&
        available !is TransferState.Offered &&
        !(available is TransferState.Paused && available.file?.sending == true) &&
        available !is TransferState.Verified
    val canAcceptAll = available is TransferState.Idle ||
        (available is TransferState.Paused && available.file?.let { !it.sending && it in task.incomingOffers } == true)
    val noticeReceipt by key(task) { task.observeNotice().collectAsStateWithLifecycle() }
    val suppressNotice = noticeReceipt?.let { transferNoticeDuplicatesState(it.value) { state } } == true
    val noticeCandidate = remember(noticeReceipt, host.id, task, suppressNotice) {
        noticeReceipt
            ?.takeUnless { suppressNotice }
            ?.let { toTransferNoticeCandidate(host, task, it, onOpenHost = null) }
    }
    var selectedKeys by remember(host.id) { mutableStateOf(emptySet<Triple<String, Long, String>>()) }
    var confirmDeclineAll by remember(host.id) { mutableStateOf(false) }
    LaunchedEffect(queued) {
        val activeKeys = queued.mapTo(HashSet()) { offerKey(it) }
        if (selectedKeys.any { it !in activeKeys }) {
            selectedKeys = selectedKeys.filterTo(LinkedHashSet()) { it in activeKeys }
        }
        if (queued.isEmpty()) confirmDeclineAll = false
    }
    val totalQueuedBytes = queued.sumOf { it.size.coerceAtLeast(0L) }
    val selectedOffers = queued.filter { offerKey(it) in selectedKeys }
    val selectedBytes = selectedOffers.sumOf { it.size.coerceAtLeast(0L) }
    val showStickyBar = queued.isNotEmpty() && (selectedOffers.isNotEmpty() || queued.size >= 2) && canAcceptAll

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .glass(role = GlassRole.Panel, shape = RectangleShape)
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            HostFilesTopBar(
                hostLabel = host.label,
                working = state is TransferState.Working,
                canSend = picker != null && !picker.pickerActive && state !is TransferState.Working,
                onSend = { picker?.open(host.id) },
                onClose = onClose,
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                NoticeHostBar(
                    liveChips = emptyList(),
                    receipts = listOfNotNull(noticeCandidate),
                    eligible = true,
                    compact = false,
                )
                if (state !is TransferState.Idle) {
                    ActiveTransferCard(
                        host = host,
                        task = task,
                        picker = picker,
                        state = state,
                        presentation = presentation,
                    )
                }
                if (queued.isNotEmpty()) {
                    IncomingOfferQueue(
                        offers = queued,
                        totalBytes = totalQueuedBytes,
                        selectedKeys = selectedKeys,
                        confirmDeclineAll = confirmDeclineAll,
                        canAcceptSingle = canAcceptSingle,
                        onToggleSelect = { offer ->
                            val k = offerKey(offer)
                            selectedKeys = if (k in selectedKeys) selectedKeys - k else selectedKeys + k
                        },
                        onSelectAllToggle = {
                            selectedKeys = if (selectedOffers.size == queued.size) {
                                emptySet()
                            } else {
                                queued.mapTo(LinkedHashSet()) { offerKey(it) }
                            }
                        },
                        onRequestDeclineAll = { confirmDeclineAll = true },
                        onCancelDeclineAll = { confirmDeclineAll = false },
                        onConfirmDeclineAll = {
                            task.declineAllIncoming()
                            confirmDeclineAll = false
                            selectedKeys = emptySet()
                        },
                        onAccept = task::acceptIncoming,
                        onDecline = task::declineIncoming,
                    )
                }
                if (state is TransferState.Idle && queued.isEmpty() && saved.isEmpty() && noticeCandidate == null) {
                    HostFilesEmptyState(
                        hostLabel = host.label,
                        canSend = picker != null && !picker.pickerActive,
                        onChooseFile = { picker?.open(host.id) },
                    )
                }
                if (saved.isNotEmpty()) {
                    SavedFilesSection(saved = saved)
                }
            }
            if (showStickyBar) {
                StickyBatchActionBar(
                    selectedCount = selectedOffers.size,
                    selectedBytes = selectedBytes,
                    totalCount = queued.size,
                    totalBytes = totalQueuedBytes,
                    onAccept = {
                        if (selectedOffers.isNotEmpty()) {
                            if (task.acceptSelectedIncoming(selectedOffers)) {
                                selectedKeys = emptySet()
                            }
                        } else if (queued.size == task.incomingOffers.size) {
                            task.acceptAllIncoming()
                        } else {
                            task.acceptSelectedIncoming(queued)
                        }
                    },
                )
            }
        }
    }
}

/** The live chip and Files dialog already show these outcomes. */
private fun transferNoticeDuplicatesState(notice: TransferNotice, state: () -> TransferState): Boolean =
    when (notice) {
        is TransferNotice.Offered -> {
            val current = state()
            current is TransferState.Offered && current.file == notice.offer
        }
        is TransferNotice.Failed -> {
            val current = state()
            current is TransferState.Failed && !current.fromCheck
        }
        is TransferNotice.Sent, is TransferNotice.Exported -> false
    }

@Composable
private fun HostFilesTopBar(
    hostLabel: String,
    working: Boolean,
    canSend: Boolean,
    onSend: () -> Unit,
    onClose: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().glass(role = GlassRole.Raised, shape = FilesTopBarShape),
        shape = FilesTopBarShape,
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TextButton(
                    onClick = onClose,
                    modifier = Modifier.defaultMinSize(minHeight = 44.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = if (working) "Hide" else "‹ Back",
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Text(
                    text = "Files · $hostLabel",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    enabled = canSend,
                    onClick = onSend,
                    modifier = Modifier.defaultMinSize(minHeight = 44.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = "Send file",
                        color = if (canSend) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                        },
                    )
                }
            }
            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.surfaceVariant)
        }
    }
}

@Composable
private fun ActiveTransferCard(
    host: Host,
    task: HostTransfer,
    picker: FilePicker?,
    state: TransferState,
    presentation: TransferPresentation,
) {
    val role = if (state is TransferState.Failed) GlassRole.Error else GlassRole.Raised
    Surface(
        modifier = Modifier.fillMaxWidth().glass(role = role, shape = FilesCardShape),
        shape = FilesCardShape,
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = presentation.status,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (state is TransferState.Failed) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    modifier = Modifier.weight(1f),
                )
                if (presentation.badge != presentation.status) {
                    TransferStatusPill(badge = presentation.badge, state = state)
                }
            }
            presentation.detail?.let { detail ->
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (state is TransferState.Copying) {
                val progress = presentation.progress
                val trackColor = MaterialTheme.colorScheme.background
                if (progress != null) {
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(RoundedCornerShape(999.dp)),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = trackColor,
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(RoundedCornerShape(999.dp)),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = trackColor,
                    )
                }
            }
            ActiveTransferActions(host = host, task = task, picker = picker, state = state)
        }
    }
}

@Composable
private fun TransferStatusPill(badge: String, state: TransferState) {
    val role = when (state) {
        is TransferState.Failed -> GlassRole.Error
        is TransferState.Verified -> GlassRole.Selected
        is TransferState.Copying, is TransferState.Exporting -> GlassRole.Raised
        else -> GlassRole.Panel
    }
    val fg = when (state) {
        is TransferState.Failed -> MaterialTheme.colorScheme.error
        is TransferState.Verified -> SelectedInk
        is TransferState.Copying, is TransferState.Exporting -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        modifier = Modifier.glass(role = role, shape = FilesPillShape),
        shape = FilesPillShape,
        color = Color.Transparent,
        contentColor = fg,
    ) {
        Text(
            text = badge,
            style = MaterialTheme.typography.labelSmall,
            color = fg,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun ActiveTransferActions(
    host: Host,
    task: HostTransfer,
    picker: FilePicker?,
    state: TransferState,
) {
    val available = state.available()
    val offer = available?.file
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when {
            state is TransferState.Copying ->
                TextButton(onClick = { task.pauseAttempt(state.attemptId) }) { Text("Pause") }
            state is TransferState.Working ->
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            state is TransferState.Failed && state.fromCheck ->
                Button(onClick = { task.refresh(null, null) }) { Text("Retry") }
            state is TransferState.Failed -> {
                if (offer != null) {
                    TextButton(onClick = task::discard) { Text("Discard") }
                }
                if (state.retry is TransferState.Verified && offer != null && picker != null) {
                    TextButton(
                        enabled = !picker.pickerActive,
                        onClick = { picker.save(host.id, offer.name) },
                    ) { Text("Save as…") }
                }
                Button(
                    onClick = {
                        when {
                            offer == null -> task.refresh(null, null)
                            offer.sending -> task.transfer()
                            else -> task.acceptIncoming(offer)
                        }
                    },
                ) { Text("Retry") }
            }
            state is TransferState.Verified && offer != null -> {
                TextButton(onClick = task::discard) { Text("Discard") }
                Button(
                    enabled = picker != null && !picker.pickerActive,
                    onClick = { picker?.save(host.id, offer.name) },
                ) { Text("Save as…") }
            }
            state is TransferState.Paused && offer != null -> {
                TextButton(onClick = task::discard) { Text("Discard") }
                Button(
                    onClick = { if (offer.sending) task.transfer() else task.acceptIncoming(offer) },
                ) { Text("Resume") }
            }
            state is TransferState.Offered && offer != null -> {
                TextButton(onClick = task::discard) { Text("Discard") }
                Button(onClick = task::transfer) { Text("Send") }
            }
        }
    }
}

@Composable
private fun IncomingOfferQueue(
    offers: List<FileOffer>,
    totalBytes: Long,
    selectedKeys: Set<Triple<String, Long, String>>,
    confirmDeclineAll: Boolean,
    canAcceptSingle: Boolean,
    onToggleSelect: (FileOffer) -> Unit,
    onSelectAllToggle: () -> Unit,
    onRequestDeclineAll: () -> Unit,
    onCancelDeclineAll: () -> Unit,
    onConfirmDeclineAll: () -> Unit,
    onAccept: (FileOffer) -> Boolean,
    onDecline: (FileOffer) -> Boolean,
) {
    val multiSelect = offers.size >= 2 || selectedKeys.isNotEmpty()
    val allSelected = offers.isNotEmpty() && offers.all { offerKey(it) in selectedKeys }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "Incoming (${offers.size}) · ${transferSize(totalBytes)}",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (offers.size >= 2) {
                TextButton(
                    onClick = onSelectAllToggle,
                    modifier = Modifier.defaultMinSize(minHeight = 40.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(if (allSelected) "Clear" else "Select all")
                }
                TextButton(
                    onClick = onRequestDeclineAll,
                    modifier = Modifier.defaultMinSize(minHeight = 40.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text("Decline all", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (confirmDeclineAll) {
            DeclineAllConfirmBar(
                count = offers.size,
                onCancel = onCancelDeclineAll,
                onConfirm = onConfirmDeclineAll,
            )
        }
        for (offer in offers) {
            val k = offerKey(offer)
            key(k) {
                IncomingOfferRow(
                    offer = offer,
                    showSelect = multiSelect,
                    selected = k in selectedKeys,
                    clickableRow = offers.size >= 2,
                    canAccept = canAcceptSingle,
                    onToggleSelect = { onToggleSelect(offer) },
                    onAccept = { onAccept(offer) },
                    onDecline = { onDecline(offer) },
                )
            }
        }
    }
}

@Composable
private fun DeclineAllConfirmBar(
    count: Int,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().glass(role = GlassRole.Error, shape = FilesRowShape),
        shape = FilesRowShape,
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "Decline all $count files?",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onCancel,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text("Cancel", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(
                onClick = onConfirm,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text("Confirm", color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun SelectionCheckbox(selected: Boolean) {
    val fill = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.background
    val stroke = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    val checkColor = MaterialTheme.colorScheme.onPrimary
    Box(
        modifier = Modifier
            .size(20.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(fill)
            .border(1.5.dp, stroke, RoundedCornerShape(6.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Canvas(modifier = Modifier.size(12.dp)) {
                val path = Path().apply {
                    moveTo(size.width * 0.15f, size.height * 0.52f)
                    lineTo(size.width * 0.42f, size.height * 0.78f)
                    lineTo(size.width * 0.86f, size.height * 0.24f)
                }
                drawPath(
                    path = path,
                    color = checkColor,
                    style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
        }
    }
}

@Composable
private fun FileTypePill(tag: String) {
    val shape = RoundedCornerShape(6.dp)
    Surface(
        modifier = Modifier.glass(role = GlassRole.Panel, shape = shape),
        shape = shape,
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Text(
            text = tag,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun IncomingOfferRow(
    offer: FileOffer,
    showSelect: Boolean,
    selected: Boolean,
    clickableRow: Boolean,
    canAccept: Boolean,
    onToggleSelect: () -> Unit,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
) {
    val role = if (selected) GlassRole.Selected else GlassRole.Raised
    val contentColor = if (selected) SelectedInk else MaterialTheme.colorScheme.onSurface
    val secondaryColor = if (selected) SelectedInk.copy(alpha = 0.82f) else MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        modifier = Modifier.fillMaxWidth().glass(role = role, shape = FilesRowShape),
        shape = FilesRowShape,
        color = Color.Transparent,
        contentColor = contentColor,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (clickableRow) Modifier.clickable(onClick = onToggleSelect) else Modifier)
                .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (showSelect) {
                SelectionCheckbox(selected = selected)
            }
            FileTypePill(tag = fileTypeTag(offer.name))
            Column(Modifier.weight(1f)) {
                Text(
                    text = conciseFileName(offer.name, maxChars = 28),
                    style = MaterialTheme.typography.bodyMedium,
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = transferSize(offer.size),
                    style = MaterialTheme.typography.labelSmall,
                    color = secondaryColor,
                    maxLines = 1,
                )
            }
            TextButton(
                enabled = canAccept,
                onClick = onAccept,
                modifier = Modifier.defaultMinSize(minHeight = 44.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text("Accept")
            }
            TextButton(
                onClick = onDecline,
                modifier = Modifier
                    .defaultMinSize(minWidth = 44.dp, minHeight = 44.dp)
                    .semantics { contentDescription = "Decline ${offer.name}" },
                contentPadding = PaddingValues(0.dp),
            ) {
                Text("×", color = if (selected) SelectedInk else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun HostFilesEmptyState(
    hostLabel: String,
    canSend: Boolean,
    onChooseFile: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().glass(role = GlassRole.Raised, shape = FilesCardShape),
        shape = FilesCardShape,
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "No incoming files from $hostLabel.",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "Run ghostctl offer on the host or tap Send file above to upload up to 256 MiB.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                enabled = canSend,
                onClick = onChooseFile,
                modifier = Modifier.padding(top = 2.dp),
            ) {
                Text("Choose file")
            }
        }
    }
}

@Composable
private fun SavedFilesSection(saved: List<SavedTransfer>) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "Saved (${saved.size}) · Downloads/$DOWNLOADS_SUBDIR",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        for ((index, item) in saved.withIndex()) {
            key(index, item.name, item.size) {
                Surface(
                    modifier = Modifier.fillMaxWidth().glass(role = GlassRole.Raised, shape = FilesRowShape),
                    shape = FilesRowShape,
                    color = Color.Transparent,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.tertiary),
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = conciseFileName(item.name, maxChars = 30),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = transferSize(item.size),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                        Text(
                            text = "Saved",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StickyBatchActionBar(
    selectedCount: Int,
    selectedBytes: Long,
    totalCount: Int,
    totalBytes: Long,
    onAccept: () -> Unit,
) {
    val label = if (selectedCount > 0) {
        "Accept selected ($selectedCount) · ${transferSize(selectedBytes)}"
    } else {
        "Accept all ($totalCount) · ${transferSize(totalBytes)}"
    }
    Surface(
        modifier = Modifier.fillMaxWidth().glass(role = GlassRole.Raised, shape = FilesBottomBarShape),
        shape = FilesBottomBarShape,
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column {
            HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.surfaceVariant)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                Button(
                    onClick = onAccept,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Champagne,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
internal fun TransfersListDialog(
    entries: List<HostTransferEntry>,
    receipts: List<Pair<HostTransferEntry, NoticeReceipt<TransferNotice>>>,
    onOpenHost: (String) -> Unit,
    onClose: () -> Unit,
) {
    val receiptByHost = remember(receipts) { receipts.associate { it.first.host.id to it.second } }
    val activeEntries = entries.filter { entry ->
        !entry.transfer.isClosed && (
            entry.transfer.state !is TransferState.Idle ||
                entry.transfer.incomingOffers.isNotEmpty() ||
                receiptByHost.containsKey(entry.host.id)
            )
    }
    val dialogShape = MaterialTheme.shapes.extraLarge
    AlertDialog(
        onDismissRequest = onClose,
        modifier = Modifier.glass(role = GlassRole.Panel, shape = dialogShape),
        shape = dialogShape,
        containerColor = Color.Transparent,
        tonalElevation = 0.dp,
        title = { Text("Host transfers") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (activeEntries.isEmpty()) {
                    Text("No active transfers.")
                } else {
                    activeEntries.forEach { entry ->
                        TransferListRow(
                            entry = entry,
                            receipt = receiptByHost[entry.host.id],
                            onOpenHost = { onOpenHost(entry.host.id) },
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
    )
}

@Composable
private fun TransferListRow(
    entry: HostTransferEntry,
    receipt: NoticeReceipt<TransferNotice>?,
    onOpenHost: () -> Unit,
) {
    val state = entry.transfer.state
    val incoming = entry.transfer.incomingOffers
    val presentation = transferPresentation(state)
    val statusText = when {
        state !is TransferState.Idle -> presentation.badgeWithFile
        incoming.size == 1 -> "Incoming · ${conciseFileName(incoming.single().name)}"
        incoming.size >= 2 -> "${incoming.size} incoming files"
        receipt != null -> transferReceiptStatus(receipt.value)
        else -> presentation.status
    }
    val detailText = when {
        state is TransferState.Idle && incoming.size == 1 -> transferSize(incoming.single().size)
        state is TransferState.Idle && incoming.size >= 2 ->
            "${conciseFileName(incoming.first().name)} +${incoming.size - 1}"
        state is TransferState.Idle -> null
        state is TransferState.Copying -> presentation.progressText ?: presentation.size
        state is TransferState.Failed -> presentation.status
        else -> presentation.size
    }
    Surface(
        modifier = Modifier.fillMaxWidth().glass(role = GlassRole.Raised, shape = FilesRowShape),
        shape = FilesRowShape,
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(entry.host.label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(statusText, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    detailText?.let { detail ->
                        Text(detail, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (state is TransferState.Idle && incoming.size == 1) {
                    val offer = incoming.single()
                    TextButton(onClick = { entry.transfer.acceptIncoming(offer) }) { Text("Accept") }
                } else if (state is TransferState.Copying) {
                    TextButton(onClick = { entry.transfer.pauseAttempt(state.attemptId) }) { Text("Pause") }
                }
                TextButton(onClick = onOpenHost) { Text("Open") }
            }
            if (state is TransferState.Copying) {
                val progress = presentation.progress
                if (progress != null) {
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}

private fun transferReceiptStatus(notice: TransferNotice): String = when (notice) {
    is TransferNotice.Sent -> "Sent ${conciseFileName(notice.fileName)}"
    is TransferNotice.Exported -> if (notice.count > 1) {
        "Saved ${notice.count} files"
    } else {
        "Saved ${conciseFileName(notice.fileName)}"
    }
    is TransferNotice.Offered -> {
        val name = conciseFileName(notice.offer.name)
        if (notice.offer.sending) "Send $name?" else "Incoming $name"
    }
    is TransferNotice.Failed -> notice.message
}
