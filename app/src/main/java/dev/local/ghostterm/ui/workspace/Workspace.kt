package dev.local.ghostterm.ui.workspace

import android.os.Bundle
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
import dev.local.ghostterm.runtime.PhoneStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal enum class WorkspaceTab { Sessions, Distros, Control, Config }

internal data class RenameSession(val id: SessionId, val name: String)

internal data class WorkspaceState(
    val sessions: List<SessionInfo>,
    val distros: Map<Environment, DistroState>,
    val token: String?,
    val tab: WorkspaceTab,
    val selected: SessionId?,
    val keyboardSession: SessionId?,
    val fullscreen: Boolean,
    val drawerOpen: Boolean,
    val fontSize: Float,
    val mountPhone: Boolean,
    val phonePermission: Boolean,
    val askForPhoneStorage: Boolean,
    val openAfterStorageRequest: Boolean,
    val openAfterSetup: Set<Environment>,
    val openedOnLaunch: Boolean,
    val pinned: Set<SessionId> = emptySet(),
    val confirmClose: SessionId? = null,
    val choosing: Boolean = false,
    val rename: RenameSession? = null,
    val revealToken: Boolean = false,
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
            drawerOpen = drawerOpen && active.isNotEmpty(),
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
    private val feedback: Feedback,
    private val keepRunning: () -> Unit,
    private val launchStoragePermission: () -> Unit,
    private val lifecycle: Lifecycle,
    saved: Bundle?,
) {
    private val scope = lifecycle.coroutineScope
    private val mutableState = MutableStateFlow(WorkspaceState(
        sessions = sessions.list.value,
        distros = distros.states.value,
        token = control.token.value,
        tab = WorkspaceTab.entries.firstOrNull { it.name == saved?.getString("tab") } ?: WorkspaceTab.Sessions,
        selected = saved?.getString("session")?.let(::SessionId),
        keyboardSession = saved?.getString("keyboard")?.let(::SessionId),
        fullscreen = saved?.getBoolean("fullscreen") ?: false,
        drawerOpen = false,
        fontSize = saved?.getFloat("fontSize", 13f) ?: 13f,
        mountPhone = phoneStorage.mountEnabled,
        phonePermission = phoneStorage.hasPermission(),
        askForPhoneStorage = saved?.getBoolean("storagePrompt") ?: false,
        openAfterStorageRequest = saved?.getBoolean("storageResult") ?: false,
        openAfterSetup = saved?.getStringArrayList("pendingDistros").orEmpty()
            .mapNotNull { name -> Environment.entries.firstOrNull { it.name == name } }.toSet(),
        openedOnLaunch = saved?.getBoolean("openedOnLaunch") ?: false,
    ))
    private val state = mutableState.asStateFlow()
    private val setupJobs = mutableMapOf<Environment, Job>()

    init {
        scope.launch {
            combine(sessions.list, distros.states, control.token) { active, installed, token ->
                Triple(active, installed, token)
            }.collect { (active, installed, token) ->
                mutableState.update {
                    it.withSessions(active).copy(distros = installed, token = token, revealToken = it.revealToken && token != null)
                }
            }
        }
    }

    fun observe() = state

    fun save(): Bundle = state.value.run {
        Bundle().apply {
            putString("tab", tab.name)
            putString("session", selected?.value)
            putString("keyboard", keyboardSession?.value)
            putBoolean("fullscreen", fullscreen)
            putFloat("fontSize", fontSize)
            putBoolean("storagePrompt", askForPhoneStorage)
            putBoolean("storageResult", openAfterStorageRequest)
            putStringArrayList("pendingDistros", ArrayList(openAfterSetup.map(Environment::name)))
            putBoolean("openedOnLaunch", openedOnLaunch)
        }
    }

    suspend fun enter() = lifecycle.withStarted {
        val snapshot = state.value
        snapshot.openAfterSetup.forEach { environment ->
            when (distros.states.value[environment]) {
                DistroState.Ready -> completeSetup(environment, DistroState.Ready)
                is DistroState.Installing, is DistroState.SettingUp -> startSetup(environment, openWhenDone = true)
                else -> setOpenAfterSetup(environment, false)
            }
        }
        if (!snapshot.openedOnLaunch) {
            mutableState.update { it.copy(openedOnLaunch = true) }
            if (distros.states.value[Environment.Alpine]?.isReady == true &&
                sessions.list.value.isEmpty() && snapshot.tab == WorkspaceTab.Sessions
            ) {
                openShell(Environment.Alpine, showKeyboard = false)
            }
        }
    }

    fun show(tab: WorkspaceTab) {
        mutableState.update { it.copy(tab = tab, fullscreen = false, drawerOpen = false) }
    }

    /** Selecting a session never leaves fullscreen: switching or exiting are separate gestures. */
    fun select(id: SessionId) {
        mutableState.update { it.copy(selected = id, keyboardSession = null) }
    }

    /** Transient: the sheet's own animation owns the value, and the terminal reacts to it. */
    fun setDrawerOpen(open: Boolean) {
        mutableState.update { it.copy(drawerOpen = open) }
    }

    fun setFullscreen(fullscreen: Boolean) {
        mutableState.update { it.copy(fullscreen = fullscreen) }
    }

    fun open(environment: Environment) {
        if (environment == Environment.Alpine && phoneStorage.needsFirstPrompt) {
            mutableState.update { it.copy(askForPhoneStorage = true) }
        } else {
            openShell(environment)
        }
    }

    /** Open the SSH listener of one guest; the command and port are the runtime's. */
    fun openSsh(environment: Environment) = openShell(environment, Mission.ServeSsh, showKeyboard = false)

    fun reopen(info: SessionInfo, duplicate: Boolean = false) = feedback.perform("Operation failed.") {
        keepRunning()
        val title = if (duplicate) null else info.title
        val id = sessions.open(info.environment, title = title, command = info.command)
        val showKeyboard = info.environment == Environment.Alpine
        mutableState.update {
            it.copy(
                tab = WorkspaceTab.Sessions,
                drawerOpen = false,
                selected = id,
                keyboardSession = id.takeIf { showKeyboard },
            )
        }
    }

    private fun openShell(
        environment: Environment,
        mission: Mission = Mission.LoginShell,
        showKeyboard: Boolean = environment == Environment.Alpine,
    ) = feedback.perform("Operation failed.") {
        keepRunning()
        val id = sessions.open(environment, mission = mission)
        mutableState.update {
            it.copy(
                tab = WorkspaceTab.Sessions,
                drawerOpen = false,
                selected = id,
                keyboardSession = id.takeIf { showKeyboard },
            )
        }
    }

    fun setup(environment: Environment, rerun: Boolean = false) {
        feedback.perform("Operation failed.") {
            keepRunning()
            startSetup(environment, openWhenDone = !rerun, rerun = rerun)
        }
    }

    private fun startSetup(environment: Environment, openWhenDone: Boolean, rerun: Boolean = false) {
        if (setupJobs[environment]?.isActive == true) return
        setOpenAfterSetup(environment, openWhenDone)
        setupJobs[environment] = scope.launch {
            try {
                val result = distros.ready(environment, rerunSetup = rerun)
                lifecycle.withStarted { completeSetup(environment, result) }
            } catch (cancelled: CancellationException) {
                if (currentCoroutineContext().isActive) setOpenAfterSetup(environment, false)
                throw cancelled
            } catch (failure: Exception) {
                setOpenAfterSetup(environment, false)
                feedback.report(failure.message ?: "Operation failed.")
            }
        }
    }

    private fun completeSetup(environment: Environment, result: DistroState) {
        if (environment !in state.value.openAfterSetup) return
        setOpenAfterSetup(environment, false)
        if (result == DistroState.Ready) openShell(environment)
    }

    private fun setOpenAfterSetup(environment: Environment, pending: Boolean) {
        mutableState.update {
            val requests = if (pending) it.openAfterSetup + environment else it.openAfterSetup - environment
            it.copy(openAfterSetup = requests)
        }
    }

    fun cancelSetup(environment: Environment) {
        setOpenAfterSetup(environment, false)
        setupJobs.remove(environment)?.cancel()
        distros.cancel(environment)
    }

    fun attach(id: SessionId) = try {
        sessions.attach(id)
    } catch (_: NoSuchElementException) {
        null
    }

    fun sessionActions() = switcher

    private val switcher = SessionActions(sessions, mutableState, scope, ::attach)

    fun keyboardRequested() {
        mutableState.update { it.copy(keyboardSession = null) }
    }

    fun resizeFont(fontSize: Float) {
        mutableState.update { it.copy(fontSize = fontSize) }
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

    fun saveName() = feedback.perform("Operation failed.") {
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

    fun enableControl() = feedback.perform("Operation failed.") {
        keepRunning()
        control.enable()
    }

    fun disableControl() {
        mutableState.update { it.copy(revealToken = false) }
        control.disable()
    }

    fun toggleTokenReveal() {
        mutableState.update { it.copy(revealToken = !it.revealToken) }
    }
}
