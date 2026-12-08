package dev.local.ghostterm.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.TerminalApp
import dev.local.ghostterm.TerminalService
import dev.local.ghostterm.bridge.CatalogBridgeService
import dev.local.ghostterm.control.ControlServer
import dev.local.ghostterm.core.*
import dev.local.ghostterm.runtime.AlpineSetup
import dev.local.ghostterm.runtime.PhoneStorage

class MainActivity : ComponentActivity() {
    private val terminal get() = application as TerminalApp
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private val clipboard get() = getSystemService(ClipboardManager::class.java)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Color(0xff9fe4ca), onPrimary = Color(0xff143b31),
                primaryContainer = Color(0xff29423b), onPrimaryContainer = Color(0xffc8ede1),
                background = Color(0xff101214), surface = Color(0xff181b1d),
                surfaceVariant = Color(0xff263034), onSurfaceVariant = Color(0xffbbc9c9),
                surfaceContainerLow = Color(0xff171c20), surfaceContainerHigh = Color(0xff232b30),
                onBackground = Color(0xffeaf0ee), onSurface = Color(0xffeaf0ee),
            )) {
                Surface(Modifier.fillMaxSize()) { Workspace() }
            }
        }
    }

    private fun keepRunning() {
        startForegroundService(Intent(this, TerminalService::class.java))
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            val preferences = getPreferences(MODE_PRIVATE)
            if (!preferences.getBoolean("askedForSessionNotifications", false)) {
                preferences.edit().putBoolean("askedForSessionNotifications", true).apply()
                notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Workspace() {
        val sessions by terminal.sessions.list.collectAsStateWithLifecycle()
        val installs by terminal.distros.installations.collectAsStateWithLifecycle()
        val alpineSetup by terminal.alpineSetup.status.collectAsStateWithLifecycle()
        val alpineReady = alpineSetup == AlpineSetup.Status.Ready || terminal.alpineSetup.hasCompleted
        val token by terminal.control.token.collectAsStateWithLifecycle()
        var tab by rememberSaveable { mutableStateOf("Sessions") }
        var selected by rememberSaveable { mutableStateOf<String?>(null) }
        var showSessions by rememberSaveable { mutableStateOf(false) }
        var keyboardSession by rememberSaveable { mutableStateOf<String?>(null) }
        val current = sessions.firstOrNull { it.id.value == selected }
            ?: sessions.firstOrNull { it.exitCode == null }
            ?: sessions.firstOrNull()
        BackHandler(enabled = tab != "Sessions") { tab = "Sessions" }
        var renaming by remember { mutableStateOf<SessionInfo?>(null) }
        var openingAfterInstall by rememberSaveable { mutableStateOf<String?>(null) }
        var openingAlpineAfterSetup by rememberSaveable { mutableStateOf(false) }
        var openedOnLaunch by rememberSaveable { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        var fontSize by rememberSaveable { mutableStateOf(13f) }
        var revealToken by remember { mutableStateOf(false) }
        val phoneStorage = terminal.phoneStorage
        var mountPhone by remember { mutableStateOf(phoneStorage.mountEnabled) }
        var phonePermission by remember { mutableStateOf(phoneStorage.hasPermission()) }
        var askForPhoneStorage by rememberSaveable { mutableStateOf(false) }
        var openAlpineAfterStorageRequest by rememberSaveable { mutableStateOf(false) }

        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
            phonePermission = phoneStorage.hasPermission()
        }

        fun perform(action: () -> Unit) {
            runCatching(action).onFailure { error = it.message ?: "Operation failed." }
        }
        fun openSession(showKeyboard: Boolean = false, create: () -> SessionId) = perform {
            keepRunning()
            val id = create().value
            selected = id
            keyboardSession = id.takeIf { showKeyboard }
            showSessions = false
            tab = "Sessions"
        }

        fun openShell(environment: Environment, showKeyboard: Boolean = environment == Environment.Alpine) =
            openSession(showKeyboard) { terminal.sessions.open(environment) }

        fun setupAlpine(openWhenDone: Boolean) = perform {
            keepRunning()
            terminal.alpineSetup.start()
            openingAlpineAfterSetup = openWhenDone
        }

        fun storageRequestFinished() {
            phonePermission = phoneStorage.hasPermission()
            if (openAlpineAfterStorageRequest) {
                openAlpineAfterStorageRequest = false
                openShell(Environment.Alpine)
            }
        }

        val allFilesAccess = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            storageRequestFinished()
        }
        val legacyStorageAccess = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            storageRequestFinished()
        }

        fun requestPhoneStorage(openAlpineAfter: Boolean) {
            phoneStorage.markPrompted()
            openAlpineAfterStorageRequest = openAlpineAfter
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val settings = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.fromParts("package", packageName, null))
                    try {
                        allFilesAccess.launch(settings)
                    } catch (_: ActivityNotFoundException) {
                        allFilesAccess.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                } else {
                    legacyStorageAccess.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
                }
            } catch (_: ActivityNotFoundException) {
                storageRequestFinished()
                error = "Android storage settings are unavailable."
            }
        }

        fun open(environment: Environment) {
            if (environment == Environment.Alpine && phoneStorage.needsFirstPrompt) {
                askForPhoneStorage = true
            } else {
                openShell(environment)
            }
        }

        LaunchedEffect(installs, openingAfterInstall) {
            val environment = Environment.entries.firstOrNull { it.name == openingAfterInstall } ?: return@LaunchedEffect
            when (installs[environment]) {
                Installation.Installed -> {
                    openingAfterInstall = null
                    open(environment)
                }
                is Installation.Failed, Installation.Absent -> openingAfterInstall = null
                else -> Unit
            }
        }

        LaunchedEffect(alpineSetup, openingAlpineAfterSetup) {
            if (openingAlpineAfterSetup) {
                when (alpineSetup) {
                    AlpineSetup.Status.Ready -> {
                        openingAlpineAfterSetup = false
                        openShell(Environment.Alpine)
                    }
                    AlpineSetup.Status.Required, is AlpineSetup.Status.Failed -> openingAlpineAfterSetup = false
                    is AlpineSetup.Status.Working -> Unit
                }
            }
        }

        LaunchedEffect(Unit) {
            if (!openedOnLaunch) {
                openedOnLaunch = true
                if (alpineReady && sessions.isEmpty() && tab == "Sessions") {
                    openShell(Environment.Alpine, showKeyboard = false)
                }
            }
        }

        val alpineControls: @Composable () -> Unit = {
            AlpineSetupControls(
                setup = if (alpineReady) AlpineSetup.Status.Ready else alpineSetup,
                installation = installs[Environment.Alpine],
                onSetup = { setupAlpine(openWhenDone = true) },
                onCancel = terminal.alpineSetup::cancel,
                onOpen = { open(Environment.Alpine) },
                onSsh = { openSession(create = terminal::connectAlpineSsh) },
            )
        }
        val showTerminal = tab == "Sessions" && current != null
        val workspace = if (showTerminal) Modifier else Modifier.safeDrawingPadding().imePadding()
        val errorBanner: @Composable () -> Unit = {
            error?.let { message ->
                Row(
                    Modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(message, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { error = null }) { Text("Dismiss") }
                }
            }
        }
        Column(Modifier.fillMaxSize().then(workspace)) {
            if (tab != "Sessions") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { tab = "Sessions" }) { Text("‹ Terminal") }
                    Text(tab, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 8.dp))
                }
            }
            if (!showTerminal) errorBanner()

            when (tab) {
                "Distros" -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Card {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(Environment.Alpine.label, style = MaterialTheme.typography.titleLarge)
                            alpineControls()
                            PhoneStorageControls(
                                enabled = mountPhone,
                                hasPermission = phonePermission,
                                onToggle = {
                                    phoneStorage.mountEnabled = it
                                    mountPhone = it
                                },
                                onGrant = { requestPhoneStorage(openAlpineAfter = false) },
                            )
                        }
                    }
                    installs[Environment.Ubuntu]?.let { status ->
                        DistroCard(Environment.Ubuntu, status, onInstall = {
                            perform {
                                keepRunning()
                                terminal.distros.install(Environment.Ubuntu)
                                openingAfterInstall = Environment.Ubuntu.name
                            }
                        }, onOpen = { open(Environment.Ubuntu) }, onCancel = {
                            openingAfterInstall = null
                            terminal.distros.cancel(Environment.Ubuntu)
                        })
                    }
                }
                "Control" -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Programmatic control", style = MaterialTheme.typography.headlineSmall)
                    Text("Manage distros and sessions from scripts over a local connection. A token is required.")
                    if (token == null) {
                        Button(onClick = { perform { keepRunning(); terminal.control.enable() } }) { Text("Enable control") }
                    } else {
                        Text("Listening on 127.0.0.1:${ControlServer.PORT}", color = MaterialTheme.colorScheme.primary)
                        Button(onClick = { copy("Terminal API token", token.orEmpty(), true) }) { Text("Copy access token") }
                        TextButton(onClick = { revealToken = !revealToken }) { Text(if (revealToken) "Hide token" else "Show token") }
                        if (revealToken) SelectionContainer { Text(token.orEmpty()) }
                        OutlinedButton(onClick = { revealToken = false; terminal.control.disable() }) { Text("Disable control") }
                    }
                    Text("From a connected computer, forward TCP port ${ControlServer.PORT} with ADB.")
                    HorizontalDivider()
                    CatalogBridgeControls(
                        onSettings = { perform { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } },
                        onStartStore = { target ->
                            if (Build.VERSION.SDK_INT >= 33 &&
                                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                            ) {
                                notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                perform { CatalogBridgeService.startSession(target) }
                            }
                        },
                        onCopy = { copy("PiG Android bridge setup", it) },
                    )
                    if (alpineReady) {
                        HorizontalDivider()
                        Text("Alpine", style = MaterialTheme.typography.headlineSmall)
                        when (val setup = alpineSetup) {
                            is AlpineSetup.Status.Working -> {
                                Text(setup.stage)
                                LinearProgressIndicator()
                                TextButton(onClick = terminal.alpineSetup::cancel) { Text("Cancel setup") }
                            }
                            else -> {
                                if (setup is AlpineSetup.Status.Failed) {
                                    Text(setup.message, color = MaterialTheme.colorScheme.error)
                                }
                                OutlinedButton(onClick = { setupAlpine(openWhenDone = false) }) {
                                    Text("Run Alpine setup again")
                                }
                            }
                        }
                    }
                }
                "Sessions" -> if (current == null) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("Ghost Terminal", style = MaterialTheme.typography.headlineMedium)
                        alpineControls()
                        OutlinedButton(onClick = { showSessions = true }) { Text("Connections") }
                        TextButton(onClick = { open(Environment.Android) }) { Text("Open Android shell") }
                    }
                } else key(current.id) {
                    val session = remember(current.id) { terminal.sessions.attach(current.id) }
                    FocusTerminal(
                        info = current,
                        session = session,
                        showKeyboardOnOpen = keyboardSession == current.id.value,
                        onKeyboardRequested = { keyboardSession = null },
                        fontSize = fontSize,
                        onFontSizeChange = { fontSize = it },
                        onSwitchSession = { showSessions = true },
                        onRename = { renaming = current },
                        onClose = { terminal.sessions.close(current.id) },
                        onCopy = { copy("Terminal", it) },
                        onPaste = { clipboard.primaryClip?.takeIf { it.itemCount > 0 } },
                        onOpenLink = ::openInBrowser,
                        onSystemBars = ::setTerminalSystemBars,
                        errorBanner = errorBanner,
                        onError = { error = it },
                    )
                }
            }
        }

        if (showSessions) {
            ModalBottomSheet(onDismissRequest = { showSessions = false }) {
                SessionPicker(
                    sessions = sessions,
                    current = current?.id,
                    installations = installs,
                    onSelect = {
                        selected = it.value
                        keyboardSession = null
                        showSessions = false
                    },
                    onOpen = {
                        showSessions = false
                        open(it)
                    },
                    onDistros = {
                        showSessions = false
                        tab = "Distros"
                    },
                    onControl = {
                        showSessions = false
                        tab = "Control"
                    },
                    onAlpineSsh = if (alpineReady) {
                        { openSession(create = terminal::connectAlpineSsh) }
                    } else null,
                )
            }
        }

        if (askForPhoneStorage) {
            fun continueWithoutStorage() {
                askForPhoneStorage = false
                phoneStorage.markPrompted()
                openShell(Environment.Alpine)
            }

            AlertDialog(
                onDismissRequest = ::continueWithoutStorage,
                title = { Text("Mount phone storage in Alpine?") },
                text = { Text("Grant Android file access to let Alpine programs read and change shared files at ${PhoneStorage.ALPINE_PATH}.") },
                confirmButton = {
                    TextButton(onClick = {
                        askForPhoneStorage = false
                        requestPhoneStorage(openAlpineAfter = true)
                    }) { Text("Grant storage access") }
                },
                dismissButton = { TextButton(onClick = ::continueWithoutStorage) { Text("Continue without storage") } },
            )
        }

        renaming?.let { info ->
            var name by remember(info.id) { mutableStateOf(info.title) }
            AlertDialog(onDismissRequest = { renaming = null }, title = { Text("Rename session") },
                text = { OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("Name") }) },
                confirmButton = { TextButton(onClick = { perform { terminal.sessions.rename(info.id, name); renaming = null } }) {
                    Text("Save")
                } }, dismissButton = { TextButton(onClick = { renaming = null }) { Text("Cancel") } })
        }
    }

    private fun setTerminalSystemBars(fullscreen: Boolean, reader: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = reader
        controller.isAppearanceLightNavigationBars = reader
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (fullscreen) controller.hide(WindowInsetsCompat.Type.systemBars())
        else controller.show(WindowInsetsCompat.Type.systemBars())
    }

    private fun openInBrowser(uri: Uri) {
        val webIntent = Intent(Intent.ACTION_VIEW).addCategory(Intent.CATEGORY_BROWSABLE)
        val browserQuery = Intent(webIntent).setData(Uri.parse("https:"))
        val flags = PackageManager.MATCH_DEFAULT_ONLY
        val browsers = packageManager.queryIntentActivities(browserQuery, flags)
            .map { it.activityInfo.packageName }.distinct()
        val resolved = packageManager.resolveActivity(browserQuery, flags)?.activityInfo?.packageName
        val defaultPackage = resolved?.takeIf { it in browsers } ?: browsers.singleOrNull()
        webIntent.data = uri
        try {
            if (defaultPackage != null) {
                startActivity(webIntent.setPackage(defaultPackage))
            } else {
                if (browsers.isEmpty()) throw ActivityNotFoundException()
                val choices = browsers.map { Intent(webIntent).setPackage(it) }
                val chooser = Intent.createChooser(choices.first(), null)
                    .putExtra(Intent.EXTRA_INITIAL_INTENTS, choices.drop(1).toTypedArray())
                startActivity(chooser)
            }
        } catch (_: ActivityNotFoundException) {
            error("No browser is available to open this link.")
        }
    }

    private fun copy(label: String, text: String, sensitive: Boolean = false) {
        val clip = ClipData.newPlainText(label, text)
        if (sensitive && Build.VERSION.SDK_INT >= 33) {
            clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        }
        clipboard.setPrimaryClip(clip)
    }
}

@Composable
private fun SessionPicker(
    sessions: List<SessionInfo>,
    current: SessionId?,
    installations: Map<Environment, Installation>,
    onSelect: (SessionId) -> Unit,
    onOpen: (Environment) -> Unit,
    onDistros: () -> Unit,
    onControl: () -> Unit,
    onAlpineSsh: (() -> Unit)?,
) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
        .padding(start = 20.dp, end = 20.dp, bottom = 20.dp)) {
        Text("Connections", style = MaterialTheme.typography.headlineSmall)
        val running = sessions.filter { it.exitCode == null }
        val exited = sessions.filter { it.exitCode != null }
        listOf("Running" to running, "Exited" to exited).forEach { (group, entries) ->
            if (entries.isNotEmpty()) {
                Text(group, Modifier.padding(top = 14.dp, bottom = 4.dp), style = MaterialTheme.typography.labelLarge)
                entries.forEach { session ->
                    Surface(onClick = { onSelect(session.id) }, modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                        shape = MaterialTheme.shapes.medium,
                        color = if (session.id == current) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Row(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(session.title, style = MaterialTheme.typography.titleMedium)
                                Text(session.environment.label, style = MaterialTheme.typography.bodySmall)
                            }
                            if (session.id == current) Text("Active", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
        Text("New local shell", Modifier.padding(top = 16.dp, bottom = 5.dp), style = MaterialTheme.typography.labelLarge)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Environment.entries.forEach { environment ->
                if (environment == Environment.Android || installations[environment] == Installation.Installed) {
                    OutlinedButton(onClick = { onOpen(environment) }, modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 5.dp)) { Text(environment.label) }
                }
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        if (onAlpineSsh != null) {
            TextButton(onClick = onAlpineSsh) { Text("Connect via SSH") }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(onClick = onDistros) { Text("Distros") }
            TextButton(onClick = onControl) { Text("Control") }
        }
    }
}

@Composable
private fun DistroCard(
    environment: Environment,
    status: Installation,
    onInstall: () -> Unit,
    onOpen: () -> Unit,
    onCancel: () -> Unit,
) {
    Card {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(environment.label, style = MaterialTheme.typography.titleLarge)
            when (status) {
                Installation.Absent -> Button(onClick = onInstall) { Text("Install") }
                Installation.Installed -> Button(onClick = onOpen) { Text("Open shell") }
                is Installation.Failed -> {
                    Text(status.message, color = MaterialTheme.colorScheme.error)
                    OutlinedButton(onClick = onInstall) { Text("Retry") }
                }
                is Installation.Installing -> {
                    Text(status.stage)
                    if (status.total != null) {
                        LinearProgressIndicator(progress = { (status.bytes.toFloat() / status.total).coerceIn(0f, 1f) })
                    } else LinearProgressIndicator()
                    TextButton(onClick = onCancel) { Text("Cancel") }
                }
            }
        }
    }
}

@Composable
private fun AlpineSetupControls(
    setup: AlpineSetup.Status,
    installation: Installation?,
    onSetup: () -> Unit,
    onCancel: () -> Unit,
    onOpen: () -> Unit,
    onSsh: () -> Unit,
) {
    when (setup) {
        AlpineSetup.Status.Required -> Button(onClick = onSetup) { Text("Set up Alpine") }
        AlpineSetup.Status.Ready -> {
            Button(onClick = onOpen) { Text("Open Alpine") }
            TextButton(onClick = onSsh) { Text("Connect via SSH") }
        }
        is AlpineSetup.Status.Failed -> {
            Text(setup.message, color = MaterialTheme.colorScheme.error)
            Button(onClick = onSetup) { Text("Retry setup") }
        }
        is AlpineSetup.Status.Working -> {
            val download = installation as? Installation.Installing
            Text(download?.stage ?: setup.stage)
            val total = download?.total
            if (total == null) LinearProgressIndicator()
            else LinearProgressIndicator(progress = { (download.bytes.toFloat() / total).coerceIn(0f, 1f) })
            TextButton(onClick = onCancel) { Text("Cancel setup") }
        }
    }
    if (installation == Installation.Installed &&
        (setup == AlpineSetup.Status.Required || setup is AlpineSetup.Status.Failed)) {
        TextButton(onClick = onOpen) { Text("Open existing Alpine shell") }
    }
}

@Composable
private fun PhoneStorageControls(enabled: Boolean, hasPermission: Boolean, onToggle: (Boolean) -> Unit, onGrant: () -> Unit) {
    HorizontalDivider()
    Row(
        Modifier.fillMaxWidth().toggleable(value = enabled, role = Role.Switch, onValueChange = onToggle).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Mount phone storage", Modifier.weight(1f))
        Switch(checked = enabled, onCheckedChange = null)
    }
    if (enabled) {
        Text("Shared files appear at ${PhoneStorage.ALPINE_PATH} in new Alpine shells.", style = MaterialTheme.typography.bodySmall)
        if (!hasPermission) {
            TextButton(onClick = onGrant) { Text("Grant storage access") }
        }
    }
}
