package io.hydrion.hub.timeline.preview

import android.content.res.Resources
import android.database.sqlite.SQLiteDatabase
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.timeline.*
import io.hydrion.hub.ui.messages.ReplyBlock
import io.hydrion.hub.ui.messages.replyBlocks
import io.hydrion.hub.ui.messages.toolSlots
import java.nio.file.Files
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ChatTimelinePage(store: ThreadChatStore, thread: String) {
    val revision by store.revision.collectAsState()
    key(thread, revision) {
        TurnPageList(thread, read = { at, before, resources, zone -> store.page(thread, at, before, resources, zone) })
    }
}

internal suspend fun ThreadChatStore.page(thread: String, at: Long?, before: Long, resources: Resources,
    zone: ZoneId, limit: Int = 24): RecordedPage = withContext(Dispatchers.IO) {
    val folder = directory(thread)
    if (Files.notExists(folder.toPath())) return@withContext RecordedPage(0, null, null, emptyList())
    ThreadTurnSnapshot.open(folder, thread, at).use { reader ->
        val cards = reader.older(before, limit).map { reader.readConnection.projectChatTurn(it, reader.at, resources, zone) }
        RecordedPage(reader.at, reader.firstId, reader.lastId, cards)
    }
}

private fun SQLiteDatabase.projectChatTurn(turn: EventHead, at: Long, resources: Resources, zone: ZoneId): StoredTurnCard {
    val events = query("SELECT * FROM evt WHERE turn=? AND seq<=? ORDER BY seq", turn.id, at).use { rows ->
        buildList { while (rows.moveToNext()) add(rows.stored()) }
    }
    val selected = query("SELECT source FROM chat_revision WHERE turn_id=? AND selected=1 ORDER BY position", turn.id).use {
        buildSet { while (it.moveToNext()) add(it.getString(0)) }
    }
    val inputs = events.filter { it.head.kind == FactKind.INPUT }
    val generations = events.filter { it.head.kind == FactKind.GENERATION }.map { it.head.id }
    val selectedVersion = events.lastOrNull { it.head.kind == FactKind.GENERATION && it.subject in selected }?.head?.id ?: generations.lastOrNull()
    val heading = inputs.firstOrNull { it.subject in selected } ?: inputs.firstOrNull()
    // Always consult current source ownership, even when paging at an older event waterline.
    // No request owns another copy of the input.
    fun body(source: Stored?): Message? {
        if (source == null || source.data.optBoolean("deleted")) return null
        return readOptionalJson("body:" + source.subject)?.let(::readMessage)
    }
    val headingBody = body(heading)
    val title = headingBody?.text?.takeIf(String::isNotBlank) ?: headingBody?.attachments?.firstOrNull()?.name
        ?: resources.getString(if (heading?.data?.optBoolean("deleted") == true) R.string.chat_revision_deleted else R.string.timeline_preview_untitled)
    val terminals = events.filter { it.head.kind == FactKind.ENTITY_END }.associateBy { it.head.parent }
    val terminal = terminals[selectedVersion]?.head
    val outcome = terminal?.outcome?.let(Outcome::valueOf)
    val lines = buildList {
        for (event in events) {
            val head = event.head
            if (head.kind == FactKind.VERSION_DELETED || event.data.optBoolean("deleted")) {
                add(CardLine(head.id, head.generation, resources.getString(if (head.kind == FactKind.VERSION_DELETED)
                    R.string.chat_revision_deletion else R.string.chat_revision_deleted), head.id + " · " + head.startStamp(zone)))
                continue
            }
            when (head.kind) {
                FactKind.INPUT -> if (event != heading) add(CardLine(head.id, null, resources.getString(R.string.timeline_preview_input), body(event)?.text.orEmpty()))
                FactKind.GENERATION -> {
                    val row = body(event) ?: continue
                    val end = terminals[head.id]?.head
                    val final = end?.outcome?.let(Outcome::valueOf)
                    val calls = row.toolSlots()
                    for ((n, block) in row.replyBlocks(calls).withIndex()) when (block) {
                        is ReplyBlock.Body -> add(CardLine(head.id + ":text:" + n, head.id, resources.getString(R.string.timeline_reply),
                            block.text, PhaseInk.TEXT, outcome = final, terminalOrigin = end?.origin))
                        is ReplyBlock.Chain -> for (step in block.steps) when (step) {
                            is ReplyStep.Thought -> add(CardLine(head.id + ":reasoning:" + step.slot, head.id,
                                resources.getString(R.string.turn_thinking), row.thought.substring(step.start, step.end), PhaseInk.REASONING))
                            is ReplyStep.Tool -> calls[step.slot]?.let { call ->
                                add(CardLine(head.id + ":tool:" + step.slot, head.id, resources.getString(R.string.timeline_preview_tool),
                                    call.name, PhaseInk.TOOL, call = RecordedCall(resources.getString(when (call.state) {
                                        ToolCallState.Completed -> R.string.recorded_tool_completed
                                        ToolCallState.Failed -> R.string.recorded_failed
                                        ToolCallState.Requested -> R.string.recorded_tool_proposed
                                        ToolCallState.Running -> R.string.recorded_tool_started
                                        ToolCallState.Incomplete -> R.string.recorded_tool_unknown
                                    }), call.result, call.delivery == ToolResultDelivery.Acknowledged)))
                            }
                        }
                    }
                }
                FactKind.REQUEST -> {
                    val refs = query("""SELECT s.event,s.deleted FROM chat_input_ref r JOIN chat_source s ON s.source=r.source
                        WHERE r.request=? ORDER BY r.position""", head.id).use { rows ->
                        buildList { while (rows.moveToNext()) add(if (rows.getInt(1) == 1)
                            resources.getString(R.string.chat_deleted_reference, rows.getString(0)) else rows.getString(0)) }
                    }
                    add(CardLine(head.id, head.generation, resources.getString(when (event.data.optString("delivery")) {
                    "written" -> R.string.chat_request_written
                    "local" -> R.string.chat_request_local
                    else -> R.string.chat_request_unconfirmed
                    }), refs.joinToString(", ")))
                }
                else -> Unit
            }
        }
    }
    val generationStart = events.firstOrNull { it.head.id == selectedVersion }?.head
    fun time(h: EventHead?) = h?.elapsedMs?.let { ms -> h.clockRun?.let { RailTime(it,ms) } }
    return StoredTurnCard(turn, TurnLabels(title, turn.startStamp(zone), lines), time(generationStart), time(terminal),
        outcome, terminal?.origin, generations, selectedVersion)
}
