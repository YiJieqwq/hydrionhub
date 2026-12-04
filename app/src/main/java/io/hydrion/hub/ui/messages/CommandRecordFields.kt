package io.hydrion.hub.ui.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R

@Composable
internal fun CommandInput(record: RecordedToolDetail.Shell, arguments: String?) {
    Column(Modifier.fillMaxWidth().testTag("shell-input"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        CommandSectionHeading(stringResource(R.string.turn_input))
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (record.command != null) {
                    CodeBlock(MarkdownBlock.Code("bash", record.command), "", chat = true, code = bashText(record.command))
                } else if (record.directory == null && record.timeout == null) {
                    Text(arguments ?: stringResource(R.string.thread_not_recorded), style = MaterialTheme.typography.bodySmall)
                }
                record.directory?.let { Text("${stringResource(R.string.turn_shell_directory)}: $it", style = MaterialTheme.typography.bodySmall) }
                record.timeout?.let { (key, value) -> Text("$key: $value", style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

@Composable
internal fun CommandOutput(record: RecordedToolDetail.Shell, showStderr: Boolean, selectStderr: (Boolean) -> Unit) {
    val text = when {
        record.hasChannelText -> if (showStderr) record.stderr else record.stdout
        record.plainOutput != null -> record.plainOutput
        else -> record.stdout ?: record.stderr
    }
    val copyText = rememberPlainTextCopier(R.string.turn_text_copied)
    Column(Modifier.fillMaxWidth().testTag("shell-output"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CommandSectionHeading(stringResource(R.string.turn_output), Modifier.weight(1f))
            if (!text.isNullOrEmpty()) IconButton(onClick = { copyText(text) }) {
                Icon(Icons.Outlined.ContentCopy, stringResource(R.string.turn_shell_copy_output), Modifier.size(16.dp))
            }
        }
        if (record.hasChannelText) Row(Modifier.fillMaxWidth().selectableGroup()) {
            for (stderr in listOf(false, true)) {
                val label = if (stderr) "stderr" else "stdout"
                val selected = showStderr == stderr
                Tab(selected = selected, onClick = { selectStderr(stderr) },
                    modifier = Modifier.weight(1f).testTag("shell-channel:$label")
                        .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                            MaterialTheme.shapes.small),
                    selectedContentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant, text = { Text(label) })
            }
        }
        if (text.isNullOrEmpty()) {
            Text(stringResource(if (text == null) R.string.thread_not_recorded else R.string.turn_shell_no_output),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        } else key(showStderr) {
            SelectionContainer {
                Text(text, Modifier.horizontalScroll(rememberScrollState()),
                    fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun CommandSectionHeading(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
}
