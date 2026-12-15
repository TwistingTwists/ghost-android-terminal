package dev.local.ghostterm.core.config

import dev.local.ghostterm.core.dictation.DictationAlias
import dev.local.ghostterm.core.dictation.DictationLanguage
import dev.local.ghostterm.core.dictation.dictationSingleLine
import dev.local.ghostterm.core.dictation.spokenPhrase
import java.util.Locale

const val CURRENT_DICTATION_CONFIG_VERSION: Int = 1
const val MAX_DICTATION_CONFIG_BYTES: Int = 256 * 1024
const val MAX_DICTATION_ALIASES: Int = 500

/** Validated dictation configuration persisted in `dictation.toml`. */
data class DictationConfig(
    val version: Int = CURRENT_DICTATION_CONFIG_VERSION,
    val language: DictationLanguage = DictationLanguage.English,
    val aliases: List<DictationAlias> = emptyList(),
)

/** Parse verdict for `dictation.toml`: any [ConfigSeverity.Error] blocks activation. */
data class DictationConfigResult(
    val config: DictationConfig,
    val problems: List<ConfigProblem> = emptyList(),
) {
    val valid: Boolean get() = problems.none { it.severity == ConfigSeverity.Error }
    val errors: List<ConfigProblem> get() = problems.filter { it.severity == ConfigSeverity.Error }
    val warnings: List<ConfigProblem> get() = problems.filter { it.severity == ConfigSeverity.Warning }
}

private val dictationTable = listOf("dictation")
private val dictationAliasesTable = listOf("dictation", "aliases")
private val shortAliasesTable = listOf("aliases")

/**
 * Parses and validates `dictation.toml`. Never throws; every error or warning is returned in
 * [DictationConfigResult.problems] with a 1-based line number.
 */
fun parseDictationConfig(text: String): DictationConfigResult {
    if (text.toByteArray(Charsets.UTF_8).size > MAX_DICTATION_CONFIG_BYTES) {
        return DictationConfigResult(
            DictationConfig(),
            listOf(
                ConfigProblem(
                    line = 0,
                    message = "dictation.toml exceeds ${MAX_DICTATION_CONFIG_BYTES / 1024} KiB",
                    severity = ConfigSeverity.Error,
                ),
            ),
        )
    }
    val document = try {
        Toml.parse(text)
    } catch (error: TomlParseException) {
        return DictationConfigResult(
            DictationConfig(),
            listOf(ConfigProblem(error.line, error.message ?: "invalid syntax", ConfigSeverity.Error)),
        )
    }

    val problems = mutableListOf<ConfigProblem>()
    val version = readDictationVersion(document, problems)
    if (problems.any { it.fatal }) return DictationConfigResult(DictationConfig(), problems)

    // Warn on unknown sections even when they contain zero entries.
    val warnedUnknownTables = mutableSetOf<Int>()
    for (table in document.tables) {
        val known = !table.array && (
            table.path == dictationTable ||
                table.path == dictationAliasesTable ||
                table.path == shortAliasesTable
            )
        if (!known) {
            warnedUnknownTables += table.id
            problems += ConfigProblem(
                table.line,
                "unknown section `${table.path.joinToString(".")}`",
                ConfigSeverity.Warning,
            )
        }
    }

    var language = DictationLanguage.English
    var seenLanguageLine: Int? = null
    val seenAliases = linkedMapOf<String, Pair<Int, String>>()

    for (entry in document.entries) {
        val table = entry.table
        when {
            table == null -> {
                if (entry.key != "version") {
                    problems += ConfigProblem(entry.line, "unknown setting `${entry.key}`", ConfigSeverity.Warning)
                }
            }
            !table.array && table.path == dictationTable -> {
                if (entry.key == "language") {
                    val prev = seenLanguageLine
                    if (prev != null) {
                        problems += ConfigProblem(
                            entry.line,
                            "duplicate `dictation.language` (already defined on line $prev)",
                            ConfigSeverity.Error,
                        )
                    } else {
                        seenLanguageLine = entry.line
                        language = readLanguage(entry, language, problems)
                    }
                } else {
                    problems += ConfigProblem(
                        entry.line,
                        "unknown setting `dictation.${entry.key}`",
                        ConfigSeverity.Warning,
                    )
                }
            }
            !table.array && (table.path == dictationAliasesTable || table.path == shortAliasesTable) -> {
                readAlias(entry, seenAliases, problems)
            }
            else -> {
                if (table.id !in warnedUnknownTables) {
                    problems += ConfigProblem(
                        entry.line,
                        "unknown section `${table.path.joinToString(".")}`",
                        ConfigSeverity.Warning,
                    )
                }
            }
        }
    }

    if (seenAliases.size > MAX_DICTATION_ALIASES) {
        problems += ConfigProblem(
            line = 0,
            message = "too many aliases (${seenAliases.size}); maximum is $MAX_DICTATION_ALIASES",
            severity = ConfigSeverity.Error,
        )
    }

    if (problems.any { it.fatal }) return DictationConfigResult(DictationConfig(), problems)

    val sortedAliases = seenAliases.entries
        .sortedBy { it.key }
        .map { (phrase, lineAndReplacement) -> DictationAlias(phrase, lineAndReplacement.second) }
    return DictationConfigResult(DictationConfig(version, language, sortedAliases), problems)
}

/** Deterministic, diff-friendly serialization of [DictationConfig] for `dictation.toml`. */
fun formatDictationConfig(config: DictationConfig): String = buildString {
    appendLine("# Ghost Terminal dictation settings. Sync with rsync or edit directly.")
    appendLine("version = ${config.version}")
    appendLine()
    appendLine("[dictation]")
    appendLine("# \"en\" locks Phonon 2.5 to English tokens; \"auto\" detects language automatically.")
    appendLine("language = ${quoteTomlString(config.language.configName)}")
    appendLine()
    appendLine("[dictation.aliases]")
    for (alias in config.aliases.sortedBy { it.phrase }) {
        append(quoteTomlString(alias.phrase))
        append(" = ")
        appendLine(quoteTomlString(alias.replacement))
    }
}

private fun readDictationVersion(document: TomlDocument, problems: MutableList<ConfigProblem>): Int {
    val entries = document.entries.filter { it.table == null && it.key == "version" }
    if (entries.isEmpty()) {
        problems += ConfigProblem(0, "missing `version`; start the file with `version = 1`", ConfigSeverity.Error)
        return CURRENT_DICTATION_CONFIG_VERSION
    }
    if (entries.size > 1) {
        for (extra in entries.drop(1)) {
            problems += ConfigProblem(
                extra.line,
                "duplicate `version` (already defined on line ${entries.first().line})",
                ConfigSeverity.Error,
            )
        }
    }
    val entry = entries.first()
    val number = (entry.value as? TomlValue.Number)?.value
    if (number == null || number != CURRENT_DICTATION_CONFIG_VERSION.toLong()) {
        problems += ConfigProblem(
            entry.line,
            "`version` must be $CURRENT_DICTATION_CONFIG_VERSION",
            ConfigSeverity.Error,
        )
        return CURRENT_DICTATION_CONFIG_VERSION
    }
    return number.toInt()
}

private fun readLanguage(
    entry: TomlEntry,
    fallback: DictationLanguage,
    problems: MutableList<ConfigProblem>,
): DictationLanguage {
    val text = (entry.value as? TomlValue.Text)?.value
    if (text == null) {
        problems += ConfigProblem(entry.line, "`dictation.language` must be a string (\"en\" or \"auto\")", ConfigSeverity.Error)
        return fallback
    }
    return when (text.trim().lowercase(Locale.ROOT)) {
        DictationLanguage.English.configName -> DictationLanguage.English
        DictationLanguage.Auto.configName -> DictationLanguage.Auto
        else -> {
            problems += ConfigProblem(
                entry.line,
                "unsupported `dictation.language` `$text`; use \"en\" or \"auto\"",
                ConfigSeverity.Error,
            )
            fallback
        }
    }
}

private fun readAlias(
    entry: TomlEntry,
    seen: MutableMap<String, Pair<Int, String>>,
    problems: MutableList<ConfigProblem>,
) {
    val rawReplacement = (entry.value as? TomlValue.Text)?.value
    if (rawReplacement == null) {
        problems += ConfigProblem(entry.line, "alias replacement for `${entry.key}` must be a string", ConfigSeverity.Error)
        return
    }
    val phrase = spokenPhrase(entry.key)
    val replacement = rawReplacement.dictationSingleLine().trim()
    if (phrase.length !in 1..120) {
        problems += ConfigProblem(entry.line, "spoken phrase must be 1..120 characters", ConfigSeverity.Error)
        return
    }
    if (replacement.length !in 1..512) {
        problems += ConfigProblem(entry.line, "replacement for `$phrase` must be 1..512 characters", ConfigSeverity.Error)
        return
    }
    val previous = seen[phrase]
    if (previous != null) {
        problems += ConfigProblem(
            entry.line,
            "duplicate spoken phrase `$phrase` (already defined on line ${previous.first})",
            ConfigSeverity.Error,
        )
        return
    }
    seen[phrase] = entry.line to replacement
}

private fun quoteTomlString(value: String): String = buildString(value.length + 2) {
    append('"')
    for (ch in value) {
        when {
            ch == '\\' -> append("\\\\")
            ch == '"' -> append("\\\"")
            ch == '\n' -> append("\\n")
            ch == '\r' -> append("\\r")
            ch == '\t' -> append("\\t")
            ch.code < 0x20 || ch.code == 0x7F -> append("\\u%04x".format(Locale.ROOT, ch.code))
            else -> append(ch)
        }
    }
    append('"')
}
