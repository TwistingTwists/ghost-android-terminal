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
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class SavedImage(
    val file: File,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
)

/**
 * Lists completed pasted images using a single `NOFOLLOW_LINKS` attribute read per matching entry
 * and sorts in memory by cached modification timestamp (newest first).
 */
internal fun listSavedImages(folder: File): List<SavedImage> {
    val dirPath = folder.toPath()
    if (!Files.isDirectory(dirPath)) return emptyList()
    val result = ArrayList<SavedImage>()
    try {
        Files.newDirectoryStream(dirPath).use { stream ->
            for (entry in stream) {
                val name = entry.fileName?.toString() ?: continue
                if (!name.startsWith("paste-") || name.endsWith(".part")) continue
                val attrs = try {
                    Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (_: IOException) {
                    continue
                }
                if (!attrs.isRegularFile) continue
                result.add(
                    SavedImage(
                        file = entry.toFile(),
                        sizeBytes = attrs.size(),
                        lastModifiedMs = attrs.lastModifiedTime().toMillis(),
                    ),
                )
            }
        }
    } catch (_: IOException) {
        return emptyList()
    } catch (_: DirectoryIteratorException) {
        return emptyList()
    }
    result.sortByDescending { it.lastModifiedMs }
    return result
}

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
    val folder = remember(context) { File(context.filesDir, "pasted-images") }
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<LibraryState>(LibraryState.Browsing()) }
    var files by remember { mutableStateOf<List<SavedImage>?>(null) }
    LaunchedEffect(folder, io) {
        files = withContext(io) { listSavedImages(folder) }
    }
    AlertDialog(onDismissRequest = close, title = { Text("Saved images") }, text = {
        Column {
            Text("On this phone · " + (files?.let { "${it.size} ${if (it.size == 1) "file" else "files"} · ${it.sumOf { row -> row.sizeBytes }} bytes" } ?: "Loading…"))
            Text("Linked images stay on the host, even in private shells. Run ghostd images there to see usage and ghostd images --remove NAME to delete a file.",
                style = MaterialTheme.typography.bodySmall)
            if ((state as? LibraryState.Browsing)?.deleteFailed == true) Text("Could not delete the image.")
            LazyColumn(Modifier.heightIn(max = 320.dp)) {
                items(files.orEmpty(), key = { it.file.name }) { image ->
                    Row {
                        Text("${image.file.name}\n${image.sizeBytes} bytes", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        TextButton({ state = LibraryState.ConfirmDelete(image.file) }) { Text("Delete") }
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
                        val removed = withContext(io) { file.delete() || !file.exists() }
                        if (removed) files = files?.filterNot { it.file == file }
                        state = LibraryState.Browsing(deleteFailed = !removed)
                    }
                }) { Text("Delete") }
            })
    }
}
