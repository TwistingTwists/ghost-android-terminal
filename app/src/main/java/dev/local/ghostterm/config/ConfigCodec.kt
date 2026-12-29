package dev.local.ghostterm.config

import dev.local.ghostterm.core.config.ConfigResult
import dev.local.ghostterm.core.config.defaultConfigText
import dev.local.ghostterm.core.config.loadConfig
import dev.local.ghostterm.core.config.removeConfigEntry
import dev.local.ghostterm.core.config.updateConfigEntry
import dev.local.ghostterm.core.config.updateConfigSetting

/**
 * The one place the app calls the `core` validator.
 *
 * `core` owns the format, the migration ladder and the severity rules; the app owns the file, the
 * accepted history and the reload loop. Every path — the live file, an import, `config.set` and a
 * staged `config.validate` candidate — calls [validate], so there is one parser and one verdict.
 */
internal interface ConfigCodec {
    /** Parses, migrates and says whether the text may be activated. Never throws. */
    fun validate(text: String): ConfigResult

    /** The file's default text, written when the app creates or resets the file. */
    fun defaultText(): String

    /** Rewrites one dotted key with a TOML value literal, returning the new file text. */
    fun update(text: String, key: String, valueLiteral: String): String

    /** Rewrites one entry by explicit section path and exact key name. */
    fun updateEntry(text: String, section: List<String>, name: String, valueLiteral: String): String

    /** Removes all entries matching the section path and exact key name. */
    fun removeEntry(text: String, section: List<String>, name: String): String
}

internal object CoreConfigCodec : ConfigCodec {
    override fun validate(text: String): ConfigResult = loadConfig(text)
    override fun defaultText(): String = defaultConfigText()
    override fun update(text: String, key: String, valueLiteral: String): String =
        updateConfigSetting(text, key, valueLiteral)
    override fun updateEntry(text: String, section: List<String>, name: String, valueLiteral: String): String =
        updateConfigEntry(text, section, name, valueLiteral)
    override fun removeEntry(text: String, section: List<String>, name: String): String =
        removeConfigEntry(text, section, name)
}
