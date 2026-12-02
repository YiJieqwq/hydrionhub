package io.hydrion.hub.timeline.preview

import android.content.res.Resources
import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.R
import io.hydrion.hub.timeline.*
import io.hydrion.hub.ui.PageSearchItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class PhaseInk { REASONING, TOOL, TEXT, OTHER }
internal data class CardLine(val id: String, val label: String, val body: String = "") {
    fun searchableText() = if (body.isEmpty()) label else "$label $body"
}
internal data class TurnLabels(
    val heading: String, val stamp: String, val summary: String, val lines: List<CardLine>,
)
internal data class StoredTurnCard(
    val turn: EventHead, val labels: TurnLabels, val start: RailTime?, val end: RailTime?,
    val outcome: Outcome?, val phases: List<RecordedPhase>, val inks: Map<String, PhaseInk>,
)
private const val visibleKinds = "'INPUT','GENERATION','ATTEMPT','ITEM_BEGIN','TOOL_PROPOSED'"
private val stampFormat = DateTimeFormatter.ofPattern("yy/MM/dd, hh:mm a", Locale.US)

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
                StoredTurnPreview(db, at, edge("ASC"), edge("DESC"), count)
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

    private fun itemEnd(begin: Stored) = db.query("""SELECT * FROM evt WHERE kind='ITEM_END'
        AND parent=? AND subject=? AND seq<=? ORDER BY CASE origin WHEN 'PROVIDER' THEN 0 WHEN 'CLIENT' THEN 1 ELSE 2 END,
        seq DESC LIMIT 1""", begin.head.parent!!, begin.subject!!, at).use { if (it.moveToFirst()) it.stored() else null }

    private fun project(head: EventHead, resources: Resources, zone: ZoneId, withTiming: Boolean): StoredTurnCard {
        val rows = visibleRows(head.id)
        val firstInput = rows.firstOrNull { it.head.kind == FactKind.INPUT }
        val title = displayText(firstInput?.data?.optional("text")).ifBlank { resources.getString(R.string.timeline_preview_untitled) }
        val stamp = stampFormat.withZone(zone).format(Instant.ofEpochMilli(head.observedAtMs))
        val selected = db.query("""SELECT gen FROM evt WHERE turn=? AND kind IN ('GENERATION','GENERATION_SELECTED')
            AND seq<=? ORDER BY seq DESC LIMIT 1""", head.id, at).use { if (it.moveToFirst()) it.getString(0) else null }
        val phases = mutableListOf<RecordedPhase>()
        val inks = mutableMapOf<String, PhaseInk>()
        var summary = ""
        val lines = buildList {
            for (row in rows) {
                val e = row.head
                when (e.kind) {
                    FactKind.INPUT -> if (e.id != firstInput?.head?.id) {
                        val label = if (row.data.getBoolean("steer")) R.string.timeline_preview_steer else R.string.timeline_preview_input
                        add(CardLine(e.id, resources.getString(label), displayText(row.data.getString("text"))))
                    }
                    FactKind.GENERATION -> {
                        val label = if (e.id == selected) R.string.timeline_preview_selected else R.string.timeline_preview_generation
                        add(CardLine(e.id, resources.getString(label, e.number)))
                    }
                    FactKind.ATTEMPT -> add(CardLine(e.id, resources.getString(R.string.timeline_preview_attempt, e.number)))
                    FactKind.TOOL_PROPOSED -> add(CardLine(e.id, resources.getString(R.string.timeline_preview_tool), row.data.getString("name")))
                    FactKind.ITEM_BEGIN -> {
                        val type = ItemType.valueOf(row.data.getString("type"))
                        val end = itemEnd(row)
                        val (label, ink) = when (type) {
                            ItemType.REASONING -> R.string.turn_thinking to PhaseInk.REASONING
                            ItemType.TEXT -> R.string.timeline_reply to PhaseInk.TEXT
                            ItemType.FUNCTION -> R.string.timeline_preview_tool to PhaseInk.TOOL
                            ItemType.OTHER -> R.string.timeline_preview_other to PhaseInk.OTHER
                        }
                        val body = if (type == ItemType.TEXT || type == ItemType.REASONING) displayText(end?.data?.optional("text")) else ""
                        add(CardLine(e.id, resources.getString(label), body))
                        if (type == ItemType.TEXT && e.generation == selected && body.isNotBlank()) summary = body
                        if (withTiming) {
                            phases += RecordedPhase(e.id, e.measured(), end?.head?.measured())
                            inks[e.id] = ink
                        }
                    }
                    else -> Unit
                }
            }
        }
        val labels = TurnLabels(title, stamp, summary, lines)
        if (!withTiming) return StoredTurnCard(head, labels, null, null, null, emptyList(), emptyMap())
        // A tool execution/result pair supplies its own observations. Overlaps are handled by turnRail.
        val executions = heads("SELECT * FROM evt WHERE turn=? AND kind='TOOL_EXECUTION' AND seq<=? ORDER BY seq", head.id, at)
        for (execution in executions) {
            val result = heads("""SELECT * FROM evt WHERE kind='TOOL_RESULT' AND parent=? AND subject='confirmed'
                AND seq<=? ORDER BY seq LIMIT 1""", execution.id, at).firstOrNull()
            phases += RecordedPhase(execution.id, execution.measured(), result?.measured())
            inks[execution.id] = PhaseInk.TOOL
        }
        val end = heads("""SELECT * FROM evt WHERE kind='ENTITY_END' AND parent=? AND seq<=?
            ORDER BY CASE origin WHEN 'PROVIDER' THEN 0 WHEN 'CLIENT' THEN 1 ELSE 2 END,seq DESC LIMIT 1""", head.id, at).firstOrNull()
        return StoredTurnCard(head, labels, head.measured(), end?.measured(), end?.outcome?.let(Outcome::valueOf), phases, inks)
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
                    val labels = project(head, resources, zone, withTiming = false).labels
                    add(PageSearchItem(head.id, "${labels.heading} #${head.number}, ${labels.stamp}", head.id))
                    for (line in labels.lines) add(PageSearchItem(line.id, line.searchableText(), head.id))
                }
                cursor = turns.last().seq
            }
        }
    }
}

private fun EventHead.measured(): RailTime? = if (origin == Origin.RECOVERY || clockRun == null || elapsedMs == null)
    null else RailTime(clockRun, elapsedMs)
