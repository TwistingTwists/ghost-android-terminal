package dev.local.ghostterm.launcher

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
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.local.ghostterm.bridge.CatalogBridgeService
import dev.local.ghostterm.link.LinkWorkspace
import dev.local.ghostterm.runtime.PermissionGrant
import dev.local.ghostterm.runtime.phoneStorageGrant
import dev.local.ghostterm.ui.input.LocalSharedImages
import dev.local.ghostterm.ui.input.SharePrompt
import dev.local.ghostterm.ui.input.SharedImages
import dev.local.ghostterm.ui.link.GhostLibrary
import dev.local.ghostterm.ui.terminal.LocalTerminalServices
import dev.local.ghostterm.ui.theme.ObsidianTheme
import dev.local.ghostterm.ui.workspace.SetupRequests
import dev.local.ghostterm.ui.workspace.TerminalScreen
import dev.local.ghostterm.ui.workspace.Workspace
import dev.local.ghostterm.ui.workspace.WorkspaceScreen
import dev.local.ghostterm.ui.workspace.WorkspaceWindow

class MainActivity : ComponentActivity() {
    private val setups by viewModels<SetupRequests>()
    private val links by viewModels<LinkWorkspace>()
    private val shares by viewModels<SharedImages>()

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        shares.accept(intent)
    }

    private val graph get() = terminalGraph
    private val clipboard get() = getSystemService(ClipboardManager::class.java)
    private lateinit var workspace: Workspace
    // Idle -> Waiting(target) -> Idle on grant or denial. Ordinary shell requests have no target.
    private var pendingStore: CatalogBridgeService.Target? = null
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val target = pendingStore
        pendingStore = null
        if (target != null) {
            if (granted) launchStore(target)
            else setups.managementFeedback.report("Allow notifications to start a store session.")
        }
    }
    private val allFilesAccess = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        workspace.storageRequestFinished()
    }
    private val legacyStorageAccess = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        workspace.storageRequestFinished()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) shares.accept(intent)
        pendingStore = CatalogBridgeService.Target.entries.firstOrNull { it.name == savedInstanceState?.getString("pendingStore") }
        val preferences = getPreferences(MODE_PRIVATE)
        workspace = Workspace(
            sessions = graph.sessions,
            distros = graph.distros,
            control = graph.control,
            phoneStorage = graph.phoneStorage,
            keepRunning = ::keepRunning,
            launchStoragePermission = ::requestPhoneStorage,
            lifecycle = lifecycle,
            setups = setups,
            dispatchers = graph.dispatchers,
            initialFontSize = preferences.getFloat("fontSize", 13f),
            saveFontSize = { preferences.edit().putFloat("fontSize", it).apply() },
            saved = savedInstanceState?.getBundle("workspace"),
        )
        val platform = WorkspaceWindow(
            copy = ::copy,
            clip = { clipboard.primaryClip?.takeIf { it.itemCount > 0 } },
            openInBrowser = ::openInBrowser,
            systemBars = ::setTerminalSystemBars,
            openAccessibilitySettings = ::openAccessibilitySettings,
            startStore = ::startStore,
        )

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent {
            ObsidianTheme {
                Surface(Modifier.fillMaxSize()) {
                    CompositionLocalProvider(LocalTerminalServices provides graph, LocalSharedImages provides shares) {
                        SharePrompt(shares)
                        GhostLibrary(platform, workspace, links) {
                            WorkspaceScreen(workspace, platform) { state, session, navigation ->
                                TerminalScreen(state, session, workspace, platform, navigation)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBundle("workspace", workspace.save())
        outState.putString("pendingStore", pendingStore?.name)
    }

    override fun onResume() {
        super.onResume()
        workspace.refreshPhonePermission()
    }

    private fun keepRunning() {
        graph.presence.request()
        if (pendingStore != null || PermissionGrant.Notifications.granted(this)) return
        val preferences = getPreferences(MODE_PRIVATE)
        if (!preferences.getBoolean("askedForSessionNotifications", false)) {
            preferences.edit().putBoolean("askedForSessionNotifications", true).apply()
            requestNotifications()
        }
    }

    private fun requestNotifications() {
        PermissionGrant.Notifications.launch({ notifications.launch(it.single()) }, ::startActivity)
    }

    private fun requestPhoneStorage() {
        try {
            phoneStorageGrant(this).launch(
                request = { legacyStorageAccess.launch(it) },
                settings = { allFilesAccess.launch(it) },
            )
        } catch (_: ActivityNotFoundException) {
            workspace.storageRequestFinished()
            workspace.activeFeedback().report("Android storage settings are unavailable.")
        }
    }

    private fun openAccessibilitySettings() = setups.managementFeedback.perform("Operation failed.") {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun startStore(target: CatalogBridgeService.Target) {
        if (pendingStore != null) return
        if (PermissionGrant.Notifications.granted(this)) return launchStore(target)
        pendingStore = target
        try {
            requestNotifications()
        } catch (_: ActivityNotFoundException) {
            pendingStore = null
            setups.managementFeedback.report("Could not request notification permission.")
        } catch (error: RuntimeException) {
            pendingStore = null
            throw error
        }
    }

    private fun launchStore(target: CatalogBridgeService.Target) {
        setups.managementFeedback.perform("Operation failed.") { CatalogBridgeService.startSession(target) }
    }

    private fun setTerminalSystemBars(fullscreen: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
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
