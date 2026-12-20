package dev.local.ghostterm.ui.workspace

import android.os.Bundle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.coroutineScope
import androidx.lifecycle.withStarted
import dev.local.ghostterm.core.Control
import dev.local.ghostterm.core.DistroState
import dev.local.ghostterm.core.Distros
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.core.Feedback
import dev.local.ghostterm.core.Mission
import dev.local.ghostterm.core.SessionId
import dev.local.ghostterm.core.SessionInfo
import dev.local.ghostterm.core.Sessions
import dev.local.ghostterm.io.AppDispatchers
import dev.local.ghostterm.runtime.PhoneStorage
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal enum class WorkspaceTab { Sessions, Distros, Control, Config, Dictation }

internal data class RenameSession(val id: SessionId, val name: String)

internal data class WorkspaceState(
    val sessions: List<SessionInfo>,
    val distros: Map<Environment, DistroState>,
    val token: String?,
    val tab: WorkspaceTab,
    val selected: SessionId?,
    val keyboardSession: SessionId?,
    val fullscreen: Boolean,
    val fontSize: Float,
    val mountPhone: Boolean,
    val phonePermission: Boolean,
    val askForPhoneStorage: Boolean,
    val openAfterStorageRequest: Boolean,
    val openedOnLaunch: Boolean,
    val pinned: Set<SessionId> = emptySet(),
    val confirmClose: SessionId? = null,
    val choosing: Boolean = false,
    val rename: RenameSession? = null,
    val revealToken: Boolean = false,
    val allowNormalization: Boolean = false,
) {
    fun session(id: SessionId?) = sessions.find { it.id == id }

    val pendingRename get() = rename?.takeIf { session(it.id) != null }
    val pendingClose get() = session(confirmClose)
    val running get() = sessions.drawerRunning(current?.id)
    val count get() = sessions.size

    fun neighbor(delta: Int): SessionId? {
        val ordered = sessions.sortedBy { it.id !in pinned }
        return ordered.getOrNull(ordered.indexOfFirst { it.id == current?.id } + delta)?.id
    }

    val current: SessionInfo? get() = sessions.firstOrNull { it.id == selected }
        ?: sessions.firstOrNull()

    fun withSessions(active: List<SessionInfo>): WorkspaceState {
        val ids = active.mapTo(mutableSetOf()) { it.id }
        return copy(
            sessions = active,
            selected = selected?.takeIf { it in ids },
            keyboardSession = keyboardSession?.takeIf { it in ids },
            pinned = pinned.intersect(ids),
            confirmClose = confirmClose?.takeIf { it in ids },
            rename = rename?.takeIf { it.id in ids },
            fullscreen = fullscreen && active.isNotEmpty(),
        )
    }

    fun distro(environment: Environment): DistroState = distros[environment] ?: DistroState.Absent
}

internal val DistroState.hasShell: Boolean
    get() = when (this) {
        DistroState.Absent, is DistroState.Installing -> false
        is DistroState.Failed -> installed
        DistroState.NeedsSetup, is DistroState.SettingUp, DistroState.Ready -> true
    }

internal val DistroState.hasUnconfiguredShell: Boolean
    get() = this == DistroState.NeedsSetup || this is DistroState.Failed && installed && !isReady

internal class Workspace(
    private val sessions: Sessions,
    private val distros: Distros,
    private val control: Control,
    private val phoneStorage: PhoneStorage,
    private val keepRunning: () -> Unit,
    private val launchStoragePermission: () -> Unit,
    private val lifecycle: Lifecycle,
    saved: Bundle?,
    private val setups: SetupRequests,
    dispatchers: AppDispatchers,
    initialFontSize: Float = 13f,
    private val saveFontSize: (Float) -> Unit = {},
) {
    val workspaceFeedback: Feedback get() = setups.workspaceFeedback
    val managementFeedback: Feedback get() = setups.managementFeedback

    fun activeFeedback(): Feedback =
        if (state.value.tab == WorkspaceTab.Distros || state.value.tab == WorkspaceTab.Control) {
            managementFeedback
        } else {
            workspaceFeedback
        }

    private val scope = lifecycle.coroutineScope
    private val mutableState = MutableStateFlow(WorkspaceState(
        sessions = sessions.list.value,
        distros = distros.states.value,
        token = control.token.value,
        allowNormalization = control.allowNormalization,
        tab = WorkspaceTab.entries.firstOrNull { it.name == saved?.getString("tab") } ?: WorkspaceTab.Sessions,
        selected = saved?.getString("session")?.let(::SessionId),
        keyboardSession = saved?.getString("keyboard")?.let(::SessionId),
        fullscreen = saved?.getBoolean("fullscreen") ?: false,
        fontSize = (saved?.getFloat("fontSize", initialFontSize) ?: initialFontSize).takeIf { it in 7f..26f } ?: 13f,
        mountPhone = phoneStorage.mountEnabled,
        phonePermission = phoneStorage.hasPermission(),
        askForPhoneStorage = saved?.getBoolean("storagePrompt") ?: false,
        openAfterStorageRequest = saved?.getBoolean("storageResult") ?: false,
        pinned = saved?.getStringArrayList("pins").orEmpty().map(::SessionId).toSet(),
        openedOnLaunch = saved?.getBoolean("openedOnLaunch") ?: false,
    ))
    private val state = mutableState.asStateFlow()

    init {
        setups.restore(saved, distros, activeFeedback())
        setups.deliver(lifecycle, ::open)
        scope.launch {
            combine(sessions.list, distros.states, control.token) { active, installed, token ->
                Triple(active, installed, token)
            }.collect { (active, installed, token) ->
                mutableState.update {
                    it.withSessions(active).copy(
                        distros = installed, token = token, revealToken = it.revealToken && token != null,
                        allowNormalization = control.allowNormalization,
                    )
                }
            }
        }
    }

    fun observe() = state

    fun save(): Bundle = state.value.run {
        Bundle().apply {
            putStringArrayList("pins", ArrayList(pinned.map { it.value }))
            putString("tab", tab.name)
            putString("session", selected?.value)
            putString("keyboard", keyboardSession?.value)
            putBoolean("fullscreen", fullscreen)
            putFloat("fontSize", fontSize)
            putBoolean("storagePrompt", askForPhoneStorage)
            putBoolean("storageResult", openAfterStorageRequest)
            setups.save(this)
            putBoolean("openedOnLaunch", openedOnLaunch)
        }
    }

    suspend fun enter() = lifecycle.withStarted {
        val snapshot = state.value
        if (!snapshot.openedOnLaunch) {
            mutableState.update { it.copy(openedOnLaunch = true) }
            if (distros.states.value[Environment.Alpine]?.isReady == true &&
                sessions.list.value.isEmpty() && snapshot.tab == WorkspaceTab.Sessions
            ) {
                if (!snapshot.openAfterStorageRequest) openLogin(Environment.Alpine, showKeyboard = false)
            }
        }
    }

    fun show(tab: WorkspaceTab) {
        mutableState.update { it.copy(tab = tab) }
    }

    /** Selecting a session never leaves fullscreen: switching or exiting are separate gestures. */
    fun select(id: SessionId) {
        mutableState.update { it.copy(selected = id, keyboardSession = null) }
    }

    fun setFullscreen(fullscreen: Boolean) {
        mutableState.update { it.copy(fullscreen = fullscreen) }
    }

    fun open(environment: Environment) = openLogin(environment, showKeyboard = environment == Environment.Alpine)

    private fun openLogin(environment: Environment, showKeyboard: Boolean) {
        if (environment == Environment.Alpine && phoneStorage.needsFirstPrompt) {
            mutableState.update { it.copy(askForPhoneStorage = true) }
        } else {
            openShell(environment, showKeyboard = showKeyboard)
        }
    }

    /** Open the SSH listener of one guest; the command and port are the runtime's. */
    fun openSsh(environment: Environment) = openShell(environment, Mission.ServeSsh, showKeyboard = false)

    fun reopen(info: SessionInfo, duplicate: Boolean = false) = workspaceFeedback.perform("Operation failed.") {
        keepRunning()
        val title = if (duplicate) null else info.title
        val id = sessions.open(info.environment, title = title, command = info.command)
        val showKeyboard = info.environment == Environment.Alpine
        mutableState.update {
            it.copy(
                tab = WorkspaceTab.Sessions,
                selected = id,
                keyboardSession = id.takeIf { showKeyboard },
            )
        }
    }

    private fun openShell(
        environment: Environment,
        mission: Mission = Mission.LoginShell,
        showKeyboard: Boolean = environment == Environment.Alpine,
    ) = activeFeedback().perform("Operation failed.") {
        keepRunning()
        val id = sessions.open(environment, mission = mission)
        mutableState.update {
            it.copy(
                tab = WorkspaceTab.Sessions,
                selected = id,
                keyboardSession = id.takeIf { showKeyboard },
            )
        }
    }

    fun setup(environment: Environment, rerun: Boolean = false) {
        val targetFeedback = activeFeedback()
        targetFeedback.perform("Operation failed.") {
            keepRunning()
            setups.start(environment, rerun, distros, targetFeedback)
        }
    }

    fun cancelSetup(environment: Environment) = setups.cancel(environment, distros)

    fun attach(id: SessionId) = try {
        sessions.attach(id)
    } catch (_: NoSuchElementException) {
        null
    }

    fun sessionActions() = switcher

    private val switcher = SessionActions(sessions, mutableState, scope, dispatchers.io, ::attach)

    fun keyboardRequested() {
        mutableState.update { it.copy(keyboardSession = null) }
    }

    fun resizeFont(fontSize: Float) {
        if (fontSize !in 7f..26f || state.value.fontSize == fontSize) return
        mutableState.update { it.copy(fontSize = fontSize) }
        saveFontSize(fontSize)
    }

    fun rename(session: SessionInfo) {
        mutableState.update { it.copy(rename = RenameSession(session.id, session.title)) }
    }

    fun editName(name: String) {
        mutableState.update { it.copy(rename = it.rename?.copy(name = name)) }
    }

    fun dismissRename() {
        mutableState.update { it.copy(rename = null) }
    }

    fun saveName() = workspaceFeedback.perform("Operation failed.") {
        val request = state.value.rename ?: return@perform
        sessions.rename(request.id, request.name)
        dismissRename()
    }

    fun mountPhone(enabled: Boolean) {
        phoneStorage.mountEnabled = enabled
        mutableState.update { it.copy(mountPhone = enabled) }
    }

    fun refreshPhonePermission() {
        mutableState.update { it.copy(phonePermission = phoneStorage.hasPermission()) }
    }

    fun requestPhoneStorage(openAlpineAfter: Boolean) {
        phoneStorage.markPrompted()
        mutableState.update { it.copy(askForPhoneStorage = false, openAfterStorageRequest = openAlpineAfter) }
        launchStoragePermission()
    }

    fun storageRequestFinished() {
        refreshPhonePermission()
        if (state.value.openAfterStorageRequest) {
            mutableState.update { it.copy(openAfterStorageRequest = false) }
            openShell(Environment.Alpine)
        }
    }

    fun continueWithoutStorage() {
        mutableState.update { it.copy(askForPhoneStorage = false) }
        phoneStorage.markPrompted()
        openShell(Environment.Alpine)
    }

    fun enableControl() = managementFeedback.perform("Operation failed.") {
        keepRunning()
        control.enable()
    }

    fun setNormalization(enabled: Boolean) {
        control.allowNormalization = enabled
        mutableState.update { it.copy(allowNormalization = control.allowNormalization) }
    }

    fun disableControl() {
        mutableState.update { it.copy(revealToken = false) }
        control.disable()
    }

    fun toggleTokenReveal() {
        mutableState.update { it.copy(revealToken = !it.revealToken) }
    }
}

/**
 * The distro store installs Linux. Owns the [workspaceFeedback] and [managementFeedback]
 * queues so action feedback survives Activity rotation while closing cleanly in [onCleared].
 */
internal class SetupRequests : ViewModel() {
    val workspaceFeedback = Feedback(parentScope = viewModelScope)
    val managementFeedback = Feedback(parentScope = viewModelScope)
    private val jobs = mutableMapOf<Environment, Job>()
    private val pending = mutableSetOf<Environment>()
    private val ready = MutableStateFlow(emptySet<Environment>())
    private var restored = false

    fun restore(saved: Bundle?, distros: Distros, feedback: Feedback) {
        if (restored) return
        restored = true
        val names = saved?.getStringArrayList("pendingDistros") ?: return
        Environment.entries.filter { it.name in names }.forEach { environment ->
            when (distros.states.value[environment]) {
                DistroState.Ready -> ready.value += environment
                is DistroState.Installing, is DistroState.SettingUp -> start(environment, false, distros, feedback)
                else -> Unit
            }
        }
    }

    fun save(bundle: Bundle) {
        bundle.putStringArrayList("pendingDistros", ArrayList((pending + ready.value).map(Environment::name)))
    }

    fun start(environment: Environment, rerun: Boolean, distros: Distros, feedback: Feedback) {
        if (environment in jobs || environment in ready.value) return
        if (!rerun) pending += environment
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                feedback.perform("Operation failed.") {
                    val result = distros.ready(environment, rerunSetup = rerun)
                    if (result == DistroState.Ready && !rerun) ready.value += environment
                }
            } finally {
                pending -= environment
                jobs.remove(environment)
            }
        }
        jobs[environment] = job
        job.start()
    }

    fun deliver(lifecycle: Lifecycle, open: (Environment) -> Unit) {
        lifecycle.coroutineScope.launch {
            ready.collect { results ->
                if (results.isNotEmpty()) lifecycle.withStarted {
                    results.forEach { if (consume(it)) open(it) }
                }
            }
        }
    }

    private fun consume(environment: Environment): Boolean {
        if (environment !in ready.value) return false
        ready.value -= environment
        return true
    }

    fun cancel(environment: Environment, distros: Distros) {
        consume(environment)
        jobs[environment]?.cancel()
        distros.cancel(environment)
    }

    override fun onCleared() {
        workspaceFeedback.close()
        managementFeedback.close()
        super.onCleared()
    }
}
