package dev.local.ghostterm.link

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.async.NoticeReceipt
import dev.local.ghostterm.ui.notices.LiveChip
import dev.local.ghostterm.ui.notices.NoticeAction
import dev.local.ghostterm.ui.notices.NoticeCandidate
import dev.local.ghostterm.ui.notices.NoticeHostBar
import dev.local.ghostterm.ui.notices.NoticeSourceOrder
import dev.local.ghostterm.ui.notices.NoticeTone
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

@Composable
internal fun HostFilesButton(host: Host, onOpen: () -> Unit) {
    TextButton(onClick = onOpen) { Text("Files") }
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
        if (receipt != null) add(entry to receipt)
    }
}

internal fun transferLiveChip(
    entry: HostTransferEntry,
    onOpenHost: ((String) -> Unit)?,
    isHostActive: (String) -> Boolean = { true },
): LiveChip? {
    if (entry.transfer.isClosed || !isHostActive(entry.host.id)) return null
    val openAction = onOpenHost?.let { open -> NoticeAction("Files") { open(entry.host.id) } }
    return buildTransferChip(entry, openAction, isHostActive)
}

private fun buildTransferChip(
    entry: HostTransferEntry,
    openAction: NoticeAction?,
    isHostActive: (String) -> Boolean,
): LiveChip? = when (val state = entry.transfer.state) {
    is TransferState.Copying -> LiveChip(
        key = "transfer-${entry.host.id}",
        text = "${if (state.item.sending) "Sending" else "Receiving"} · ${entry.host.label}",
        detail = "${state.item.name} · ${state.bytes} bytes",
        progress = state.progress,
        tone = NoticeTone.Progress,
        action = NoticeAction("Pause") {
            if (isHostActive(entry.host.id) && !entry.transfer.isClosed) {
                entry.transfer.pauseAttempt(state.attemptId)
            }
        },
        hostId = entry.host.id,
        source = NoticeSourceOrder.TRANSFER,
        isTransfer = true,
    )
    TransferState.Preparing -> progressChip(entry, "Preparing", openAction)
    TransferState.Exporting -> progressChip(entry, "Saving", openAction)
    TransferState.Discarding -> progressChip(entry, "Discarding", openAction)
    is TransferState.Offered -> LiveChip(
        key = "transfer-${entry.host.id}",
        text = "${if (state.file?.sending == true) "Ready to send" else "Incoming file"} · ${entry.host.label}",
        detail = state.file?.name,
        tone = NoticeTone.Info,
        action = openAction,
        hostId = entry.host.id,
        source = NoticeSourceOrder.TRANSFER,
        isTransfer = true,
    )
    is TransferState.Paused -> LiveChip(
        key = "transfer-${entry.host.id}",
        text = "Paused · ${entry.host.label}",
        detail = state.file?.name,
        tone = NoticeTone.Warning,
        action = openAction,
        hostId = entry.host.id,
        source = NoticeSourceOrder.TRANSFER,
        isTransfer = true,
    )
    is TransferState.Verified -> LiveChip(
        key = "transfer-${entry.host.id}",
        text = "Ready to save · ${entry.host.label}",
        detail = state.file?.name,
        tone = NoticeTone.Success,
        action = openAction,
        hostId = entry.host.id,
        source = NoticeSourceOrder.TRANSFER,
        isTransfer = true,
    )
    is TransferState.Failed -> if (state.fromCheck) null else LiveChip(
        key = "transfer-${entry.host.id}",
        text = "Transfer failed · ${entry.host.label}",
        detail = state.file?.name,
        tone = NoticeTone.Error,
        action = openAction,
        hostId = entry.host.id,
        source = NoticeSourceOrder.TRANSFER,
        isTransfer = true,
    )
    is TransferState.Idle, TransferState.Checking -> null
}

private fun progressChip(
    entry: HostTransferEntry,
    verb: String,
    openAction: NoticeAction?,
): LiveChip = LiveChip(
    key = "transfer-${entry.host.id}",
    text = "$verb · ${entry.host.label}",
    progress = null,
    tone = NoticeTone.Progress,
    action = openAction,
    hostId = entry.host.id,
    source = NoticeSourceOrder.TRANSFER,
    isTransfer = true,
)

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
    is TransferNotice.Sent -> TransferNoticeCopy("Sent ${notice.fileName}", hostLabel, NoticeTone.Success, null)
    is TransferNotice.Exported -> TransferNoticeCopy("Saved ${notice.fileName}", hostLabel, NoticeTone.Success, null)
    is TransferNotice.Offered -> TransferNoticeCopy(
        text = if (notice.offer.sending) "Send ${notice.offer.name}?" else "Incoming ${notice.offer.name}",
        detail = hostLabel,
        tone = NoticeTone.Info,
        action = openAction,
    )
    is TransferNotice.Failed -> TransferNoticeCopy(
        text = notice.message,
        detail = notice.retry.file?.name?.let { "$it · $hostLabel" } ?: hostLabel,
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
        .filter { transferLiveChip(it, onOpenHost = null, isHostActive = isHostActive) != null }
        .map { it.host.id }
    val receiptIds = receipts
        .filter { !it.first.transfer.isClosed && isHostActive(it.first.host.id) }
        .map { it.first.host.id }
    return (liveIds + receiptIds).distinct().sorted()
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
    val noticeReceipt by key(task) { task.observeNotice().collectAsStateWithLifecycle() }
    val noticeCandidate = remember(noticeReceipt, host.id, task) {
        noticeReceipt?.let { toTransferNoticeCandidate(host, task, it, onOpenHost = null) }
    }
    val state = task.state
    val offer = state.file
    val ready = state.available() is TransferState.Verified
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Files · ${host.label}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                NoticeHostBar(
                    liveChips = emptyList(),
                    receipts = listOfNotNull(noticeCandidate),
                    eligible = true,
                    compact = false,
                )
                HostFilesBody(state, offer, noticeReceipt)
            }
        },
        confirmButton = { HostFilesConfirmButton(host, task, picker, state, offer, ready) },
        dismissButton = { HostFilesDismissButton(task, state, offer, ready, onClose) },
    )
}

@Composable
private fun HostFilesBody(
    state: TransferState,
    offer: FileOffer?,
    noticeReceipt: NoticeReceipt<TransferNotice>?,
) {
    val failedNoticeShown = noticeReceipt?.value is TransferNotice.Failed
    when {
        state is TransferState.Failed && (state.fromCheck || !failedNoticeShown) ->
            Text(state.message, color = MaterialTheme.colorScheme.error)
        state is TransferState.Failed -> Unit
        else -> Text(state.message)
    }
    offer?.let {
        Text("${it.name} · ${it.size} bytes")
        if (it.sending) Text("Host inbox · files/<phone ID>/inbox")
        if (state is TransferState.Copying) {
            val progress = state.progress
            if (progress != null) {
                LinearProgressIndicator(progress = { progress })
            } else {
                LinearProgressIndicator()
            }
            Text("${state.bytes} bytes")
        }
    }
}

@Composable
private fun HostFilesConfirmButton(
    host: Host,
    task: HostTransfer,
    picker: FilePicker?,
    state: TransferState,
    offer: FileOffer?,
    ready: Boolean,
) {
    when {
        state is TransferState.Copying ->
            TextButton(onClick = { task.pauseAttempt(state.attemptId) }) { Text("Pause") }
        state is TransferState.Working ->
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        ready && offer != null ->
            Button(
                enabled = picker != null && !picker.pickerActive,
                onClick = { picker?.save(host.id, offer.name) },
            ) { Text("Save as…") }
        offer != null ->
            Button(onClick = task::transfer) { Text(if (offer.sending) "Send" else "Receive") }
        state.available() is TransferState.Idle ->
            Button(
                enabled = picker != null && !picker.pickerActive,
                onClick = { picker?.open(host.id) },
            ) { Text("Choose file") }
    }
}

@Composable
private fun HostFilesDismissButton(
    task: HostTransfer,
    state: TransferState,
    offer: FileOffer?,
    ready: Boolean,
    onClose: () -> Unit,
) {
    if (state is TransferState.Working) {
        TextButton(onClick = onClose) { Text("Hide") }
    } else {
        Row {
            offer?.let { file ->
                TextButton(onClick = task::discard) { Text(if (file.sending || ready) "Discard" else "Decline") }
            }
            TextButton(onClick = onClose) { Text("Close") }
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
        !entry.transfer.isClosed && (entry.transfer.state !is TransferState.Idle || receiptByHost.containsKey(entry.host.id))
    }
    AlertDialog(
        onDismissRequest = onClose,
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
    val statusText = when {
        state is TransferState.Copying -> "${if (state.item.sending) "Sending" else "Receiving"} · ${state.item.name}"
        state !is TransferState.Idle -> state.message
        receipt != null -> when (val notice = receipt.value) {
            is TransferNotice.Sent -> "Sent ${notice.fileName}"
            is TransferNotice.Exported -> "Saved ${notice.fileName}"
            is TransferNotice.Offered -> notice.offer.name
            is TransferNotice.Failed -> notice.message
        }
        else -> state.message
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(entry.host.label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(statusText, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (state is TransferState.Copying) {
                TextButton(onClick = { entry.transfer.pauseAttempt(state.attemptId) }) { Text("Pause") }
            }
            TextButton(onClick = onOpenHost) { Text("Open") }
        }
        if (state is TransferState.Copying) {
            val progress = state.progress
            if (progress != null) {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
    }
}
