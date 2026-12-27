package dev.local.ghostterm.ui.workspace

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.local.ghostterm.control.ControlServer
import dev.local.ghostterm.core.DistroState
import dev.local.ghostterm.core.Environment
import dev.local.ghostterm.ui.components.RowStatus
import dev.local.ghostterm.ui.components.SectionLabel
import dev.local.ghostterm.ui.components.StatusDot
import dev.local.ghostterm.ui.components.edgeToEdgeScroll
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.glass

@Composable
internal fun ControlScreen(state: WorkspaceState, actions: Workspace, window: WorkspaceWindow) {
    Column(
        Modifier.fillMaxSize()
            .edgeToEdgeScroll(sides = WindowInsetsSides.Bottom)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val token = state.token
        ControlStateCard(enabled = token != null)
        if (token == null) {
            Text(
                "Manage distros and sessions from scripts on a connected computer. " +
                    "Enabling control opens a listener on 127.0.0.1 and creates an access token.",
            )
            Button(onClick = actions::enableControl, modifier = Modifier.fillMaxWidth().heightIn(min = ActionHeight)) {
                Text("Enable control")
            }
        } else {
            SectionLabel("Access token")
            TokenCard(
                token = token,
                revealed = state.revealToken,
                onToggleReveal = actions::toggleTokenReveal,
                onCopy = { window.copy("Terminal API token", token, true) },
            )
            ControlCard {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(Modifier.fillMaxWidth().heightIn(min = ActionHeight), verticalAlignment = Alignment.CenterVertically) {
                        Text("Allow dictation normalization", Modifier.weight(1f))
                        Switch(
                            checked = state.allowNormalization,
                            onCheckedChange = actions::setNormalization,
                            modifier = Modifier.semantics { contentDescription = "Allow dictation normalization" },
                        )
                    }
                    Text(
                        "Token holders can apply your personal aliases to supplied text until you turn this off or disable control.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            SectionLabel("Connect over ADB")
            AdbForwardCard(
                port = ControlServer.PORT,
                onCopy = { window.copy("ADB forward command", adbForwardCommand(ControlServer.PORT), false) },
            )
        }

        val alpine = state.distro(Environment.Alpine)
        if (alpine.isReady) {
            HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
            SectionLabel("Alpine")
            val alpineRole = when (alpine) {
                is DistroState.SettingUp -> GlassRole.Raised
                is DistroState.Failed -> GlassRole.Error
                else -> GlassRole.Panel
            }
            ControlCard(role = alpineRole) {
                Column(
                    Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (alpine is DistroState.SettingUp) {
                        Text(alpine.stage)
                        LinearProgressIndicator(
                            Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.surfaceVariant,
                        )
                        TextButton(
                            onClick = { actions.cancelSetup(Environment.Alpine) },
                            modifier = Modifier.heightIn(min = ActionHeight),
                        ) { Text("Cancel setup") }
                    } else {
                        if (alpine is DistroState.Failed) {
                            Text(alpine.message, color = MaterialTheme.colorScheme.error)
                        }
                        WorkspaceGlassAction(
                            label = "Run Alpine setup again",
                            onClick = { actions.setup(Environment.Alpine, rerun = true) },
                        )
                    }
                }
            }
        }

        if (token != null) {
            HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
            Text(
                "Disabling control revokes the access token and closes the listener.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            WorkspaceGlassAction(
                label = "Disable control",
                onClick = actions::disableControl,
                modifier = Modifier.fillMaxWidth(),
                contentColor = MaterialTheme.colorScheme.error,
            )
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

/** The tab's one glass container, so every card shares a radius and a role. */
@Composable
private fun ControlCard(role: GlassRole = GlassRole.Panel, content: @Composable () -> Unit) {
    val shape = MaterialTheme.shapes.large
    Surface(
        modifier = Modifier.fillMaxWidth().glass(role = role, shape = shape),
        shape = shape,
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        content()
    }
}

/** A glass action button with the project's 48 dp primary-target floor, shared by Control and Distros. */
@Composable
internal fun WorkspaceGlassAction(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    val shape = MaterialTheme.shapes.medium
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = ActionHeight).glass(role = GlassRole.Raised, shape = shape),
        shape = shape,
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = Color.Transparent,
            contentColor = contentColor,
        ),
        border = null,
    ) { Text(label) }
}

/**
 * The Control state card: the sage or hollow dot, the state in words, and the address in monospace.
 * Same dot as every other row, so "on" reads the same here as a healthy session does elsewhere.
 */
@Composable
internal fun ControlStateCard(enabled: Boolean) {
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
