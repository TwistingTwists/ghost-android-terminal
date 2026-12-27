package dev.local.ghostterm.ui.dictation

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.local.ghostterm.runtime.ModelInstallation

@Composable
internal fun ModelProgress(installation: ModelInstallation.Installing) {
    val total = installation.total
    val colors = MaterialTheme.colorScheme
    if (total == null) {
        LinearProgressIndicator(
            modifier = Modifier.fillMaxWidth(),
            color = colors.primary,
            trackColor = colors.surfaceVariant,
        )
        return
    }
    val bytes = installation.bytes
    LinearProgressIndicator(
        progress = { bytes.toFloat() / total },
        modifier = Modifier.fillMaxWidth(),
        color = colors.primary,
        trackColor = colors.surfaceVariant,
    )
    Text(
        "%.1f of %.1f MB · %d%%".format(bytes / 1e6, total / 1e6, bytes * 100 / total),
        style = MaterialTheme.typography.bodySmall,
    )
}
