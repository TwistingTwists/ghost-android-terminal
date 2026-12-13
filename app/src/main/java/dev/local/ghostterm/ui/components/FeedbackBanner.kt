package dev.local.ghostterm.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.local.ghostterm.core.Feedback

@Composable
internal fun FeedbackBanner(feedback: Feedback) {
    val message by feedback.observe().collectAsStateWithLifecycle()
    message?.let { text ->
        Row(
            Modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
            TextButton(onClick = feedback::clear) { Text("Dismiss") }
        }
    }
}
