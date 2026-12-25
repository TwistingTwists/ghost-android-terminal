package dev.local.ghostterm.ui.terminal

import android.content.ActivityNotFoundException
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.R
import dev.local.ghostterm.core.dictation.Dictation
import dev.local.ghostterm.core.dictation.DictationState
import dev.local.ghostterm.core.dictation.ReviewTail
import dev.local.ghostterm.runtime.ModelInstallation
import dev.local.ghostterm.runtime.PermissionGrant
import dev.local.ghostterm.runtime.appPermissionSettings
import dev.local.ghostterm.runtime.dictation.DictationEngine
import dev.local.ghostterm.runtime.dictation.DictationEngines
import dev.local.ghostterm.ui.dictation.ModelProgress
import kotlinx.coroutines.delay

private val DictationDoneGreen = Color(0xff5fc987)
private const val LIVE_TRANSCRIPT_LIMIT = 140
private const val DECODING_CUE_GRACE_MS = 180L
private const val DOT_TICK_MS = 160L

/**
 * The accessible name of the dictation button: the file's `description` when it set one, otherwise
 * the shipped words for what the next tap does.
 */
internal fun dictationDescription(description: String?, recording: Boolean): String =
    description ?: if (recording) "Stop dictation" else "Dictate"

/**
 * Explicit lifecycle for the model setup modal and archive picker.
 *
 * ```text
 * Closed --[Open(id)]--> Offered(id) --[StartImport]--> PickingArchive(id)
 *   ^                        |                                |
 *   |                        +--[Dismiss / Installed(id) /    +--[ArchiveResult(activeId)]:
 *   |                            ActiveEngineChanged(!=id)]---+    if id == activeId -> Offered(id)
 *   +---------------------------------------------------------+    else -> Closed
 * ```
 */
internal sealed interface SetupPromptState {
    data object Closed : SetupPromptState
    data class Offered(val engineId: String) : SetupPromptState
    data class PickingArchive(val engineId: String) : SetupPromptState
}

internal sealed interface SetupPromptEvent {
    data class Open(val engineId: String) : SetupPromptEvent
    data object StartImport : SetupPromptEvent
    data class ArchiveResult(val activeEngineId: String) : SetupPromptEvent
    data object Dismiss : SetupPromptEvent
    data class Installed(val engineId: String) : SetupPromptEvent
    data class ActiveEngineChanged(val activeEngineId: String) : SetupPromptEvent
}

internal fun reduceSetupPrompt(
    state: SetupPromptState,
    event: SetupPromptEvent,
): SetupPromptState = when (event) {
    is SetupPromptEvent.Open -> when (state) {
        SetupPromptState.Closed, is SetupPromptState.Offered -> SetupPromptState.Offered(event.engineId)
        is SetupPromptState.PickingArchive -> state
    }
    SetupPromptEvent.StartImport -> when (state) {
        is SetupPromptState.Offered -> SetupPromptState.PickingArchive(state.engineId)
        SetupPromptState.Closed, is SetupPromptState.PickingArchive -> state
    }
    is SetupPromptEvent.ArchiveResult -> when (state) {
        is SetupPromptState.PickingArchive ->
            if (state.engineId == event.activeEngineId) SetupPromptState.Offered(state.engineId)
            else SetupPromptState.Closed
        SetupPromptState.Closed, is SetupPromptState.Offered -> state
    }
    SetupPromptEvent.Dismiss -> when (state) {
        is SetupPromptState.Offered -> SetupPromptState.Closed
        SetupPromptState.Closed, is SetupPromptState.PickingArchive -> state
    }
    is SetupPromptEvent.Installed -> when (state) {
        is SetupPromptState.Offered ->
            if (state.engineId == event.engineId) SetupPromptState.Closed else state
        SetupPromptState.Closed, is SetupPromptState.PickingArchive -> state
    }
    is SetupPromptEvent.ActiveEngineChanged -> when (state) {
        is SetupPromptState.Offered ->
            if (state.engineId != event.activeEngineId) SetupPromptState.Closed else state
        SetupPromptState.Closed, is SetupPromptState.PickingArchive -> state
    }
}

internal fun encodeSetupPrompt(state: SetupPromptState): List<String> = when (state) {
    SetupPromptState.Closed -> emptyList()
    is SetupPromptState.Offered -> listOf("o", state.engineId)
    is SetupPromptState.PickingArchive -> listOf("p", state.engineId)
}

internal fun decodeSetupPrompt(saved: List<String>): SetupPromptState = when {
    saved.size == 2 && saved[0] == "o" && saved[1].isNotEmpty() -> SetupPromptState.Offered(saved[1])
    saved.size == 2 && saved[0] == "p" && saved[1].isNotEmpty() -> SetupPromptState.PickingArchive(saved[1])
    else -> SetupPromptState.Closed
}

private val SetupPromptSaver = listSaver<SetupPromptState, String>(
    save = { encodeSetupPrompt(it) },
    restore = ::decodeSetupPrompt,
)

/**
 * Explicit visibility and frozen-exit lifecycle for the dictation dock card.
 *
 * ```text
 * Hidden --[visible state]--> Active(state) --[invisible state]--> Exiting(frozen) --[exit complete]--> Hidden
 *                                 ^   |                                |
 *                                 +---+ [visible update]               +--[visible state]--> Active(state)
 * ```
 */
internal sealed interface DockSlot {
    data object Hidden : DockSlot
    data class Active(val state: DictationState) : DockSlot
    data class Exiting(val frozen: DictationState) : DockSlot
}

internal fun advanceDockSlot(current: DockSlot, next: DictationState): DockSlot = when {
    isDictationDockVisible(next) -> DockSlot.Active(next)
    current is DockSlot.Active -> DockSlot.Exiting(current.state)
    current is DockSlot.Exiting -> current
    else -> DockSlot.Hidden
}

internal fun finishDockExit(current: DockSlot): DockSlot = when (current) {
    is DockSlot.Exiting -> DockSlot.Hidden
    DockSlot.Hidden, is DockSlot.Active -> current
}

/**
 * Grace timer phase for the subtle decoding dots in the review dock header.
 *
 * ```text
 * Hidden <--[tail != Decoding]-- GraceWaiting --[180ms elapsed]--> Visible
 *    |                                                                |
 *    +------------------[tail == Decoding]---> GraceWaiting           +--[tail != Decoding]--> Hidden
 * ```
 */
internal enum class DecodingCuePhase { Hidden, GraceWaiting, Visible }

internal fun decodingCueOnTail(tail: ReviewTail): DecodingCuePhase =
    if (tail == ReviewTail.Decoding) DecodingCuePhase.GraceWaiting else DecodingCuePhase.Hidden

internal fun decodingCueOnGraceElapsed(phase: DecodingCuePhase): DecodingCuePhase =
    if (phase == DecodingCuePhase.GraceWaiting) DecodingCuePhase.Visible else phase

internal sealed interface InsertButtonUi {
    val enabled: Boolean

    data object ArmedDots : InsertButtonUi {
        override val enabled = false
    }

    data class Retry(override val enabled: Boolean) : InsertButtonUi
    data class Insert(override val enabled: Boolean) : InsertButtonUi
}

internal fun insertButtonUi(
    state: DictationState.Review,
    interactive: Boolean = true,
): InsertButtonUi = when {
    state.tail == ReviewTail.ArmedInsert -> InsertButtonUi.ArmedDots
    state.error != null -> InsertButtonUi.Retry(interactive && state.text.isNotBlank())
    else -> InsertButtonUi.Insert(interactive && (state.text.isNotBlank() || state.tail == ReviewTail.Decoding))
}

internal data class DictationAction(
    val trigger: () -> Unit,
    val covered: Boolean,
    val fallbackEngineLabel: String,
    val fallbackEngineOptional: Boolean,
    val phononInstalled: Boolean,
    val onUsePhonon: () -> Unit,
)

internal data class DockEngineDisplay(
    val label: String,
    val canFallBackToPhonon: Boolean,
)

internal fun resolveDockEngine(
    state: DictationState,
    fallbackLabel: String,
    fallbackOptional: Boolean,
    phononInstalled: Boolean,
): DockEngineDisplay {
    val tag = state.engine
    val label = tag.label.ifBlank { fallbackLabel }
    val optional = if (tag.label.isNotBlank()) tag.optional else fallbackOptional
    return DockEngineDisplay(label, optional && phononInstalled)
}

internal fun isDictationModalOpen(
    state: DictationState,
    installation: ModelInstallation,
    setupPrompt: SetupPromptState,
    activeEngineId: String,
): Boolean = when {
    setupPrompt is SetupPromptState.PickingArchive -> true
    state == DictationState.PermissionDenied -> true
    state == DictationState.Idle || state is DictationState.Inserted ->
        setupPrompt is SetupPromptState.Offered &&
            setupPrompt.engineId == activeEngineId &&
            installation != ModelInstallation.Installed
    else -> false
}

internal fun isDictationDockVisible(state: DictationState): Boolean = when (state) {
    is DictationState.Recording -> state.transcript.isNotBlank()
    is DictationState.Review,
    is DictationState.Inserted,
    is DictationState.Failure,
    -> true
    is DictationState.Saving -> state.failed
    DictationState.Idle,
    DictationState.Starting,
    DictationState.PermissionDenied,
    -> false
}

internal fun isDictationButtonEnabled(state: DictationState): Boolean =
    state == DictationState.Idle || state is DictationState.Inserted || state is DictationState.Recording

@Composable
internal fun terminalDictationAction(
    dictation: Dictation,
    engines: DictationEngines,
    state: DictationState,
): DictationAction {
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), dictation::start)
    val active by engines.active.collectAsStateWithLifecycle()
    val installation by active.model.installation.collectAsStateWithLifecycle()
    val phononInstallation by engines.phonon.model.installation.collectAsStateWithLifecycle()
    var setupPrompt by rememberSaveable(stateSaver = SetupPromptSaver) {
        mutableStateOf<SetupPromptState>(SetupPromptState.Closed)
    }
    LaunchedEffect(active.info.id, installation) {
        setupPrompt = reduceSetupPrompt(setupPrompt, SetupPromptEvent.ActiveEngineChanged(active.info.id))
        if (installation == ModelInstallation.Installed) {
            setupPrompt = reduceSetupPrompt(setupPrompt, SetupPromptEvent.Installed(active.info.id))
        }
    }
    val pickArchive = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { archive ->
        val target = (setupPrompt as? SetupPromptState.PickingArchive)?.engineId
        setupPrompt = reduceSetupPrompt(setupPrompt, SetupPromptEvent.ArchiveResult(active.info.id))
        if (archive != null && target != null) {
            engines.install(target, archive)
        }
    }

    when (state) {
        DictationState.Idle, is DictationState.Inserted -> ModelSetupDialog(
            engine = active,
            installation = installation,
            offerSetup = (setupPrompt as? SetupPromptState.Offered)?.engineId == active.info.id,
            onDownload = { engines.install(active.info.id) },
            onImport = {
                setupPrompt = reduceSetupPrompt(setupPrompt, SetupPromptEvent.StartImport)
                try {
                    pickArchive.launch(arrayOf("*/*"))
                } catch (_: ActivityNotFoundException) {
                    setupPrompt = reduceSetupPrompt(setupPrompt, SetupPromptEvent.ArchiveResult(active.info.id))
                }
            },
            onDismiss = {
                setupPrompt = reduceSetupPrompt(setupPrompt, SetupPromptEvent.Dismiss)
                engines.dismissFailure(active.info.id)
            },
            onCancel = {
                setupPrompt = reduceSetupPrompt(setupPrompt, SetupPromptEvent.Dismiss)
                engines.cancelInstall(active.info.id)
            },
            onUseDefault = {
                setupPrompt = reduceSetupPrompt(setupPrompt, SetupPromptEvent.Dismiss)
                engines.useDefault()
            },
        )
        DictationState.PermissionDenied -> AlertDialog(
            onDismissRequest = dictation::cancel,
            title = { Text("Microphone access") },
            text = { Text("Allow microphone access for Ghost Terminal in Android settings to dictate.") },
            confirmButton = {
                TextButton(onClick = {
                    dictation.cancel()
                    context.startActivity(appPermissionSettings(context))
                }) { Text("Open settings") }
            },
            dismissButton = { TextButton(onClick = dictation::cancel) { Text("Cancel") } },
        )
        else -> Unit
    }

    return DictationAction(
        trigger = {
            when {
                state is DictationState.Recording -> dictation.stop()
                state != DictationState.Idle && state !is DictationState.Inserted -> Unit
                installation != ModelInstallation.Installed ->
                    setupPrompt = reduceSetupPrompt(setupPrompt, SetupPromptEvent.Open(active.info.id))
                PermissionGrant.Microphone.granted(context) -> dictation.start(granted = true)
                else -> PermissionGrant.Microphone.launch({ permission.launch(it.single()) }, context::startActivity)
            }
        },
        covered = isDictationModalOpen(state, installation, setupPrompt, active.info.id),
        fallbackEngineLabel = active.info.shortLabel,
        fallbackEngineOptional = active.info.optional,
        phononInstalled = phononInstallation is ModelInstallation.Installed,
        onUsePhonon = {
            dictation.cancel()
            engines.useDefault()
        },
    )
}

@Composable
internal fun DictationButton(
    state: DictationState,
    label: String?,
    description: String?,
    onClick: () -> Unit,
) {
    val recording = state is DictationState.Recording
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(width = 42.dp, height = 40.dp),
        enabled = isDictationButtonEnabled(state),
    ) {
        if (state == DictationState.Starting) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp))
        } else if (label != null) {
            // The file gave this key a label, so it is the key; the shipped icon is the default.
            Text(
                label,
                modifier = Modifier.semantics {
                    if (description != null) contentDescription = description
                    if (recording) stateDescription = "Recording"
                },
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                maxLines = 1,
                color = if (recording) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
        } else {
            Icon(
                painterResource(if (recording) R.drawable.ic_dictation_stop else R.drawable.ic_dictation_mic),
                contentDescription = dictationDescription(description, recording),
                tint = if (recording) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
internal fun DictationDock(
    dictation: Dictation,
    state: DictationState,
    action: DictationAction,
    backEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    var slot by remember { mutableStateOf<DockSlot>(DockSlot.Hidden) }
    val resolved = advanceDockSlot(slot, state)
    SideEffect { if (slot != resolved) slot = resolved }
    val visible = resolved is DockSlot.Active
    val dismissible = state is DictationState.Review ||
        state is DictationState.Failure ||
        (state is DictationState.Saving && state.failed)
    BackHandler(enabled = backEnabled && dismissible) { dictation.cancel() }

    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(tween(90)) + slideInVertically(tween(110)) { it / 4 },
        exit = fadeOut(tween(90)) + slideOutVertically(tween(90)) { it / 4 },
    ) {
        DisposableEffect(Unit) {
            onDispose { slot = finishDockExit(slot) }
        }
        val shown = when (resolved) {
            is DockSlot.Active -> resolved.state
            is DockSlot.Exiting -> resolved.frozen
            DockSlot.Hidden -> return@AnimatedVisibility
        }
        DictationDockCard(dictation, shown, action, interactive = visible)
    }
}

@Composable
private fun DictationDockCard(
    dictation: Dictation,
    state: DictationState,
    action: DictationAction,
    interactive: Boolean,
) {
    val engine = resolveDockEngine(
        state = state,
        fallbackLabel = action.fallbackEngineLabel,
        fallbackOptional = action.fallbackEngineOptional,
        phononInstalled = action.phononInstalled,
    )
    val borderColor by animateColorAsState(
        targetValue = dockBorderColor(state),
        animationSpec = tween(140),
        label = "dictation-dock-border-color",
    )
    val borderWidth by animateDpAsState(
        targetValue = dockBorderWidth(state),
        animationSpec = tween(140),
        label = "dictation-dock-border-width",
    )
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 520.dp)
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .animateContentSize(animationSpec = tween(110))
            .consumeDockPointerEvents(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shadowElevation = 6.dp,
        border = BorderStroke(borderWidth, borderColor),
    ) {
        when (state) {
            is DictationState.Recording -> RecordingPill(state.transcript)
            is DictationState.Review -> ReviewDockContent(dictation, state, engine.label, interactive)
            is DictationState.Inserted -> InsertedDockContent(state.text)
            is DictationState.Failure -> FailureDockContent(
                dictation = dictation,
                state = state,
                engineLabel = engine.label,
                onUsePhonon = action.onUsePhonon.takeIf { engine.canFallBackToPhonon },
                interactive = interactive,
            )
            is DictationState.Saving -> if (state.failed) SaveRetryDockContent(dictation, interactive)
            else -> Unit
        }
    }
}

@Composable
private fun dockBorderColor(state: DictationState): Color = when {
    state is DictationState.Inserted -> DictationDoneGreen
    state is DictationState.Review && state.error != null -> MaterialTheme.colorScheme.error
    state is DictationState.Failure -> MaterialTheme.colorScheme.error
    state is DictationState.Saving && state.failed -> MaterialTheme.colorScheme.error
    state is DictationState.Review && state.tail == ReviewTail.ArmedInsert -> MaterialTheme.colorScheme.primary
    else -> MaterialTheme.colorScheme.outlineVariant
}

private fun dockBorderWidth(state: DictationState): Dp = when {
    state is DictationState.Inserted -> 1.5.dp
    state is DictationState.Review && state.error != null -> 1.5.dp
    state is DictationState.Failure -> 1.5.dp
    state is DictationState.Saving && state.failed -> 1.5.dp
    state is DictationState.Review && state.tail == ReviewTail.ArmedInsert -> 1.25.dp
    else -> 1.dp
}

private fun Modifier.consumeDockPointerEvents(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Main)
            event.changes.forEach { it.consume() }
        }
    }
}

@Composable
private fun RecordingPill(transcript: String) {
    val snippet = if (transcript.length > LIVE_TRANSCRIPT_LIMIT) {
        val tail = transcript.takeLast(LIVE_TRANSCRIPT_LIMIT)
        tail.substringAfter(' ', tail)
    } else {
        transcript
    }
    Text(
        text = snippet,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun ReviewDockContent(
    dictation: Dictation,
    state: DictationState.Review,
    engineLabel: String,
    interactive: Boolean,
) {
    var cuePhase by remember(state.draft.id, state.tail) {
        mutableStateOf(decodingCueOnTail(state.tail))
    }
    LaunchedEffect(state.draft.id, state.tail) {
        if (cuePhase == DecodingCuePhase.GraceWaiting) {
            delay(DECODING_CUE_GRACE_MS)
            cuePhase = decodingCueOnGraceElapsed(cuePhase)
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = engineLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (cuePhase == DecodingCuePhase.Visible) {
                DottedWave(color = MaterialTheme.colorScheme.onSurfaceVariant, contentDescription = null)
            }
        }
        OutlinedTextField(
            value = state.text,
            onValueChange = { if (interactive) dictation.edit(it) },
            readOnly = !interactive,
            modifier = Modifier.fillMaxWidth(),
            minLines = 1,
            maxLines = 3,
            isError = state.error != null,
            textStyle = MaterialTheme.typography.bodyMedium,
            placeholder = if (state.text.isEmpty() && state.tail == ReviewTail.Decoding) {
                { Text("···", color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)) }
            } else null,
        )
        state.error?.let { failure ->
            Text(
                text = failure.message ?: "Could not insert the transcript.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = dictation::cancel,
                enabled = interactive,
                modifier = Modifier.sizeIn(minHeight = 44.dp),
            ) {
                Text("Discard", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(4.dp))
            InsertActionButton(state = state, interactive = interactive, onConfirm = dictation::confirm)
        }
    }
}

@Composable
private fun InsertActionButton(
    state: DictationState.Review,
    interactive: Boolean,
    onConfirm: () -> Unit,
) {
    val ui = insertButtonUi(state, interactive)
    TextButton(
        onClick = onConfirm,
        enabled = ui.enabled,
        modifier = Modifier.sizeIn(minWidth = 68.dp, minHeight = 44.dp),
    ) {
        AnimatedContent(
            targetState = ui,
            contentKey = { it::class },
            transitionSpec = {
                (fadeIn(tween(100)) + scaleIn(tween(100), initialScale = 0.92f)) togetherWith
                    (fadeOut(tween(90)) + scaleOut(tween(90), targetScale = 0.92f))
            },
            label = "dictation-insert-action",
        ) { current ->
            when (current) {
                InsertButtonUi.ArmedDots -> DottedWave(
                    color = MaterialTheme.colorScheme.primary,
                    contentDescription = "Inserting transcript",
                )
                is InsertButtonUi.Retry -> Text("Retry", color = MaterialTheme.colorScheme.error)
                is InsertButtonUi.Insert -> Text(
                    "Insert",
                    color = if (current.enabled) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                )
            }
        }
    }
}

@Composable
private fun DottedWave(color: Color, contentDescription: String?) {
    var step by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(DOT_TICK_MS)
            step = (step + 1) % 3
        }
    }
    val semanticsModifier = if (contentDescription != null) {
        Modifier.semantics { this.contentDescription = contentDescription }
    } else Modifier
    Row(
        modifier = semanticsModifier.widthIn(min = 36.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(3) { index ->
            val alpha by animateFloatAsState(
                targetValue = if (index == step) 1f else 0.3f,
                animationSpec = tween(140),
                label = "dictation-dot-$index",
            )
            Box(
                Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(color.copy(alpha = alpha)),
            )
        }
    }
}

@Composable
private fun InsertedDockContent(text: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = text,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = "✓ Done",
            style = MaterialTheme.typography.labelLarge,
            color = DictationDoneGreen,
            maxLines = 1,
        )
    }
}

@Composable
private fun FailureDockContent(
    dictation: Dictation,
    state: DictationState.Failure,
    engineLabel: String,
    onUsePhonon: (() -> Unit)?,
    interactive: Boolean,
) {
    val message = when (state) {
        is DictationState.Failure.NoSpeech -> "No speech detected."
        is DictationState.Failure.Transcription -> state.message ?: "Could not transcribe the recording."
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(engineLabel, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("Failed", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
        }
        Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        if (onUsePhonon != null) {
            Text(
                "Phonon 2.5 is installed and can take the next recording.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            if (onUsePhonon != null) {
                TextButton(
                    onClick = onUsePhonon,
                    enabled = interactive,
                    modifier = Modifier.sizeIn(minHeight = 44.dp),
                ) {
                    Text("Use Phonon 2.5", color = MaterialTheme.colorScheme.primary)
                }
            }
            TextButton(
                onClick = dictation::cancel,
                enabled = interactive,
                modifier = Modifier.sizeIn(minHeight = 44.dp),
            ) {
                Text("OK", color = MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}

@Composable
private fun SaveRetryDockContent(dictation: Dictation, interactive: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            "Correction not saved",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.error,
        )
        Text(
            "The transcript was inserted. Retry to save the correction.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(
                onClick = dictation::cancel,
                enabled = interactive,
                modifier = Modifier.sizeIn(minHeight = 44.dp),
            ) {
                Text("Close", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(
                onClick = dictation::confirm,
                enabled = interactive,
                modifier = Modifier.sizeIn(minHeight = 44.dp),
            ) {
                Text("Retry", color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
private fun ModelSetupDialog(
    engine: DictationEngine,
    installation: ModelInstallation,
    offerSetup: Boolean,
    onDownload: () -> Unit,
    onImport: () -> Unit,
    onDismiss: () -> Unit,
    onCancel: () -> Unit,
    onUseDefault: () -> Unit,
) {
    if (!offerSetup) return
    when (installation) {
        ModelInstallation.Installed -> Unit
        is ModelInstallation.Installing -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(installation.stage) },
            text = {
                Column {
                    ModelProgress(installation)
                    Text("Tap Dictate to check progress later.", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text("Hide") } },
            dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } },
        )
        ModelInstallation.Absent, is ModelInstallation.Failed -> {
            val failure = installation as? ModelInstallation.Failed
            AlertDialog(
                onDismissRequest = onDismiss,
                title = { Text(if (failure == null) engine.info.setupTitle else engine.info.installFailedTitle) },
                text = {
                    Column {
                        Text(failure?.message ?: engine.info.setupMessage)
                        TextButton(onClick = onImport) { Text("Install from file") }
                        if (engine.info.optional) {
                            TextButton(onClick = onUseDefault) { Text("Use Phonon 2.5") }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = onDownload) {
                        Text(if (failure == null) engine.info.downloadAction else engine.info.retryAction)
                    }
                },
                dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
            )
        }
    }
}
