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
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
                    SectionLabel("Installed")
                    // Alpine is one row too. Its state comes from the same place the Alpine setup
                    // controls read, and the two shell actions stay attached underneath the row.
                    val setup = if (alpineReady) AlpineSetup.Status.Ready else alpineSetup
                    val download = installs[Environment.Alpine] as? Installation.Installing
                    Column {
                        when (setup) {
                            AlpineSetup.Status.Required -> DistroRow(
                                name = Environment.Alpine.label,
                                status = RowStatus.Off,
                                detail = "Set up to use Alpine",
                                actionLabel = "Set up Alpine",
                                onAction = { setupAlpine(openWhenDone = true) },
                            )
                            AlpineSetup.Status.Ready -> DistroRow(
                                name = Environment.Alpine.label,
                                status = RowStatus.Ready,
                                // The shell count is not tracked, so the row prints no count.
                                detail = "",
                                actionLabel = "New shell",
                                onAction = { open(Environment.Alpine) },
                            )
                            is AlpineSetup.Status.Failed -> DistroRow(
                                name = Environment.Alpine.label,
                                status = RowStatus.Failed,
                                detail = setup.message,
                                actionLabel = "Retry setup",
                                onAction = { setupAlpine(openWhenDone = true) },
                            )
                            is AlpineSetup.Status.Working -> {
                                val bar = downloadBar(download?.bytes ?: 0L, download?.total)
                                DistroRow(
                                    name = Environment.Alpine.label,
                                    status = RowStatus.Installing,
                                    // The bootstrap stage usually opens with "Installing" itself.
                                    detail = stageDetail(RowStatus.Installing, download?.stage ?: setup.stage),
                                    progress = bar.progress,
                                    indeterminate = bar.indeterminate,
                                    footerLabel = bar.footerLabel,
                                    onCancel = terminal.alpineSetup::cancel,
                                )
                            }
                        }
                        if (setup == AlpineSetup.Status.Ready) {
                            TextButton(
                                onClick = { openSession(create = terminal::connectAlpineSsh) },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) { Text("Connect via SSH") }
                        }
                        if (installs[Environment.Alpine] == Installation.Installed &&
                            (setup == AlpineSetup.Status.Required || setup is AlpineSetup.Status.Failed)) {
                            TextButton(
                                onClick = { open(Environment.Alpine) },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) { Text("Open existing Alpine shell") }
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
                "Control" -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    // Control state card, then the token card and the ADB command it needs, then the
                    // bridge as one inline section. Nothing here is a second screen.
                    ControlStateCard(enabled = token != null)
                    if (token == null) {
                        Text(
                            "Manage distros and sessions from scripts on a connected computer. " +
                                "Enabling control opens a listener on 127.0.0.1 and creates an access token.",
                        )
                        Button(
                            onClick = { perform { keepRunning(); terminal.control.enable() } },
                            modifier = Modifier.fillMaxWidth().heightIn(min = ActionHeight),
                        ) { Text("Enable control") }
                    } else {
                        SectionLabel("Access token")
                        TokenCard(
                            token = token.orEmpty(),
                            revealed = revealToken,
                            onToggleReveal = { revealToken = !revealToken },
                            onCopy = { copy("Terminal API token", token.orEmpty(), true) },
                        )
                        SectionLabel("Connect over ADB")
                        AdbForwardCard(
                            port = ControlServer.PORT,
                            onCopy = { copy("ADB forward command", adbForwardCommand(ControlServer.PORT)) },
                        )
                    }
                    // The bridge is independent of the local API, so it is a section of the tab in
                    // both states: with control off it is still the only way to the Accessibility
                    // grant the bridge needs.
                    HorizontalDivider()
                    CatalogBridgeControls(
                        onSettings = {
                            perform { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                        },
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
                    if (token != null) {
                        // Last action on the tab, and the only destructive one: it revokes the
                        // token and closes the listener, so it says so before it is pressed.
                        HorizontalDivider()
                        Text(
                            "Disabling control revokes the access token and closes the listener.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(
                            onClick = { revealToken = false; terminal.control.disable() },
                            modifier = Modifier.fillMaxWidth().heightIn(min = ActionHeight),
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        ) { Text("Disable control") }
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
        // A group with no sessions goes with its label: an empty "Exited" heading over nothing
        // reads as a state the sheet failed to load rather than as an absent one.
        listOf("Running" to running, "Exited" to exited).forEach { (group, entries) ->
            if (entries.isEmpty()) return@forEach
            Text(
                group,
                Modifier.padding(top = 14.dp, bottom = 4.dp),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            entries.forEach { session ->
                SessionRow(
                    name = session.title,
                    detail = session.pickerDetail(),
                    status = session.pickerStatus(current),
                    statusText = session.pickerStatusText(),
                    selected = session.id == current,
                    onClick = { onSelect(session.id) },
                )
            }
        }
        Text(
            "New local shell",
            Modifier.padding(top = 16.dp, bottom = 5.dp),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Environment.entries.forEach { environment ->
                if (environment == Environment.Android || installations[environment] == Installation.Installed) {
                    OutlinedButton(onClick = { onOpen(environment) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        contentPadding = PaddingValues(horizontal = 5.dp)) {
                        Text(environment.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        if (onAlpineSsh != null) {
            OutlinedButton(onClick = onAlpineSsh,
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp).heightIn(min = 48.dp)) {
                Text("Connect via SSH", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = onDistros, modifier = Modifier.weight(1f).heightIn(min = 44.dp)) {
                Text("Distros", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            OutlinedButton(onClick = onControl, modifier = Modifier.weight(1f).heightIn(min = 44.dp)) {
                Text("Control", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * The dot a connection row shows: [RowStatus.Active] for the session on screen,
 * [RowStatus.Running] for the other live shells, and [RowStatus.Exited] — the hollow ring — once
 * the shell has exited.
 */
private fun SessionInfo.pickerStatus(current: SessionId?): RowStatus = when {
    exitCode != null -> RowStatus.Exited
    id == current -> RowStatus.Active
    else -> RowStatus.Running
}

/**
 * The leading word when the state has to be spelled out: "Exited (0)". Null for a live shell,
 * which keeps the plain status label.
 */
private fun SessionInfo.pickerStatusText(): String? = exitCode?.let { "Exited ($it)" }

/**
 * The rest of the row's state line. Every session in this app is a shell on this phone, so the
 * environment is the whole context; the exit code now belongs to the status word, not here.
 */
private fun SessionInfo.pickerDetail(): String = "${environment.label} · This phone"

/**
 * One installable distro, rendered as a [DistroRow] so the tab has a single row geometry and a
 * single status vocabulary. The states and the callbacks each one fires are unchanged; only the
 * presentation is. A download with a known total shows its stage, then the amount and its
 * percentage in the footer; a download without one draws the indeterminate bar the tab showed
 * before the row rewrite. Cancel is reachable in the footer either way.
 */
@Composable
private fun DistroCard(
    environment: Environment,
    status: Installation,
    onInstall: () -> Unit,
    onOpen: () -> Unit,
    onCancel: () -> Unit,
) {
    val name = environment.label
    when (status) {
        Installation.Absent -> DistroRow(
            name = name,
            status = RowStatus.Off,
            detail = "",
            actionLabel = "Install",
            onAction = onInstall,
        )
        Installation.Installed -> DistroRow(
            name = name,
            status = RowStatus.Ready,
            detail = "",
            actionLabel = "Open shell",
            onAction = onOpen,
        )
        is Installation.Failed -> DistroRow(
            name = name,
            status = RowStatus.Failed,
            detail = status.message,
            actionLabel = "Retry",
            onAction = onInstall,
        )
        is Installation.Installing -> {
            val bar = downloadBar(status.bytes, status.total)
            DistroRow(
                name = name,
                status = RowStatus.Installing,
                detail = stageDetail(RowStatus.Installing, status.stage),
                progress = bar.progress,
                indeterminate = bar.indeterminate,
                footerLabel = bar.footerLabel,
                onCancel = onCancel,
            )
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

/**
 * The storage row: a switch, not a second screen. The whole 48 dp row toggles, the path says where
 * the files appear, and the permission prompt is a text action under the row while it is on and
 * still ungranted.
 */
@Composable
private fun PhoneStorageControls(enabled: Boolean, hasPermission: Boolean, onToggle: (Boolean) -> Unit, onGrant: () -> Unit) {
    HorizontalDivider()
    SectionLabel("Storage")
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().toggleable(value = enabled, role = Role.Switch, onValueChange = onToggle)
                    .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "Mount phone storage",
                        style = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "${PhoneStorage.ALPINE_PATH} · new Alpine shells",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(checked = enabled, onCheckedChange = null)
            }
            if (enabled && !hasPermission) {
                TextButton(onClick = onGrant, modifier = Modifier.heightIn(min = 48.dp).padding(start = 4.dp)) {
                    Text("Grant storage access")
                }
            }
        }
    }
}

/** Every action on the Control tab clears the project's 48 dp primary-target floor. */
private val ActionHeight = 48.dp

/** The style for machine strings: the listener address, the token and the ADB command. */
@Composable
private fun monoStyle(size: TextUnit = 12.sp) = MaterialTheme.typography.bodySmall.copy(
    fontFamily = FontFamily.Monospace,
    fontSize = size,
    lineHeight = size * 1.4f,
)

/** The tab's one container, so every card shares a radius and a fill. */
@Composable
private fun ControlCard(content: @Composable () -> Unit) {
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        content()
    }
}

/** The one section label in the app: it sits above a group of rows on both the Distros and the
 * Control tab, one step below the tab title and in the muted ink the rows use for detail. */
@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * The Control state card: the mint or hollow dot, the state in words, and the address in monospace.
 * Same dot as every other row, so "on" reads the same here as a healthy session does elsewhere.
 */
@Composable
private fun ControlStateCard(enabled: Boolean) {
    ControlCard {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            StatusDot(if (enabled) RowStatus.Ready else RowStatus.Off)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    if (enabled) "Control enabled" else "Control off",
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 16.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    if (enabled) "127.0.0.1:${ControlServer.PORT}" else "No listener on this phone",
                    style = monoStyle(14.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * The access token: hidden behind one bullet per character, [revealed] to read or select it, and
 * `Copy access token` as the card's primary action. Show/Hide is a 48 dp target because it is the
 * only way to see the secret.
 */
@Composable
private fun TokenCard(token: String, revealed: Boolean, onToggleReveal: () -> Unit, onCopy: () -> Unit) {
    ControlCard {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (revealed) {
                    SelectionContainer(Modifier.weight(1f)) { Text(token, style = monoStyle()) }
                } else {
                    Text(
                        maskedToken(token),
                        Modifier.weight(1f),
                        style = monoStyle(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OutlinedButton(
                    onClick = onToggleReveal,
                    modifier = Modifier.widthIn(min = 64.dp).heightIn(min = ActionHeight),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                ) { Text(if (revealed) "Hide" else "Show", maxLines = 1) }
            }
            Button(onClick = onCopy, modifier = Modifier.fillMaxWidth().heightIn(min = ActionHeight)) {
                CopyGlyph()
                Spacer(Modifier.width(8.dp))
                Text("Copy access token", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * The ADB forward command as a card: selectable text, plus a 48 dp copy target for the whole line.
 * The command wraps rather than ellipsizes, so a narrow screen never hides half of it.
 */
@Composable
private fun AdbForwardCard(port: Int, onCopy: () -> Unit) {
    ControlCard {
        Row(
            Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SelectionContainer(Modifier.weight(1f)) { Text(adbForwardCommand(port), style = monoStyle()) }
            OutlinedButton(
                onClick = onCopy,
                modifier = Modifier.size(ActionHeight),
                contentPadding = PaddingValues(0.dp),
            ) { CopyGlyph() }
        }
    }
}

/**
 * The copy mark: two overlapping sheets. Drawn here because the app ships no icon dependency, and
 * drawn once so the copy button and the copy target cannot drift apart. Defaults to the content
 * colour, so it inherits the tint of whichever button it sits in.
 */
@Composable
private fun CopyGlyph(glyphSize: Dp = 16.dp, tint: Color = LocalContentColor.current) {
    Canvas(Modifier.size(glyphSize)) {
        val unit = size.width / 20f
        val stroke = Stroke(width = 1.6.dp.toPx(), join = StrokeJoin.Round)
        drawRoundRect(
            tint,
            topLeft = Offset(unit * 2f, unit * 2f),
            size = Size(unit * 10f, unit * 12f),
            cornerRadius = CornerRadius(unit * 2.5f, unit * 2.5f),
            style = stroke,
        )
        drawRoundRect(
            tint,
            topLeft = Offset(unit * 8f, unit * 6f),
            size = Size(unit * 10f, unit * 12f),
            cornerRadius = CornerRadius(unit * 2.5f, unit * 2.5f),
            style = stroke,
        )
    }
}

/**
 * How a running download draws: the fraction and the footer label when the total is known, the
 * indeterminate bar when it is not. Keeping the three arguments in one place means an installing
 * row is one [DistroRow] call instead of an if/else that repeats every other argument.
 */
internal data class DownloadBar(val progress: Float?, val indeterminate: Boolean, val footerLabel: String?)

/**
 * [bytes] of [total]: a known total gives a fraction and a `progressLabel` footer (the stage then
 * stays alone on the detail line, so the amount and the percentage appear once); a null or zero
 * total gives the indeterminate bar, with Cancel still reachable in the footer.
 */
internal fun downloadBar(bytes: Long, total: Long?): DownloadBar {
    val known = total?.takeIf { it > 0L }
        ?: return DownloadBar(progress = null, indeterminate = true, footerLabel = null)
    return DownloadBar(
        progress = (bytes.toFloat() / known).coerceIn(0f, 1f),
        indeterminate = false,
        footerLabel = progressLabel(bytes, known),
    )
}

/**
 * The command a connected computer runs to reach the control listener:
 * `adb forward tcp:4739 tcp:4739`. Pure so the string the user copies is covered by a test.
 */
internal fun adbForwardCommand(port: Int): String = "adb forward tcp:$port tcp:$port"

/**
 * The token as it is shown while hidden: one bullet per character, in groups of eight, so a
 * 64-character secret does not read as a 16-character one.
 */
internal fun maskedToken(token: String): String =
    "•".repeat(token.length.coerceAtLeast(1)).chunked(8).joinToString(" ")
