package dev.local.ghostterm.config

import dev.local.ghostterm.core.config.ConfigProblem
import dev.local.ghostterm.core.config.ConfigSeverity
import dev.local.ghostterm.core.config.TerminalConfig

/**
 * Where the settings the bar is using came from.
 *
 * This is the activation outcome, typed so every screen and API branch is a `when` over the
 * sealed type. A rejected file never replaces what was already accepted: [Retained] carries the
 * newest accepted snapshot, and [Defaults] exists only when nothing has ever been accepted.
 */
internal sealed interface ConfigActivation {
    /** The resolved settings the bar renders. */
    val config: TerminalConfig

    /** The text those settings were resolved from; empty only for [Defaults]. */
    val text: String

    /** When that text was accepted, or null when it is not on the accepted shelf yet. */
    val acceptedAt: Long?

    /** The file on disk passed validation, so it is what the bar is using. */
    data class Active(
        override val text: String,
        override val config: TerminalConfig,
        override val acceptedAt: Long?,
    ) : ConfigActivation

    /** The file on disk was rejected; the newest accepted snapshot stays active. */
    data class Retained(
        override val text: String,
        override val config: TerminalConfig,
        override val acceptedAt: Long?,
    ) : ConfigActivation

    /** Nothing has been accepted, so the built-in defaults are active. */
    data object Defaults : ConfigActivation {
        override val config: TerminalConfig = TerminalConfig()
        override val text: String = ""
        override val acceptedAt: Long? = null
    }
}

/** What the UI and the control API see after a read, an edit or a validation. */
internal data class ConfigState(
    /** The canonical file's absolute path. */
    val path: String,
    /** The bytes on disk, including an edited file the app rejected. */
    val text: String,
    /** The settings the bar is actually using. */
    val activation: ConfigActivation,
    /** Diagnostics for [text], each with a line when the file has one. */
    val problems: List<ConfigProblem>,
    /** Accepted snapshots, newest first. Rejected files are never in this list. */
    val history: List<ConfigVersion>,
) {
    val config: TerminalConfig get() = activation.config
    val valid: Boolean get() = errors.isEmpty()
    val errors: List<ConfigProblem> get() = problems.filter { it.severity == ConfigSeverity.Error }
    val warnings: List<ConfigProblem> get() = problems.filter { it.severity == ConfigSeverity.Warning }
}

/**
 * The answer to `config.validate`, with or without a staged candidate.
 *
 * It reports only; it never writes the file, changes [active] or records history.
 */
internal data class ConfigValidation(
    val path: String,
    val valid: Boolean,
    val problems: List<ConfigProblem>,
    val active: ConfigActivation,
)
