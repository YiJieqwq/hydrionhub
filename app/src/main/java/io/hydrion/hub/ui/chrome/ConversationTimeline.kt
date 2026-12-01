package io.hydrion.hub.ui.chrome

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.ReplyStep
import io.hydrion.hub.model.Role
import io.hydrion.hub.ui.messages.ReplyBlock
import io.hydrion.hub.ui.messages.messageTime
import io.hydrion.hub.ui.messages.replyBlocks
import io.hydrion.hub.ui.messages.shellToolNames
import io.hydrion.hub.ui.theme.HubShapes

private val thoughtColor = Color(0xFFBCA2EB)
private val replyColor = Color(0xFF88C4E8)
private val unknownColor = Color(0xFF89909C)

private data class TimelineEvent(val label: Int, val color: Color, val tool: String? = null)

private fun toolEvent(name: String): TimelineEvent {
    val color = when (name) {
        in shellToolNames -> Color(0xFFE7B66F)
        "read_file" -> Color(0xFF80C6A5)
        "web_search_call", "web_search", "web_search_preview", "search_web", "builtin_search", "chat_search" -> Color(0xFF86A5DF)
        else -> Color.hsl(Math.floorMod(name.hashCode(), 360).toFloat(), .48f, .70f)
    }
    return TimelineEvent(R.string.turn_unnamed_tool, color, name.takeIf { it.isNotBlank() })
}

/** Body offsets and ordered steps belong to the displayed reply revision. A request clock cannot order them. */
private fun Message.timelineEvents(): List<TimelineEvent> {
    val unknown = TimelineEvent(R.string.timeline_unordered, unknownColor)
    val thoughtEvent = TimelineEvent(R.string.turn_thinking, thoughtColor)
    val body = TimelineEvent(R.string.timeline_reply, replyColor)
    val calls = toolCalls.withIndex().associate { (i, call) -> (call.slot ?: -1 - i) to call }
    if (replySteps.isEmpty()) {
        if (thought.isNotBlank()) {
            return if (text.isBlank() && calls.isEmpty() && tool == null) listOf(thoughtEvent) else listOf(unknown)
        }
        if (tool != null) return if (text.isBlank() && calls.isEmpty()) listOf(toolEvent(tool)) else listOf(unknown)
        // The old aggregate format does not order tools at the same body offset.
        if (calls.size > 1 && calls.values.distinctBy { it.bodyOffset }.size != calls.size) return listOf(unknown)
    } else {
        if (replySteps.filterIsInstance<ReplyStep.Tool>().map { it.slot }.toSet() != calls.keys ||
            (thought.isNotBlank() && replySteps.none { it is ReplyStep.Thought })) return listOf(unknown)
    }
    if (text.isBlank() && replySteps.isNotEmpty()) return replySteps.map { step ->
        when (step) {
            is ReplyStep.Thought -> thoughtEvent
            is ReplyStep.Tool -> toolEvent(calls.getValue(step.slot).name)
        }
    }
    val blocks = replyBlocks(calls)
    if (blocks.any { it is ReplyBlock.Chain && it.unplaced }) {
        if (calls.size == 1 && text.isBlank() && thought.isBlank()) return listOf(toolEvent(calls.values.single().name))
        return listOf(unknown)
    }
    return buildList {
        for (block in blocks) when (block) {
            is ReplyBlock.Body -> add(body)
            is ReplyBlock.Chain -> for (step in block.steps) add(when (step) {
                is ReplyStep.Thought -> thoughtEvent
                is ReplyStep.Tool -> toolEvent(calls.getValue(step.slot).name)
            })
        }
        if (isEmpty()) add(TimelineEvent(R.string.timeline_no_events, unknownColor))
    }
}

// Each row paints its full share of the same gutter, including the space between turn cards.
// Event rows have a typographic minimum height; the axis never encodes duration.
private fun Modifier.axisBand(color: Color, previous: Color = color, first: Boolean = false, last: Boolean = false) =
    drawBehind {
        val width = 4.dp.toPx()
        val x = if (layoutDirection == LayoutDirection.Ltr) 6.dp.toPx() else size.width - 6.dp.toPx() - width
        val mid = kotlin.math.floor(size.height / 2f)
        if (!first) drawRect(previous, Offset(x, 0f), Size(width, if (last) mid else size.height))
        if (!last) drawRect(color, Offset(x, mid), Size(width, size.height - mid))
        if (first || last) drawCircle(color, width / 2, Offset(x + width / 2, mid))
    }

@Composable
internal fun ConversationTimeline(messages: List<Message>) {
    val replies = remember(messages) { messages.filter { it.role == Role.Assistant } }
    val prompts = remember(messages) { messages.filter { it.role == Role.User }.associateBy { it.id } }
    val colors = MaterialTheme.colorScheme
    LazyColumn(Modifier.fillMaxSize().testTag("thread-timeline-list"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp)) {
        if (replies.isEmpty()) item {
            Text(stringResource(R.string.thread_timeline_empty), color = colors.onSurfaceVariant)
        }
        itemsIndexed(replies, key = { _, msg -> msg.id }) { index, msg ->
            val events = remember(msg) { msg.timelineEvents() }
            Box(Modifier.fillMaxWidth().testTag("timeline-turn-" + msg.id)) {
                Spacer(Modifier.matchParentSize().padding(start = 24.dp, bottom = 12.dp)
                    .background(colors.surfaceContainerHigh, HubShapes.Small))
                Column {
                    val first = index == 0
                    val last = index == replies.lastIndex
                    Column(Modifier.fillMaxWidth().then(if (first) Modifier else Modifier.axisBand(events.first().color))
                        .padding(start = 38.dp, end = 14.dp, top = 14.dp, bottom = 4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.timeline_turn, index + 1), Modifier.weight(1f).semantics { heading() },
                                style = MaterialTheme.typography.titleSmall)
                            Text(messageTime(msg.createdAt), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                        }
                        prompts[msg.replyTo]?.text?.takeIf { it.isNotBlank() }?.let { prompt ->
                            Text(prompt, Modifier.padding(top = 3.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    events.forEachIndexed { i, event ->
                        Box(Modifier.fillMaxWidth().axisBand(event.color,
                            previous = events.getOrNull(i - 1)?.color ?: event.color,
                            first = first && i == 0, last = last && i == events.lastIndex)
                            .testTag("timeline-event-" + msg.id + "-" + i)
                            .heightIn(min = 32.dp).padding(start = 38.dp, end = 14.dp),
                            contentAlignment = Alignment.CenterStart) {
                            Text(event.tool ?: stringResource(event.label), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    Spacer(Modifier.fillMaxWidth().height(23.dp).then(if (last) Modifier else Modifier.axisBand(events.last().color)))
                }
            }
        }
    }
}
