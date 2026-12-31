package dev.local.ghostterm.core.config

/**
 * Parses the file's text. Never throws; problems come back in the result.
 *
 * A [ConfigSeverity.Error] — bad syntax, a missing or unusable `version`, or a known setting with
 * a value this release cannot apply — blocks the whole candidate, so `config` comes back as the
 * defaults. The parser still reads every setting first, so one pass reports every semantic issue
 * it can. [ConfigSeverity.Warning] costs only the setting it names: unknown sections and keys,
 * and settings a later release adds, leave the rest of the file active.
 */
fun parseConfig(text: String): ConfigResult {
    val document = try {
        Toml.parse(text)
    } catch (error: TomlParseException) {
        return ConfigResult(
            TerminalConfig(),
            listOf(ConfigProblem(error.line, error.message ?: "invalid syntax", ConfigSeverity.Error)),
        )
    }

    val problems = Problems()
    val version = readVersion(document, problems)
    // A version this release cannot use makes every other diagnostic a guess, so stop there.
    if (problems.hasError) return ConfigResult(TerminalConfig(), problems.all())
    val bar = readBar(document, problems)
    val terminal = readTerminal(document, problems)
    val devices = readDevices(document, problems)
    var debug = true
    var adaptiveRecovery = false
    for (entry in document.entries) {
        val table = entry.table ?: continue
        if (table.array || table.path != linkPath) continue
        when (entry.key) {
            "debug" -> debug = readBoolean(entry, "link.debug", debug, problems)
            "adaptiveRecovery" -> adaptiveRecovery = readBoolean(
                entry, "link.adaptiveRecovery", adaptiveRecovery, problems,
            )
            else -> problems.warn(entry.line, "unknown setting `link.${entry.key}`")
        }
    }
    // A known setting with an unusable value rejects the file as a whole.
    if (problems.hasError) return ConfigResult(TerminalConfig(), problems.all())
    return ConfigResult(
        TerminalConfig(
            version = version,
            bar = bar,
            terminal = terminal,
            linkDebug = debug,
            linkAdaptiveRecovery = adaptiveRecovery,
            devices = devices,
        ),
        problems.all(),
    )
}

/**
 * Parses, then migrates from an older version.
 *
 * Version 1 is the first schema that ever shipped, so the ladder is empty today; a file that is
 * older than [OLDEST_CONFIG_VERSION] is an error instead of a guess.
 */
fun loadConfig(text: String): ConfigResult = migrateConfig(parseConfig(text))

/**
 * Walks the migration ladder from the file's version up to [CURRENT_CONFIG_VERSION].
 *
 * Version 1 is the oldest schema, so there is no step to take yet: this refuses anything below it
 * and passes a current file through. Each later schema adds one branch here that rewrites the
 * settings the older one spelled differently.
 */
internal fun migrateConfig(result: ConfigResult): ConfigResult {
    if (!result.valid) return result
    val version = result.config.version
    if (version == CURRENT_CONFIG_VERSION) return result
    if (version < OLDEST_CONFIG_VERSION) {
        return ConfigResult(
            TerminalConfig(),
            result.problems + ConfigProblem(
                line = 0,
                message = "config version $version cannot be migrated to version $CURRENT_CONFIG_VERSION",
                severity = ConfigSeverity.Error,
            ),
        )
    }
    return result.copy(
        config = result.config.copy(version = CURRENT_CONFIG_VERSION),
        problems = result.problems + ConfigProblem(
            line = 0,
            message = "config version $version was read as version $CURRENT_CONFIG_VERSION; " +
                "no settings differ between the two",
            severity = ConfigSeverity.Warning,
        ),
    )
}

/**
 * The file the app writes when it creates the config for the first time.
 *
 * It spells out the shipped bar so the file documents itself, and leaves `expanded_keys` out
 * because the omitted value already means "the arrow and page keys in the shipped order".
 */
fun defaultConfigText(): String = """
    # Ghost Terminal configuration. Open it from Terminal options -> Terminal config.
    version = 1

    [terminal]
    # Extra space inside the terminal viewport, in dp. 0 to 64, applies in fullscreen too.
    margin_top_dp = 0
    margin_left_dp = 0
    # "stay" where you are, "follow" input, or "back" to follow with a return button.
    scroll_on_input = "stay"
    # Terminal colours: "dark", "light", or "system" to follow Android.
    theme = "dark"

    [bar]
    # "always", "keyboard" while the keyboard is up, or "hidden".
    visible = "always"
    # "follow" the rule above, "always", "hidden", or "keyboard" in fullscreen only.
    fullscreen = "follow"
    reveal_on_tap = true
    keys = ["esc", "ctrl", "tab", "interrupt", "arrows", "dictation", "keyboard", "exit_fullscreen"]
    expanded_row = true
    pin_modifiers = "auto"

    # [bar.labels]
    # interrupt = "Kill"

    # [[bar.custom]]
    # label = "Clr"
    # send = "clear\n"
""".trimIndent()

private fun readVersion(document: TomlDocument, problems: Problems): Int {
    val entry = document.entries.firstOrNull { it.table == null && it.key == "version" }
    if (entry == null) {
        problems.error(0, "missing `version`; the file must start with `version = 1`")
        return CURRENT_CONFIG_VERSION
    }
    val number = (entry.value as? TomlValue.Number)?.value
    if (number == null) {
        problems.error(entry.line, "`version` must be an integer, not ${entry.value.describe()}")
        return CURRENT_CONFIG_VERSION
    }
    return when {
        number < OLDEST_CONFIG_VERSION -> {
            problems.error(
                entry.line,
                "config version $number predates version $OLDEST_CONFIG_VERSION and cannot be migrated",
            )
            CURRENT_CONFIG_VERSION
        }
        number > CURRENT_CONFIG_VERSION -> {
            problems.error(
                entry.line,
                "config version $number is newer than this app understands " +
                    "(it reads version $CURRENT_CONFIG_VERSION)",
            )
            CURRENT_CONFIG_VERSION
        }
        else -> number.toInt()
    }
}

private val linkPath = listOf("link")
private val barPath = listOf("bar")
private val labelPath = listOf("bar", "labels")
private val customPath = listOf("bar", "custom")
private val terminalPath = listOf("terminal")
private val devicesPath = listOf("devices")
private val deviceNamesPath = DEVICE_NAMES_SECTION
private val barSettings = setOf(
    "visible", "fullscreen", "reveal_on_tap", "keys",
    "expanded_row", "expanded_keys", "pin_modifiers",
)

private fun readBar(document: TomlDocument, problems: Problems): BarConfig {
    var visible = BarVisibility.Always
    var fullscreen = FullscreenBar.Follow
    var revealOnTap = true
    var keys = defaultBarKeys()
    var expandedRow = true
    var pinModifiers = ModifierPinning.Auto
    var expandedKeys = defaultExpandedKeys()
    val labels = LinkedHashMap<BarKey, String>()
    val customFields = mutableListOf<TomlEntry>()
    val custom = mutableListOf<CustomKey>()

    for (entry in document.entries) {
        val table = entry.table
        if (table == null) {
            if (entry.key != "version") problems.warn(entry.line, "unknown setting `${entry.key}`")
            continue
        }
        when {
            table.array && table.path == customPath -> customFields += entry

            table.array -> problems.unknownSection(table)

            table.path == barPath -> when {
                entry.key !in barSettings -> problems.warn(entry.line, "unknown setting `bar.${entry.key}`")
                entry.key == "visible" -> visible = readEnum(
                    entry, BarVisibility.entries, { it.configName }, visible, "bar.visible", problems,
                )
                entry.key == "fullscreen" -> fullscreen = readEnum(
                    entry, FullscreenBar.entries, { it.configName }, fullscreen, "bar.fullscreen", problems,
                )
                entry.key == "reveal_on_tap" -> revealOnTap = readBoolean(entry, "bar.reveal_on_tap", revealOnTap, problems)
                entry.key == "keys" -> readKeys(entry, "bar.keys", problems)?.let { keys = it }
                entry.key == "expanded_row" -> expandedRow = readBoolean(entry, "bar.expanded_row", expandedRow, problems)
                entry.key == "expanded_keys" -> {
                    val read = readKeys(entry, "bar.expanded_keys", problems, expandGroup = true)
                    if (read != null) expandedKeys = read
                }
                entry.key == "pin_modifiers" -> pinModifiers = readEnum(
                    entry, ModifierPinning.entries, { it.configName }, pinModifiers, "bar.pin_modifiers", problems,
                )
            }

            table.path == labelPath -> readLabel(entry, labels, problems)

            table.path == terminalPath ||
                table.path == linkPath ||
                table.path == devicesPath ||
                table.path == deviceNamesPath -> {}

            else -> problems.unknownSection(table)
        }
    }

    // Each `[[bar.custom]]` is one key: its fields were collected table by table above.
    for (fields in customFields.groupBy { requireNotNull(it.table).id }.values) {
        readCustomKey(fields, problems)?.let { custom += it }
    }

    return BarConfig(
        visible = visible,
        fullscreen = fullscreen,
        revealOnTap = revealOnTap,
        keys = keys,
        expandedRow = expandedRow,
        pinModifiers = pinModifiers,
        labels = labels,
        custom = custom,
        expandedKeys = expandedKeys,
    )
}

private fun readTerminal(document: TomlDocument, problems: Problems): TerminalLayoutConfig {
    var marginTopDp = MIN_TERMINAL_MARGIN_DP
    var marginLeftDp = MIN_TERMINAL_MARGIN_DP
    var scrollOnInput = ScrollOnInput.Stay
    var theme = TerminalTheme.Dark

    for (entry in document.entries) {
        val table = entry.table ?: continue
        if (table.array || table.path != terminalPath) continue
        when (entry.key) {
            "margin_top_dp" -> marginTopDp = readMarginDp(
                entry, "terminal.margin_top_dp", marginTopDp, problems,
            )
            "margin_left_dp" -> marginLeftDp = readMarginDp(
                entry, "terminal.margin_left_dp", marginLeftDp, problems,
            )
            "scroll_on_input" -> scrollOnInput = readEnum(
                entry, ScrollOnInput.entries, { it.configName }, scrollOnInput, "terminal.scroll_on_input", problems,
            )
            "theme" -> theme = readEnum(
                entry, TerminalTheme.entries, { it.configName }, theme, "terminal.theme", problems,
            )
            else -> problems.warn(entry.line, "unknown setting `terminal.${entry.key}`")
        }
    }

    return TerminalLayoutConfig(marginTopDp, marginLeftDp, scrollOnInput, theme)
}

private fun readDevices(document: TomlDocument, problems: Problems): DevicesConfig {
    val names = LinkedHashMap<String, String>()
    val seenLines = HashMap<String, Int>()

    for (entry in document.entries) {
        val table = entry.table ?: continue
        if (table.array) continue
        when (table.path) {
            devicesPath -> problems.warn(entry.line, "unknown setting `devices.${entry.key}`")
            deviceNamesPath -> readDeviceName(entry, names, seenLines, problems)
        }
    }

    return DevicesConfig(names = names.toMap())
}

private fun readDeviceName(
    entry: TomlEntry,
    names: MutableMap<String, String>,
    seenLines: MutableMap<String, Int>,
    problems: Problems,
) {
    val deviceId = validateDeviceId(entry.key)
    if (deviceId == null) {
        problems.error(
            entry.line,
            "device ID in `devices.names` must not be blank or contain control characters",
        )
        return
    }
    val previousLine = seenLines[deviceId]
    if (previousLine != null) {
        problems.error(
            entry.line,
            "duplicate device name for `$deviceId` (already defined on line $previousLine)",
        )
        return
    }
    seenLines[deviceId] = entry.line
    val raw = (entry.value as? TomlValue.Text)?.value
    if (raw == null) {
        problems.error(
            entry.line,
            "`devices.names.$deviceId` must be a string, not ${entry.value.describe()}",
        )
        return
    }
    when (val check = validateDeviceName(raw)) {
        is DeviceNameValidation.Invalid ->
            problems.error(entry.line, "`devices.names.$deviceId` ${check.reason}")
        is DeviceNameValidation.Valid -> names[deviceId] = check.normalized
    }
}

/** Reads a dp margin, which must be a whole number inside the accepted range. */
private fun readMarginDp(entry: TomlEntry, setting: String, default: Int, problems: Problems): Int {
    val number = (entry.value as? TomlValue.Number)?.value
    if (number == null) {
        problems.error(
            entry.line,
            "`$setting` must be a whole number from $MIN_TERMINAL_MARGIN_DP to " +
                "$MAX_TERMINAL_MARGIN_DP, not ${entry.value.describe()}",
        )
        return default
    }
    if (number < MIN_TERMINAL_MARGIN_DP || number > MAX_TERMINAL_MARGIN_DP) {
        problems.error(
            entry.line,
            "`$setting` must be from $MIN_TERMINAL_MARGIN_DP to $MAX_TERMINAL_MARGIN_DP dp, not $number",
        )
        return default
    }
    return number.toInt()
}

private fun readLabel(entry: TomlEntry, labels: MutableMap<BarKey, String>, problems: Problems) {
    val key = barKeyFromConfigName(entry.key)
    if (key == null) {
        problems.warn(entry.line, "unknown key `${entry.key}` in `bar.labels`")
        return
    }
    val label = (entry.value as? TomlValue.Text)?.value
    if (label == null) {
        problems.error(entry.line, "`bar.labels.${entry.key}` must be a string, not ${entry.value.describe()}")
        return
    }
    labels[key] = label
}

private fun readCustomKey(fields: List<TomlEntry>, problems: Problems): CustomKey? {
    val table = requireNotNull(fields.first().table)
    var label: String? = null
    var labelLine = table.line
    var send: String? = null
    var sendLine = table.line
    var key: BarKey? = null
    var keyInvalid = false
    var description = ""

    for (field in fields) {
        when (field.key) {
            "label" -> {
                val value = (field.value as? TomlValue.Text)?.value
                if (value == null) {
                    problems.error(field.line, "`label` of a custom key must be a string, not ${field.value.describe()}")
                } else {
                    label = value
                    labelLine = field.line
                }
            }
            "send" -> {
                val value = (field.value as? TomlValue.Text)?.value
                if (value == null) {
                    problems.error(field.line, "`send` of a custom key must be a string, not ${field.value.describe()}")
                } else {
                    send = value
                    sendLine = field.line
                }
            }
            "key" -> {
                val name = (field.value as? TomlValue.Text)?.value
                val parsed = name?.let { barKeyFromConfigName(it) }
                if (name == null) {
                    problems.error(field.line, "`key` of a custom key must be a string, not ${field.value.describe()}")
                    keyInvalid = true
                } else if (parsed == null) {
                    problems.error(field.line, "unknown key `$name` in a custom key")
                    keyInvalid = true
                } else if (parsed == BarKey.Arrows) {
                    problems.error(field.line, "a custom key cannot reuse the `arrows` group")
                    keyInvalid = true
                } else {
                    key = parsed
                }
            }
            "description" -> {
                val value = (field.value as? TomlValue.Text)?.value
                if (value == null) {
                    problems.error(
                        field.line,
                        "`description` of a custom key must be a string, not ${field.value.describe()}",
                    )
                } else {
                    description = value
                }
            }
            else -> problems.warn(field.line, "unknown setting `bar.custom.${field.key}`")
        }
    }

    if (label == null) {
        if (!fields.any { it.key == "label" }) problems.error(table.line, "a custom key needs a `label`")
        return null
    }
    if (send != null && (key != null || keyInvalid)) {
        problems.error(sendLine, "a custom key takes `send` or `key`, not both")
        return null
    }
    if (send == null && key == null) {
        if (!keyInvalid) problems.error(labelLine, "custom key \"$label\" needs `send` or `key`")
        return null
    }
    return CustomKey(label = label, send = send, key = key, description = description)
}

private fun <T> readEnum(
    entry: TomlEntry,
    values: List<T>,
    nameOf: (T) -> String,
    default: T,
    setting: String,
    problems: Problems,
): T {
    val raw = (entry.value as? TomlValue.Text)?.value
    val parsed = raw?.let { text -> values.firstOrNull { nameOf(it) == text } }
    if (parsed == null) {
        problems.error(
            entry.line,
            "`$setting` must be one of ${values.joinToString(", ") { "\"${nameOf(it)}\"" }}, " +
                "not ${entry.value.describe()}",
        )
        return default
    }
    return parsed
}

private fun readBoolean(entry: TomlEntry, setting: String, default: Boolean, problems: Problems): Boolean {
    val parsed = (entry.value as? TomlValue.Flag)?.value
    if (parsed == null) {
        problems.error(
            entry.line,
            "`$setting` must be true or false, not ${entry.value.describe()}",
        )
        return default
    }
    return parsed
}

/**
 * Reads an array of key names. Null means the value was not an array at all.
 *
 * With [expandGroup], `arrows` stands for the group's members — which is what makes an explicit
 * `expanded_keys = ["arrows"]` the default again — instead of being a nested group marker.
 */
private fun readKeys(
    entry: TomlEntry,
    setting: String,
    problems: Problems,
    expandGroup: Boolean = false,
): List<BarKey>? {
    val items = (entry.value as? TomlValue.Items)?.values
    if (items == null) {
        problems.error(entry.line, "`$setting` must be an array of key names, not ${entry.value.describe()}")
        return null
    }
    val keys = mutableListOf<BarKey>()
    for (item in items) {
        val name = (item as? TomlValue.Text)?.value
        val key = name?.let { barKeyFromConfigName(it) }
        when {
            name == null -> problems.error(entry.line, "`$setting` holds a non-string ${item.describe()}")
            key == null -> problems.error(entry.line, "unknown key \"$name\" in `$setting`")
            expandGroup && key == BarKey.Arrows -> keys += defaultExpandedKeys()
            else -> keys += key
        }
    }
    return keys
}

private fun TomlValue.describe(): String = when (this) {
    is TomlValue.Text -> "\"$value\""
    is TomlValue.Flag -> value.toString()
    is TomlValue.Number -> value.toString()
    is TomlValue.Items -> "an array"
    is TomlValue.Inline -> "an inline table"
}

private class Problems {
    private val items = mutableListOf<ConfigProblem>()
    private val warnedSections = mutableSetOf<Int>()

    val hasError: Boolean get() = items.any { it.severity == ConfigSeverity.Error }

    fun warn(line: Int, message: String) {
        items += ConfigProblem(line, message, ConfigSeverity.Warning)
    }

    fun error(line: Int, message: String) {
        items += ConfigProblem(line, message, ConfigSeverity.Error)
    }

    fun unknownSection(table: TomlTable) {
        if (!warnedSections.add(table.id)) return
        warn(table.line, "unknown section [${table.path.joinToString(".")}]")
    }

    fun all(): List<ConfigProblem> = items.toList()
}
