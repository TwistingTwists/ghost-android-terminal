package dev.local.ghostterm.link

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import dev.local.ghostterm.ui.input.terminalIo
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Query only on demand. Removing a shortcut must not recreate it on the next visit. */
@Composable
internal fun Discovery(host: Host, online: Boolean, saved: List<Remote>, recover: (Remote) -> Unit) {
    val access = CurrentAccess.current
    val scope = rememberCoroutineScope()
    var loading by remember(host.id) { mutableStateOf(false) }
    var found by remember(host.id) { mutableStateOf<List<String>?>(null) }
    var error by remember(host.id) { mutableStateOf("") }
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(enabled = online && !loading, onClick = {
            loading = true
            found = null
            error = ""
            scope.launch {
                try {
                    val reply = withContext(terminalIo) { access.call(host.ticket, "discover", "") }
                    val ids = reply.lines().filter { it.isNotEmpty() }.distinct()
                    require(ids.size <= 24 && ids.all { it.matches(Regex("[a-zA-Z0-9_-]{1,64}")) })
                    found = ids
                } catch (failure: java.io.IOException) {
                    error = if ("unknown variant" in failure.message.orEmpty()) "Update ghostd to find shells."
                        else LinkStatus.failure(failure.message.orEmpty()).message
                } catch (_: IllegalArgumentException) {
                    error = "Invalid shell list"
                } finally { loading = false }
            }
        }) { Text(if (loading) "Checking…" else "Find running shells") }
        if (found != null) TextButton(onClick = { found = null }) { Text("Hide") }
    }
    if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
    found?.let { ids ->
        if (ids.isEmpty()) Text("No running shells for this phone.")
        ids.forEach { id ->
            val known = saved.find { it.id == id }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(known?.label ?: "Shell · ${id.take(8)}", Modifier.weight(1f))
                if (known != null) Text("Saved", style = MaterialTheme.typography.labelMedium)
                else TextButton(onClick = { recover(Remote(id, "Shell · ${id.take(8)}", host.id, privateHistory = true)) }) {
                    Text("Save shortcut")
                }
            }
        }
        if (ids.any { id -> saved.none { it.id == id } }) {
            Text("Recovered shortcuts start with private history.", style = MaterialTheme.typography.bodySmall)
        }
    }
}
