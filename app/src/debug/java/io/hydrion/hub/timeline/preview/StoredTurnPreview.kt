package io.hydrion.hub.timeline.preview

import android.content.res.Resources
import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.R
import io.hydrion.hub.timeline.*
import io.hydrion.hub.ui.PageSearchItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class PhaseInk { REASONING, TOOL, TEXT, OTHER }
internal data class CardLine(
    val id: String, val generation: String?, val label: String, val body: String = "",
    val stepInk: PhaseInk? = null, val phase: RecordedPhase? = null,
    val inputAlsoUsedBy: Set<String> = emptySet(),
) {
    fun searchableText() = if (body.isEmpty()) label else "$label $body"
    fun visibleIn(version: String?) = generation == null || generation == version || version in inputAlsoUsedBy
}
internal data class TurnLabels(
    val heading: String, val stamp: String, val lines: List<CardLine>,
)
internal data class StoredTurnCard(
    val turn: EventHead, val labels: TurnLabels, val start: RailTime?, val end: RailTime?,
    val outcome: Outcome?, val generations: List<String>, val recordedGeneration: String?,
) {
    val phases = labels.lines.mapNotNull { it.phase }
    val inks = labels.lines.associate { it.id to it.stepInk }
    private val stepCount = labels.lines.count { it.stepInk != null }

    fun title(resources: Resources) = resources.getString(R.string.timeline_preview_turn_number, turn.number)

    fun generationForMatch(event: String, current: String?): String? {
        val line = labels.lines.firstOrNull { it.id == event } ?: return current
        return if (line.visibleIn(current)) current else line.generation
    }

    fun metrics(resources: Resources): String {
        val elapsed = recordedMillis(start, end)?.let { resources.elapsedTime(it) } ?: "—"
        val steps = if (stepCount > 0 || outcome == Outcome.COMPLETED)
            resources.getQuantityString(R.plurals.timeline_preview_steps, stepCount, stepCount)
        else resources.getString(R.string.timeline_preview_steps_unknown)
        // Format 1 has no per-turn usage receipt. Keep that field explicitly unknown.
        return resources.getString(R.string.timeline_preview_metrics, elapsed, steps)
    }
}

internal fun recordedMillis(start: RailTime?, end: RailTime?): Long? {
    if (start == null || end == null || start.clockRun != end.clockRun ||
        start.elapsedMs < 0 || end.elapsedMs < start.elapsedMs) return null
    return end.elapsedMs - start.elapsedMs
}

internal fun Resources.elapsedTime(millis: Long): String {
    require(millis >= 0)
    val hundredths = millis / 10 + if (millis % 10 >= 5) 1 else 0
    val seconds = getString(R.string.timeline_preview_elapsed_seconds, hundredths / 100 % 60, hundredths % 100)
    val minutes = hundredths / 6_000
    return when {
        minutes >= 60 -> getString(R.string.timeline_preview_elapsed_hours, minutes / 60, minutes % 60, seconds)
        minutes > 0 -> getString(R.string.timeline_preview_elapsed_minutes, minutes, seconds)
        else -> seconds
    }
}
private const val visibleKinds = "'INPUT','GENERATION','ATTEMPT','ITEM_BEGIN','TOOL_PROPOSED'"
private val stampFormat = DateTimeFormatter.ofPattern("yy-MM-dd HH:mm:ss 'UTC'xxxxx", Locale.ROOT)

internal fun EventHead.startStamp(zone: ZoneId): String =
    if (origin == Origin.RECOVERY || observedAtMs < 0) "—" else stampFormat.withZone(zone).format(Instant.ofEpochMilli(observedAtMs))

/** Debug-only view of one immutable read horizon. There is no writer, transport or tool in this API. */
internal class StoredTurnPreview private constructor(
    private val db: SQLiteDatabase, val at: Long, val firstId: String?, val lastId: String?, val searchCount: Int,
) : Closeable {
    companion object {
        suspend fun open(root: File): StoredTurnPreview = withContext(Dispatchers.IO) {
            val dir = ThreadDirectory.read(root)
            val db = SQLiteDatabase.openDatabase(File(root, "timeline.db").path, null, SQLiteDatabase.OPEN_READONLY)
            try {
                check(db.isReadOnly && db.version == 1)
                db.query("SELECT thread,initial_settings FROM thread_meta").use {
                    check(it.moveToFirst() && it.getString(0) == dir.id && it.getString(1) == dir.initialSettings)
                }
                val at = db.query("SELECT ifnull(max(seq),0) FROM evt").use { it.moveToFirst(); it.getLong(0) }
                fun edge(order: String) = db.query("SELECT eid FROM evt WHERE kind='TURN' AND seq<=? ORDER BY seq $order LIMIT 1", at)
                    .use { if (it.moveToFirst()) it.getString(0) else null }
                // The first input supplies the heading and is indexed exactly once.
                val count = db.query("""SELECT (SELECT count(*) FROM evt WHERE kind IN ('TURN',$visibleKinds) AND seq<=?)
                    - (SELECT count(DISTINCT turn) FROM evt WHERE kind='INPUT' AND seq<=?)""", at, at)
                    .use { it.moveToFirst(); it.getInt(0) }
                // Older Android SQLite versions need no JSON extension. Inspect only small item
                // headers in responses with a named proposal, never text chunks or provider bodies.
                val coveredStreams = db.query("""SELECT i.data FROM evt i WHERE i.kind='ITEM_BEGIN' AND i.seq<=?
                    AND EXISTS (SELECT 1 FROM evt p WHERE p.kind='TOOL_PROPOSED' AND p.parent=i.parent AND p.seq<=?)""",
                    at, at).use { rows ->
                    var streams = 0
                    while (rows.moveToNext()) if (JSONObject(rows.getString(0)).getString("type") == ItemType.FUNCTION.name) streams++
                    streams
                }
                StoredTurnPreview(db, at, edge("ASC"), edge("DESC"), count - coveredStreams)
            } catch (error: Throwable) {
                db.close()
                throw error
            }
        }
    }

    override fun close() = db.close()

    private fun heads(sql: String, vararg args: Any): List<EventHead> = db.query(sql, *args).use { rows ->
        buildList { while (rows.moveToNext()) add(rows.head()) }
    }

    // The fixture is bounded. Only user-visible text is read, never request inputs, raw tool results or provider blobs.
    private fun displayText(hash: String?): String {
        if (hash == null) return ""
        return db.query("SELECT bytes FROM text_chunk WHERE hash=? ORDER BY part", hash).use { rows ->
            val bytes = java.io.ByteArrayOutputStream()
            while (rows.moveToNext()) bytes.write(rows.getBlob(0))
            bytes.toString(Charsets.UTF_8.name())
        }
    }

    private fun visibleRows(turn: String): List<Stored> =
        db.query("SELECT * FROM evt WHERE turn=? AND seq<=? AND kind IN ($visibleKinds) ORDER BY seq", turn, at).use { rows ->
            buildList { while (rows.moveToNext()) add(rows.stored()) }
        }

    // A reused input can also appear in another version only when a recorded dispatch
    // in this turn explicitly references it. No provider payloads or input bodies are read here.
    private fun reusedInputs(turn: String): Map<String, Set<String>> {
        val versions = mutableMapOf<String, MutableSet<String>>()
        db.query("""SELECT DISTINCT i.eid, d.gen FROM evt d JOIN sent_ref r ON r.dispatch=d.eid
            JOIN evt i ON i.eid=r.event_id WHERE d.turn=? AND d.kind='DISPATCH' AND d.seq<=?
            AND i.kind='INPUT' AND i.turn=d.turn AND i.gen<>d.gen AND i.seq<=?""", turn, at, at).use { rows ->
            while (rows.moveToNext()) versions.getOrPut(rows.getString(0)) { mutableSetOf() }.add(rows.getString(1))
        }
        return versions
    }

    private fun itemEnd(begin: Stored) = db.query("""SELECT * FROM evt WHERE kind='ITEM_END'
        AND parent=? AND subject=? AND seq<=? ORDER BY CASE origin WHEN 'PROVIDER' THEN 0 WHEN 'CLIENT' THEN 1 ELSE 2 END,
        seq DESC LIMIT 1""", begin.head.parent!!, begin.subject!!, at).use { if (it.moveToFirst()) it.stored() else null }

    private fun project(head: EventHead, resources: Resources, zone: ZoneId, withTiming: Boolean): StoredTurnCard {
        val rows = visibleRows(head.id)
        val firstInput = rows.firstOrNull { it.head.kind == FactKind.INPUT && !it.data.getBoolean("steer") }
            ?: rows.firstOrNull { it.head.kind == FactKind.INPUT }
        val title = displayText(firstInput?.data?.optional("text")).ifBlank { resources.getString(R.string.timeline_preview_untitled) }
        val stamp = head.startStamp(zone)
        val generations = rows.filter { it.head.kind == FactKind.GENERATION }.map { it.head.id }
        val sharedInputs = if (generations.size > 1) reusedInputs(head.id) else emptyMap()
        val selected = db.query("""SELECT gen FROM evt WHERE turn=? AND kind IN ('GENERATION','GENERATION_SELECTED')
            AND seq<=? ORDER BY seq DESC LIMIT 1""", head.id, at).use { if (it.moveToFirst()) it.getString(0) else null }
        val calls = rows.filter { it.head.kind == FactKind.TOOL_PROPOSED }.map { it.head.parent }.toSet()
        val lines = buildList {
            for (row in rows.sortedWith(compareBy({ it.head.observedAtMs }, { it.head.seq }))) {
                val e = row.head
                when (e.kind) {
                    FactKind.INPUT -> if (e.id != firstInput?.head?.id) {
                        val reusedBy = sharedInputs[e.id].orEmpty()
                        val label = when {
                            reusedBy.isNotEmpty() -> R.string.timeline_preview_shared_input
                            row.data.getBoolean("steer") -> R.string.timeline_preview_steer
                            else -> R.string.timeline_preview_input
                        }
                        add(CardLine(e.id, e.generation, resources.getString(label), displayText(row.data.getString("text")),
                            inputAlsoUsedBy = reusedBy))
                    }
                    FactKind.GENERATION -> {
                        val label = if (e.id == selected) R.string.timeline_preview_selected else R.string.timeline_preview_generation
                        add(CardLine(e.id, e.generation, resources.getString(label, e.number)))
                    }
                    FactKind.ATTEMPT -> add(CardLine(e.id, e.generation, resources.getString(R.string.timeline_preview_attempt, e.number)))
                    FactKind.TOOL_PROPOSED -> add(CardLine(e.id, e.generation, resources.getString(R.string.timeline_preview_tool),
                        row.data.getString("name"), PhaseInk.TOOL, if (withTiming) toolPhase(e.id) else null))
                    FactKind.ITEM_BEGIN -> {
                        val type = ItemType.valueOf(row.data.getString("type"))
                        // Named proposals supply this response's tool steps. Argument streams are a
                        // fallback only; an item ID cannot be assumed to be a call ID.
                        if (type == ItemType.FUNCTION && e.parent in calls) continue
                        val end = itemEnd(row)
                        val (label, ink) = when (type) {
                            ItemType.REASONING -> R.string.turn_thinking to PhaseInk.REASONING
                            ItemType.TEXT -> R.string.timeline_reply to PhaseInk.TEXT
                            ItemType.FUNCTION -> R.string.timeline_preview_tool to PhaseInk.TOOL
                            ItemType.OTHER -> R.string.timeline_preview_other to PhaseInk.OTHER
                        }
                        val body = if (type == ItemType.TEXT || type == ItemType.REASONING) displayText(end?.data?.optional("text")) else ""
                        add(CardLine(e.id, e.generation, resources.getString(label), body, ink,
                            if (withTiming) RecordedPhase(e.id, e.measured(), end?.head?.measured()) else null))
                    }
                    else -> Unit
                }
            }
        }
        val labels = TurnLabels(title, stamp, lines)
        val end = heads("""SELECT * FROM evt WHERE kind='ENTITY_END' AND parent=? AND seq<=?
            ORDER BY CASE origin WHEN 'PROVIDER' THEN 0 WHEN 'CLIENT' THEN 1 ELSE 2 END,seq DESC LIMIT 1""", head.id, at).firstOrNull()
        return StoredTurnCard(head, labels, head.measured(), end?.measured(), end?.outcome?.let(Outcome::valueOf),
            generations, selected)
    }

    private fun toolPhase(proposal: String): RecordedPhase {
        val execution = heads("SELECT * FROM evt WHERE kind='TOOL_EXECUTION' AND parent=? AND seq<=? LIMIT 1",
            proposal, at).firstOrNull()
        val result = execution?.let { heads("""SELECT * FROM evt WHERE kind='TOOL_RESULT' AND parent=? AND subject='confirmed'
            AND seq<=? ORDER BY seq LIMIT 1""", it.id, at).firstOrNull() }
        return RecordedPhase(proposal, execution?.measured(), result?.measured())
    }

    suspend fun page(edge: Long, older: Boolean, limit: Int, resources: Resources, zone: ZoneId): List<StoredTurnCard> =
        withContext(Dispatchers.IO) {
            require(limit in 1..128)
            val window = if (older) heads(TURN_PAGE_SQL, edge, at, limit).asReversed()
                else heads("SELECT * FROM evt WHERE kind='TURN' AND seq>? AND seq<=? ORDER BY seq LIMIT ?", edge, at, limit)
            window.map { project(it, resources, zone, withTiming = true) }
        }

    suspend fun windowAt(turnId: String, limit: Int, resources: Resources, zone: ZoneId): List<StoredTurnCard> =
        withContext(Dispatchers.IO) {
            require(limit in 1..128)
            val found = heads("SELECT * FROM evt WHERE eid=? AND kind='TURN' AND seq<=?", turnId, at).singleOrNull()
                ?: return@withContext emptyList()
            heads("SELECT * FROM evt WHERE kind='TURN' AND seq<=? ORDER BY seq DESC LIMIT ?", found.seq, limit)
                .asReversed().map { project(it, resources, zone, withTiming = true) }
        }

    /** Built only when the user searches this synthetic preview. Card paging never changes this index. */
    suspend fun searchIndex(resources: Resources, zone: ZoneId): List<PageSearchItem> = withContext(Dispatchers.IO) {
        buildList {
            var cursor = 0L
            while (true) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val turns = heads("SELECT * FROM evt WHERE kind='TURN' AND seq>? AND seq<=? ORDER BY seq LIMIT 32", cursor, at)
                if (turns.isEmpty()) break
                for (head in turns) {
                    val card = project(head, resources, zone, withTiming = false)
                    add(PageSearchItem(head.id, "${card.title(resources)} #${head.number} ${card.labels.stamp} " +
                        "${card.labels.heading} ${card.metrics(resources)}", head.id))
                    for (line in card.labels.lines) add(PageSearchItem(line.id, line.searchableText(), head.id))
                }
                cursor = turns.last().seq
            }
        }
    }
}

private fun EventHead.measured(): RailTime? = if (origin == Origin.RECOVERY || clockRun == null || elapsedMs == null)
    null else RailTime(clockRun, elapsedMs)
