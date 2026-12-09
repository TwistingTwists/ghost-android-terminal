package dev.local.ghostterm.runtime

import android.content.Context
import android.os.Environment
import java.io.File

internal class PhoneStorage(private val context: Context) {
    private val preferences = context.getSharedPreferences("phone_storage", Context.MODE_PRIVATE)

    var mountEnabled: Boolean
        get() = preferences.getBoolean("mount_enabled", true)
        set(enabled) { preferences.edit().putBoolean("mount_enabled", enabled).apply() }

    val needsFirstPrompt: Boolean
        get() = mountEnabled && !hasPermission() && !preferences.getBoolean("prompted", false)

    fun markPrompted() {
        preferences.edit().putBoolean("prompted", true).apply()
    }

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
