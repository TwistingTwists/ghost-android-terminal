package dev.local.ghostterm.ui.link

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
import dev.local.ghostterm.link.DOWNLOADS_SUBDIR
import dev.local.ghostterm.link.FilePickOp
import dev.local.ghostterm.link.FilePickerController
import dev.local.ghostterm.link.HostTransfer
import dev.local.ghostterm.link.HostTransferEntry
import dev.local.ghostterm.link.PickerState
import dev.local.ghostterm.link.TransferNotice
import dev.local.ghostterm.link.TransferState
import dev.local.ghostterm.link.model.Host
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
    val openAction = onOpenHost?.let { open -> NoticeAction("Files") { open(entry.host.id) } }
    return buildTransferChip(entry, openAction, isHostActive)
}

private fun buildTransferChip(
    entry: HostTransferEntry,
    openAction: NoticeAction?,
    isHostActive: (String) -> Boolean,
): LiveChip? {
    val state = entry.transfer.state
    if (state is TransferState.Idle || state is TransferState.Checking) return null
    if (state is TransferState.Failed && state.fromCheck) return null
    if (state is TransferState.Offered) {
        val item = state.file
        if (item != null && !item.sending) {
            return LiveChip(
                key = "transfer-${entry.host.id}",
                text = "Incoming ${conciseFileName(item.name)}",
                detail = "${transferSize(item.size)} · ${entry.host.label}",
                progress = null,
                tone = NoticeTone.Info,
                action = NoticeAction("Accept") {
                    if (isHostActive(entry.host.id) && !entry.transfer.isClosed) {
                        entry.transfer.acceptIncoming()
                    }
                },
                dismiss = {
                    if (isHostActive(entry.host.id) && !entry.transfer.isClosed) {
                        entry.transfer.discard()
                    }
                },
                dismissDescription = "Decline file",
                hostId = entry.host.id,
                source = NoticeSourceOrder.TRANSFER,
                isTransfer = true,
            )
        }
    }
    val presentation = transferPresentation(state)
    val action = if (state is TransferState.Copying) {
        NoticeAction("Pause") {
            if (isHostActive(entry.host.id) && !entry.transfer.isClosed) {
                entry.transfer.pauseAttempt(state.attemptId)
            }
        }
    } else {
        openAction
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
        text = "Saved ${conciseFileName(notice.fileName)}",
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
    val state = task.state
    val presentation = transferPresentation(state)
    val noticeReceipt by key(task) { task.observeNotice().collectAsStateWithLifecycle() }
    val suppressNotice = noticeReceipt?.let { transferNoticeDuplicatesState(it.value) { state } } == true
    val noticeCandidate = remember(noticeReceipt, host.id, task, suppressNotice) {
        noticeReceipt
            ?.takeUnless { suppressNotice }
            ?.let { toTransferNoticeCandidate(host, task, it, onOpenHost = null) }
    }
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
                if (state !is TransferState.Idle || noticeCandidate == null) {
                    HostFilesBody(state, presentation)
                }
            }
        },
        confirmButton = { HostFilesConfirmButton(host, task, picker, state) },
        dismissButton = { HostFilesDismissButton(task, state, onClose) },
    )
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
private fun HostFilesBody(state: TransferState, presentation: TransferPresentation) {
    if (state is TransferState.Failed) {
        Text(presentation.status, color = MaterialTheme.colorScheme.error)
    } else {
        Text(presentation.status)
    }
    presentation.detail?.let { Text(it) }
    if (state is TransferState.Copying) {
        val progress = presentation.progress
        if (progress != null) {
            LinearProgressIndicator(progress = { progress })
        } else {
            LinearProgressIndicator()
        }
    }
}

@Composable
private fun HostFilesConfirmButton(
    host: Host,
    task: HostTransfer,
    picker: FilePicker?,
    state: TransferState,
) {
    val available = state.available()
    val offer = available?.file
    when {
        state is TransferState.Copying ->
            TextButton(onClick = { task.pauseAttempt(state.attemptId) }) { Text("Pause") }
        state is TransferState.Working ->
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        state is TransferState.Failed && state.fromCheck ->
            Button(onClick = { task.refresh(null, null) }) { Text("Retry") }
        available is TransferState.Verified && offer != null ->
            Button(
                enabled = picker != null && !picker.pickerActive,
                onClick = { picker?.save(host.id, offer.name) },
            ) { Text("Save as…") }
        state is TransferState.Failed && offer != null ->
            Button(onClick = task::transfer) { Text("Retry") }
        state is TransferState.Paused && offer != null ->
            Button(onClick = task::transfer) { Text("Resume") }
        offer != null ->
            Button(onClick = task::transfer) { Text(if (offer.sending) "Send" else "Receive") }
        available is TransferState.Idle ->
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
    onClose: () -> Unit,
) {
    if (state is TransferState.Working) {
        TextButton(onClick = onClose) { Text("Hide") }
    } else {
        val available = state.available()
        val offer = available?.file
        val ready = available is TransferState.Verified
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
    val presentation = transferPresentation(state)
    val statusText = when {
        state !is TransferState.Idle -> presentation.badgeWithFile
        receipt != null -> transferReceiptStatus(receipt.value)
        else -> presentation.status
    }
    val detailText = when {
        state is TransferState.Idle -> null
        state is TransferState.Copying -> presentation.progressText ?: presentation.size
        state is TransferState.Failed -> presentation.status
        else -> presentation.size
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
                detailText?.let { detail ->
                    Text(detail, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            if (state is TransferState.Offered && state.file?.sending == false) {
                TextButton(onClick = { entry.transfer.acceptIncoming() }) { Text("Accept") }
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

private fun transferReceiptStatus(notice: TransferNotice): String = when (notice) {
    is TransferNotice.Sent -> "Sent ${conciseFileName(notice.fileName)}"
    is TransferNotice.Exported -> "Saved ${conciseFileName(notice.fileName)}"
    is TransferNotice.Offered -> {
        val name = conciseFileName(notice.offer.name)
        if (notice.offer.sending) "Send $name?" else "Incoming $name"
    }
    is TransferNotice.Failed -> notice.message
}
