package io.hydrion.hub.ui.chrome

import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role as UiRole
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.model.AskUserInbox
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.model.LocalAssistant
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.ReplyStep
import io.hydrion.hub.model.Role
import io.hydrion.hub.ui.messages.ReplyBlock
import io.hydrion.hub.ui.messages.ReplyTimeline
import io.hydrion.hub.ui.messages.ReplyAvatar
import io.hydrion.hub.ui.messages.replyPlainText
import io.hydrion.hub.ui.messages.replyBlocks
import io.hydrion.hub.ui.messages.shellToolNames
import io.hydrion.hub.ui.theme.HubShapes
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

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

private data class TimelineTurn(val prompt: Message?, val replies: List<Message>) {
    val first: Message get() = prompt ?: replies.first()
}

// The visible message sequence already reflects version selection. Assistant continuations stay with their prompt.
private fun List<Message>.timelineTurns(): List<TimelineTurn> = buildList {
    var index = 0
    while (index < this@timelineTurns.size) {
        val prompt = this@timelineTurns[index].takeIf { it.role == Role.User }
        if (prompt != null) index++
        val start = index
        while (index < this@timelineTurns.size && this@timelineTurns[index].role == Role.Assistant) index++
        add(TimelineTurn(prompt, this@timelineTurns.subList(start, index)))
    }
}

private val turnDate = DateTimeFormatter.ofPattern("yy/MM/dd, hh:mm a", Locale.US)
private val whitespace = Regex("""\s+""")

private fun TimelineTurn.preview(): String = buildString {
    for (reply in replies) {
        if (length >= 384) break
        val snippet = replyPlainText(reply.text.take(384 - length)).replace(whitespace, " ").trim()
        if (snippet.isNotEmpty()) {
            if (isNotEmpty()) append(' ')
            append(snippet)
        }
    }
}

// Equal shares describe order only. The final band continues through this item's inter-card gap.
private fun Modifier.turnAxis(events: List<TimelineEvent>, last: Boolean) = drawBehind {
    val gap = if (last) 0 else 12.dp.roundToPx()
    val height = (size.height - gap).coerceAtLeast(0f)
    val width = 4.dp.toPx()
    val x = if (layoutDirection == LayoutDirection.Ltr) 6.dp.toPx() else size.width - 6.dp.toPx() - width
    var top = 0f
    events.forEachIndexed { index, event ->
        val end = if (index == events.lastIndex) size.height else (height * (index + 1) / events.size).roundToInt().toFloat()
        drawRect(event.color, Offset(x, top), Size(width, end - top))
        top = end
    }
}

@Composable
internal fun ConversationTimeline(chat: Conversation, assistant: LocalAssistant?, inbox: AskUserInbox) {
    val turns = remember(chat.messages) { chat.messages.timelineTurns() }
    val colors = MaterialTheme.colorScheme
    LazyColumn(Modifier.fillMaxSize().testTag("thread-timeline-list"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp)) {
        if (turns.isEmpty()) item {
            Text(stringResource(R.string.thread_timeline_empty), color = colors.onSurfaceVariant)
        }
        itemsIndexed(turns, key = { _, turn -> turn.first.id }) { index, turn ->
            val events = remember(turn.replies) { turn.replies.map { it.timelineEvents() } }
            val bands = remember(events) { events.flatten().ifEmpty { listOf(TimelineEvent(R.string.timeline_no_events, unknownColor)) } }
            val last = index == turns.lastIndex
            var expanded by rememberSaveable(chat.id, turn.first.id) { mutableStateOf(false) }
            val state = stringResource(if (expanded) R.string.turn_expanded else R.string.turn_collapsed)
            val stamp = remember(turn.first.createdAt) {
                turnDate.withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(turn.first.createdAt))
            }
            Column(Modifier.fillMaxWidth().turnAxis(bands, last)
                .padding(start = 24.dp, bottom = if (last) 0.dp else 12.dp)
                .testTag("timeline-turn-" + turn.first.id).background(colors.surfaceContainerHigh, HubShapes.Small)) {
                Column(Modifier.fillMaxWidth().clickable(enabled = turn.replies.isNotEmpty(), role = UiRole.Button) { expanded = !expanded }
                    .semantics { stateDescription = state }.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        val prompt = turn.prompt
                        val label = prompt?.text?.takeUnless { it.isBlank() } ?: prompt?.attachments?.firstOrNull()?.name.orEmpty()
                        Text(label, Modifier.weight(1f).semantics { heading() }, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                        Text("#${index + 1}, $stamp", color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                    }
                    if (!expanded) {
                        val reply = turn.replies.lastOrNull()
                        if (reply != null) {
                            val preview = remember(turn.replies) { turn.preview() }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                ReplyAvatar(reply, assistant, 20.dp, Modifier.testTag("timeline-avatar"))
                                Text(preview.ifEmpty { bands.first().let { it.tool ?: stringResource(it.label) } },
                                    Modifier.weight(1f).testTag("timeline-preview"), maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                            }
                        } else Text(stringResource(R.string.thread_timeline_empty), style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant)
                    }
                }
                if (expanded) {
                    turn.replies.forEachIndexed { i, reply ->
                        key(reply.id) {
                            Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                ReplyAvatar(reply, assistant, 20.dp)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    ReplyTimeline(reply, "", chat.id, inbox,
                                        separateUnordered = events[i].firstOrNull()?.label == R.string.timeline_unordered)
                                    if (events[i].singleOrNull()?.label == R.string.timeline_no_events)
                                        Text(stringResource(R.string.timeline_no_events), style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
