package dev.local.ghostterm.ui.terminal.selection

import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentDialog
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.local.ghostterm.ui.theme.ObsidianTheme
import kotlin.math.roundToInt

/** An editor never owns a selection. Dismissing it discards draft edits. */
internal class SelectionEditor(private val view: View) {
    private var dialog: ComponentDialog? = null

    fun dismiss() {
        dialog?.dismiss()
        dialog = null
    }

    fun bounds(preview: ColumnPreview, apply: (Int, Int) -> Unit) {
        show {
            var left by remember { mutableIntStateOf(preview.initial.first) }
            var right by remember { mutableIntStateOf(preview.initial.last) }
            val text = remember(left, right) { preview.text(left, right) }
            Editor("Adjust bounds", text, "Apply", { apply(left, right) }) {
                Column(Modifier.heightIn(max = 175.dp).verticalScroll(rememberScrollState())) {
                    Text("Left column  ${left + 1}")
                    Slider(left.toFloat(), { left = minOf(right, it.roundToInt()) },
                        valueRange = 0f..preview.last.toFloat())
                    Text("Right column  ${right + 1}")
                    Slider(right.toFloat(), { right = maxOf(left, it.roundToInt()) },
                        valueRange = 0f..preview.last.toFloat())
                }
            }
        }
    }

    fun join(preview: LinePreview, copy: (String) -> Unit) {
        show {
            val checked = remember { mutableStateMapOf<Int, Boolean>() }
            var text by remember { mutableStateOf(preview.original) }
            Editor("Join lines", text, "Copy", { copy(text) }) {
                LazyColumn(Modifier.heightIn(max = 180.dp)) {
                    items(preview.count) { index ->
                        val selected = checked[index] == true
                        Row(Modifier.fillMaxWidth().toggleable(selected) {
                            checked[index] = it
                            preview.change(index, it)
                            text = preview.text()
                        }.padding(vertical = 10.dp)) {
                            Checkbox(selected, onCheckedChange = null)
                            Text("Join after line ${index + 1}  ·  ${preview.beforeBreak(index)}",
                                Modifier.padding(start = 8.dp))
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun Editor(
        title: String, preview: String, action: String, confirm: () -> Unit, controls: @Composable () -> Unit,
    ) {
        Surface(shape = MaterialTheme.shapes.large) {
            Column(Modifier.padding(16.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(preview, Modifier.fillMaxWidth().weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
                    fontFamily = FontFamily.Monospace)
                controls()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = ::dismiss) { Text("Cancel") }
                    Button(onClick = { dismiss(); confirm() }) { Text(action) }
                }
            }
        }
    }

    private fun show(content: @Composable () -> Unit) {
        dismiss()
        val window = ComponentDialog(view.context)
        // These controls never edit text. Keep the terminal IME and PTY size stable underneath.
        window.window?.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        window.setContentView(ComposeView(window.context).apply {
            setContent { ObsidianTheme { content() } }
        })
        window.setOnDismissListener { if (dialog === window) dialog = null }
        dialog = window
        window.show()
    }
}
