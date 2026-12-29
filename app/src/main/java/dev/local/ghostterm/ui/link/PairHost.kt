package dev.local.ghostterm.ui.link

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.DecodeHintType
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.ScanOptions
import dev.local.ghostterm.link.Pairing
import dev.local.ghostterm.ui.components.edgeToEdgeScroll
import dev.local.ghostterm.ui.terminal.LocalTerminalServices
import dev.local.ghostterm.ui.theme.GlassRole
import dev.local.ghostterm.ui.theme.glass

// Terminal themes can invert the foreground and background of the QR modules.
internal fun invitationScanOptions() = ScanOptions()
    .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
    .addExtra(Intents.Scan.SCAN_TYPE, Intents.Scan.MIXED_SCAN)
    .addExtra(DecodeHintType.TRY_HARDER.name, true)
    .setOrientationLocked(false)
    .setPrompt("Fit the whole QR code and its border inside the frame.")
    .setBeepEnabled(false)

@Composable
internal fun PairHost(invitation: String?, consumed: () -> Unit, scan: () -> Unit, done: () -> Unit) {
    val request = CurrentLinks.current.pairing()
    val devices by LocalTerminalServices.current.config.observeDeviceNames().collectAsStateWithLifecycle()
    var name by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    LaunchedEffect(request.complete) { if (request.complete) done() }
    LaunchedEffect(invitation) {
        if (invitation != null) {
            request.edit(invitation)
            consumed()
        }
    }
    BackHandler(onBack = done)
    Column(
        Modifier.fillMaxSize().edgeToEdgeScroll().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        TextButton(onClick = done) { Text("‹ Ghost Link") }
        Text("Pair a host", style = MaterialTheme.typography.headlineMedium)
        PairCard(role = GlassRole.Panel, spacing = 0.dp) {
            Text("Start ghostd on your computer and run ghostctl invite or ghostctl pair --code. Only pair with a host you trust.")
        }
        if (!request.waiting && !request.resolving) {
            PairHostInput(request, name, onNameChange = { name = it.take(48) }, scan = scan)
        }
        if (request.resolving) PairCodeProgress(onCancel = request::cancelResolve)
        if (request.saving) PairCard(role = GlassRole.Raised, spacing = 0.dp) { Text("Saving host…") }
        else request.resolved?.let { resolved ->
            PairHostApproval(
                hostId = resolved.hostId,
                existingLocalName = devices.localName(resolved.hostId),
                deviceId = request.deviceId,
                waiting = request.waiting,
                onPair = { request.pair(name) },
                cancel = done,
            )
        }
        if (request.invalidInvitation || request.error.isNotEmpty()) {
            PairCard(role = GlassRole.Error, spacing = 6.dp) {
                if (request.invalidInvitation) Text("Invalid invitation", color = MaterialTheme.colorScheme.error)
                if (request.error.isNotEmpty()) Text(request.error, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun PairCard(
    role: GlassRole,
    spacing: Dp = 12.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(20.dp)
    Surface(
        modifier = Modifier.fillMaxWidth().glass(role = role, shape = shape),
        shape = shape,
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(spacing),
            content = content,
        )
    }
}

@Composable
private fun PairHostInput(request: Pairing, name: String, onNameChange: (String) -> Unit, scan: () -> Unit) {
    PairCard(role = GlassRole.Panel) {
        Button(onClick = scan) { Text("Scan QR code") }
        OutlinedTextField(
            value = request.code,
            onValueChange = request::edit,
            label = { Text("Or paste invitation or two-word code") },
            maxLines = 2,
            keyboardOptions = KeyboardOptions(
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Ascii,
                imeAction = if (request.canLookupCode) ImeAction.Done else ImeAction.Default,
            ),
            keyboardActions = KeyboardActions(onDone = { request.resolveCode() }),
        )
        if (request.canLookupCode) {
            Button(onClick = request::resolveCode) { Text("Look up host") }
        }
        OutlinedTextField(name, onNameChange, label = { Text("Host name") }, singleLine = true)
    }
}

@Composable
private fun PairCodeProgress(onCancel: () -> Unit) {
    PairCard(role = GlassRole.Raised, spacing = 0.dp) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Text("Looking up host…", Modifier.weight(1f))
            TextButton(onClick = onCancel) { Text("Cancel") }
        }
    }
}

@Composable
private fun PairHostApproval(
    hostId: String,
    existingLocalName: String?,
    deviceId: String,
    waiting: Boolean,
    onPair: () -> Unit,
    cancel: () -> Unit,
) {
    PairCard(role = GlassRole.Panel, spacing = 8.dp) {
        Text("Check the host ID against ghostd")
        Text(hostId, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        existingLocalName?.let { localName ->
            Text(
                "Local name in config: $localName",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text("This phone")
        Text(deviceId, style = MaterialTheme.typography.bodySmall)
        if (waiting) {
            Text("Compare this phone ID on your computer and approve there within 90 seconds.")
            OutlinedButton(onClick = cancel) { Text("Cancel") }
        } else {
            Button(enabled = deviceId.isNotBlank(), onClick = onPair) { Text("Request pairing") }
        }
    }
}
