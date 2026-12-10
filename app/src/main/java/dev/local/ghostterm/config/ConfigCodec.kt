package dev.local.ghostterm.config

import dev.local.ghostterm.core.config.ConfigResult
import dev.local.ghostterm.core.config.defaultConfigText
import dev.local.ghostterm.core.config.loadConfig
import dev.local.ghostterm.core.config.updateConfigSetting

/**
 * The one place the app calls the `core` parser.
 *
 * `core` owns the format and the migration ladder; the app owns the file, the history and the
 * reload loop. Keeping the calls behind this seam means a signature change in `core` is a one-file
 * change here, and the file and history logic can be tested with a fake codec.
 */
internal interface ConfigCodec {
    /** Parses and migrates the file's text. Never throws; problems come back in the result. */
    fun load(text: String): ConfigResult

    /** The file's default text, written when the app creates or resets the file. */
    fun defaultText(): String

    /** Rewrites one dotted key with a TOML value literal, returning the new file text. */
    fun update(text: String, key: String, valueLiteral: String): String
}

internal object CoreConfigCodec : ConfigCodec {
    override fun load(text: String): ConfigResult = loadConfig(text)
    override fun defaultText(): String = defaultConfigText()
    override fun update(text: String, key: String, valueLiteral: String): String =
        updateConfigSetting(text, key, valueLiteral)
}
