package dev.local.ghostterm.runtime

import android.content.Context
import android.os.Environment
import java.io.File

internal class PhoneStorage(private val context: Context) {
    private val preferences = context.getSharedPreferences("phone_storage", Context.MODE_PRIVATE)

    var mountEnabled: Boolean
        get() = if (preferences.contains("mount_enabled")) {
            preferences.getBoolean("mount_enabled", false)
        } else {
            preferences.getBoolean("prompted", false) && hasPermission()
        }
        set(enabled) { preferences.edit().putBoolean("mount_enabled", enabled).apply() }

    fun hasPermission(): Boolean = phoneStorageGrant(context).granted(context)

    @Suppress("DEPRECATION")
    fun sharedDirectory(): File? {
        if (!mountEnabled || !hasPermission()) return null
        val state = Environment.getExternalStorageState()
        if (state != Environment.MEDIA_MOUNTED && state != Environment.MEDIA_MOUNTED_READ_ONLY) return null
        return Environment.getExternalStorageDirectory().takeIf { it.isDirectory && it.canRead() }
    }

    companion object {
        const val ALPINE_PATH = "/mnt/phone"
    }
}
