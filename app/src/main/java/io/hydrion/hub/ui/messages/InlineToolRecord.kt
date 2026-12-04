package io.hydrion.hub.ui.messages

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.model.ReplyToolCall
import io.hydrion.hub.model.ToolRecordText
import io.hydrion.hub.ui.theme.HubShapes

/** Only the bounded display record is available here. Partial wire arguments are not display fields. */
internal class InlineToolRecord private constructor(val arguments: String?, val result: String?,
    val structured: RecordedToolDetail?) {
    companion object {
        fun from(call: ReplyToolCall): InlineToolRecord? {
            val privacy = ToolRecordText()
            val arguments = call.arguments?.let(privacy::arguments)
            val result = call.result?.let(privacy::display)
            if (arguments == null && result == null) return null
            val safe = call.copy(arguments = arguments, result = result)
            return InlineToolRecord(arguments, result, safe.recordedDetail())
        }
    }
}

@Composable
internal fun InlineToolFields(record: InlineToolRecord, query: String, openRecord: () -> Unit) {
    SelectionContainer {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            when (val item = record.structured) {
                is RecordedToolDetail.Shell -> {
                    item.command?.let { InlineField(R.string.turn_tool_arguments, bashText(it), monospace = true) }
                    item.directory?.let { InlineField(R.string.turn_shell_directory, highlighted(it, query), monospace = true) }
                    item.exit?.let { ShellExitLabel(it) }
                    item.stdout?.let { InlineField(R.string.turn_shell_stdout, highlighted(it, query), monospace = true,
                        openRecord = openRecord) }
                    item.stderr?.let { InlineField(null, highlighted(it, query), monospace = true, literalLabel = "stderr",
                        openRecord = openRecord) }
                    if (item.command == null && record.arguments != null)
                        InlineField(R.string.turn_tool_arguments, highlighted(record.arguments, query), monospace = true)
                }
                is RecordedToolDetail.Search -> {
                    if (item.queries.isNotEmpty()) InlineField(R.string.turn_search_query, highlighted(item.queries.joinToString("\n"), query))
                    if (item.parameters.isNotEmpty()) InlineField(R.string.turn_tool_arguments,
                        highlighted(item.parameters.entries.joinToString("\n") { "${it.key}: ${it.value}" }, query))
                    item.summary?.let { InlineField(R.string.turn_search_summary, highlighted(it, query), openRecord = openRecord) }
                    if (item.sources.isNotEmpty()) {
                        val sources = item.sources.take(8).joinToString("\n") { it.title ?: it.snippet ?: it.url.orEmpty() }
                        InlineField(R.string.turn_search_sources, highlighted(sources, query), openRecord = openRecord)
                    } else if (item.recordedEmpty) Text(stringResource(R.string.turn_search_no_sources),
                        style = MaterialTheme.typography.bodySmall)
                }
                null -> {
                    record.arguments?.let { InlineField(R.string.turn_tool_arguments, highlighted(it, query), monospace = true) }
                    record.result?.let { InlineField(R.string.turn_tool_result, highlighted(it, query), openRecord = openRecord) }
                }
            }
        }
    }
}

@Composable
private fun InlineField(label: Int?, value: AnnotatedString, monospace: Boolean = false,
    literalLabel: String? = null, openRecord: (() -> Unit)? = null) {
    val ink = LocalContentColor.current
    val caption = label?.let { stringResource(it) } ?: literalLabel.orEmpty()
    val action = if (openRecord == null) Modifier else Modifier.clickable(interactionSource = null, indication = StepIndication,
        role = Role.Button, onClickLabel = stringResource(R.string.turn_tool_details), onClick = openRecord)
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(caption, style = MaterialTheme.typography.labelSmall, color = ink.copy(alpha = .72f))
        if (monospace) {
            Box(action.background(Color(0xFF1B2023), HubShapes.Small)
                .semantics { stateDescription = caption }.padding(horizontal = 8.dp, vertical = 6.dp)) {
                Text(value, color = Color(0xFFDCE2E5), fontFamily = FontFamily.Monospace, fontSize = 11.sp,
                    lineHeight = 14.sp, maxLines = 8, overflow = TextOverflow.Ellipsis)
            }
        } else Text(value, Modifier.fillMaxWidth().then(action), color = if (LocalMessageStyle.current.tone == MessageTone.Dark)
            Color(0xFFBFE5F6) else ink.copy(alpha = .8f), fontSize = 12.sp, lineHeight = 16.8.sp,
            letterSpacing = 0.sp, maxLines = 4, overflow = TextOverflow.Ellipsis)
    }
}
