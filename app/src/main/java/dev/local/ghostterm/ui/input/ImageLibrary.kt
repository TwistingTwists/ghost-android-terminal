package dev.local.ghostterm.ui.input

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.io.appDispatchers
import java.io.File
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Saved-image deletion confirmation and error state.
 *
 * ```
 *   Browsing(deleteFailed=false) --[select(file)]--> ConfirmDelete(file)
 *      ^                                                  |         |
 *      +-------------[cancel / delete ok]-----------------+         |
 *      +-------------[delete failed -> deleteFailed=true]-----------+
 * ```
 */
private sealed interface LibraryState {
    data class Browsing(val deleteFailed: Boolean = false) : LibraryState
    data class ConfirmDelete(val file: File) : LibraryState
}

@Composable
internal fun ImageLibrary(close: () -> Unit) {
    val context = LocalContext.current
    val io = context.appDispatchers.io
    val folder = File(context.filesDir, "pasted-images")
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    var state by remember { mutableStateOf<LibraryState>(LibraryState.Browsing()) }
    val files by produceState<List<Pair<File, Long>>?>(null, revision, io) {
        value = withContext(io) {
            folder.listFiles().orEmpty().filter {
                it.name.startsWith("paste-") && !it.name.endsWith(".part") &&
                    !java.nio.file.Files.isSymbolicLink(it.toPath()) && it.isFile
            }.sortedByDescending { it.lastModified() }.map { it to it.length() }
        }
    }
    AlertDialog(onDismissRequest = close, title = { Text("Saved images") }, text = {
        Column {
            Text("On this phone · " + (files?.let { "${it.size} ${if (it.size == 1) "file" else "files"} · ${it.sumOf { row -> row.second }} bytes" } ?: "Loading…"))
            Text("Linked images stay on the host, even in private shells. Run ghostd images there to see usage and ghostd images --remove NAME to delete a file.",
                style = MaterialTheme.typography.bodySmall)
            if ((state as? LibraryState.Browsing)?.deleteFailed == true) Text("Could not delete the image.")
            LazyColumn(Modifier.heightIn(max = 320.dp)) {
                items(files.orEmpty(), key = { it.first.name }) { (file, size) ->
                    Row {
                        Text("${file.name}\n$size bytes", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        TextButton({ state = LibraryState.ConfirmDelete(file) }) { Text("Delete") }
                    }
                }
            }
        }
    }, confirmButton = { TextButton(close) { Text("Done") } })
    (state as? LibraryState.ConfirmDelete)?.let { confirm ->
        val file = confirm.file
        AlertDialog(onDismissRequest = { state = LibraryState.Browsing() }, title = { Text("Delete ${file.name}?") },
            text = { Text("Commands using this path will lose access.") },
            dismissButton = { TextButton({ state = LibraryState.Browsing() }) { Text("Cancel") } },
            confirmButton = {
                TextButton({
                    state = LibraryState.Browsing()
                    scope.launch {
                        val failed = !withContext(io) { file.delete() }
                        state = LibraryState.Browsing(deleteFailed = failed)
                        revision++
                    }
                }) { Text("Delete") }
            })
    }
}
