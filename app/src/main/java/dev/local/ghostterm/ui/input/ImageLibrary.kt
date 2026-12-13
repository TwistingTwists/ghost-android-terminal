package dev.local.ghostterm.ui.input

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ImageLibrary(close: () -> Unit) {
    val folder = File(LocalContext.current.filesDir, "pasted-images")
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf<File?>(null) }
    var failed by remember { mutableStateOf(false) }
    val files by produceState<List<Pair<File, Long>>?>(null, revision) {
        value = withContext(terminalIo) {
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
            if (failed) Text("Could not delete the image.")
            LazyColumn(Modifier.heightIn(max = 320.dp)) {
                items(files.orEmpty(), key = { it.first.name }) { (file, size) ->
                    Row {
                        Text("${file.name}\n$size bytes", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        TextButton({ selected = file }) { Text("Delete") }
                    }
                }
            }
        }
    }, confirmButton = { TextButton(close) { Text("Done") } })
    selected?.let { file ->
        AlertDialog(onDismissRequest = { selected = null }, title = { Text("Delete ${file.name}?") },
            text = { Text("Commands using this path will lose access.") },
            dismissButton = { TextButton({ selected = null }) { Text("Cancel") } },
            confirmButton = {
                TextButton({
                    selected = null
                    scope.launch {
                        failed = !withContext(terminalIo) { file.delete() }
                        revision++
                    }
                }) { Text("Delete") }
            })
    }
}
