package dev.local.ghostterm.runtime

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings

internal interface PermissionGrant {
    fun granted(context: Context): Boolean
    fun launch(request: (Array<String>) -> Unit, settings: (Intent) -> Unit)

    companion object {
        val Microphone: PermissionGrant = RuntimeGrant(Manifest.permission.RECORD_AUDIO)
        val Notifications: PermissionGrant = RuntimeGrant(Manifest.permission.POST_NOTIFICATIONS, minSdk = 33)
    }
}

private class RuntimeGrant(private val permission: String, private val minSdk: Int = 23) : PermissionGrant {
    override fun granted(context: Context) =
        Build.VERSION.SDK_INT < minSdk || context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    override fun launch(request: (Array<String>) -> Unit, settings: (Intent) -> Unit) {
        if (Build.VERSION.SDK_INT >= minSdk) request(arrayOf(permission))
    }
}

private class AllFilesGrant(private val packageUri: Uri) : PermissionGrant {
    override fun granted(context: Context) = Environment.isExternalStorageManager()

    override fun launch(request: (Array<String>) -> Unit, settings: (Intent) -> Unit) {
        try {
            settings(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri))
        } catch (_: ActivityNotFoundException) {
            settings(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }
}

private object LegacyStorageGrant : PermissionGrant {
    override fun granted(context: Context) =
        (Build.VERSION.SDK_INT != Build.VERSION_CODES.Q || Environment.isExternalStorageLegacy()) &&
            context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    override fun launch(request: (Array<String>) -> Unit, settings: (Intent) -> Unit) {
        request(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
    }
}

internal fun phoneStorageGrant(context: Context): PermissionGrant =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) AllFilesGrant(packageUri(context)) else LegacyStorageGrant

internal fun appPermissionSettings(context: Context): Intent =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri(context))

private fun packageUri(context: Context): Uri = Uri.fromParts("package", context.packageName, null)
