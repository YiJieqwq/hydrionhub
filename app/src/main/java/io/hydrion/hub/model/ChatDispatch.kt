package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.Outcome
import io.hydrion.hub.timeline.query
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import org.json.JSONObject

/** The transport holds references to app-owned revisions. No HTTP body or credential is copied.
 * A crash between arming and recording write success leaves explicit uncertainty. */
internal class ChatDispatch(private val store: ThreadChatStore, private val thread: String,
    private val reply: Message, private val flush: suspend () -> Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ChatDispatch>
    var inputs: List<Message> = emptyList()
    @Volatile private var published = false

    suspend fun beforeWrite(local: Boolean = false): String {
        check(withContext(Dispatchers.Main.immediate) { flush() }) { "Chat could not be saved before dispatch" }
        val key = newId()
        withContext(Dispatchers.IO) {
            store.thread(thread) { db ->
                val now = System.currentTimeMillis()
                inputs.forEach { db.publishSource(it.sourceId) }
                val gen = db.publishSource(reply.sourceId)
                db.execSQL("""INSERT INTO evt(eid,kind,turn,gen,parent,observed,origin,data,clock_run)
                    SELECT ?, 'REQUEST', turn, eid, eid, ?, 'CLIENT', ?, ? FROM evt WHERE eid=?""",
                    arrayOf(key, now, JSONObject().put("delivery", if (local) "local" else "unconfirmed").toString(), store.processId, gen))
                inputs.forEachIndexed { n, message -> db.execSQL("INSERT INTO chat_input_ref VALUES(?,?,?)",
                    arrayOf(key, n, message.sourceId)) }
            }
            published = true
        }
        return key
    }

    suspend fun written(request: String) = withContext(Dispatchers.IO + NonCancellable) {
        store.thread(thread) { db -> db.execSQL("UPDATE evt SET data=? WHERE eid=? AND kind='REQUEST'",
            arrayOf(JSONObject().put("delivery","written").toString(), request)) }
    }

    suspend fun finish(outcome: Outcome?) {
        if (!published || outcome == null) return
        withContext(NonCancellable + Dispatchers.IO) {
            store.finishIfPresent(thread) { db ->
                val gen = "source:" + reply.sourceId
                db.execSQL("""INSERT OR IGNORE INTO evt(eid,kind,turn,gen,parent,observed,origin,data,clock_run,elapsed)
                    SELECT ?, 'ENTITY_END', turn, eid, eid, ?, 'CLIENT', ?, ?, ? FROM evt WHERE eid=?""",
                    arrayOf("end:" + reply.sourceId, System.currentTimeMillis(), JSONObject().put("outcome",outcome.name).toString(), chatProcessClock, elapsed(), gen))
            }
        }
    }
}

internal val chatProcessClock = newId()
private fun elapsed() = android.os.SystemClock.elapsedRealtime()

internal fun SQLiteDatabase.hasForkIndex(): Boolean =
    hasSharedForkIndex() ?: query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='chat_fork_turn'").use { it.moveToFirst() }

internal fun SQLiteDatabase.reserveForkTurn(turn: String): Long {
    execSQL("INSERT OR IGNORE INTO chat_fork_turn(turn) VALUES(?)", arrayOf(turn))
    return query("SELECT number FROM chat_fork_turn WHERE turn=?", turn).use { check(it.moveToFirst()); it.getLong(0) }
}

private fun SQLiteDatabase.publishSource(source: String): String {
    val eid = "source:" + source
    query("SELECT deleted FROM chat_source WHERE source=?", source).use {
        if (it.moveToFirst()) { check(it.getInt(0) == 0); return eid }
    }
    val turn = query("SELECT turn_id FROM chat_revision WHERE source=?", source).use { check(it.moveToFirst()); it.getString(0) }
    val msg = readMessage(readJson("body:" + source))
    val forkedThread = hasForkIndex()
    val copied = forkedThread && query("SELECT 1 FROM chat_fork_source WHERE source=?", source).use { it.moveToFirst() }
    val root = turn.removePrefix("turn:")
    if (!query("SELECT 1 FROM evt WHERE eid=?", turn).use { it.moveToFirst() }) {
        val rootSource = query("SELECT source FROM chat_revision WHERE slot=? ORDER BY version LIMIT 1", root)
            .use { if (it.moveToFirst()) it.getString(0) else null }
        val copiedRoot = forkedThread && rootSource != null &&
            query("SELECT 1 FROM chat_fork_source WHERE source=?", rootSource).use { it.moveToFirst() }
        val stamp = if (copiedRoot) System.currentTimeMillis() else rootSource?.let { readMessage(readJson("body:" + it)).createdAt } ?: msg.createdAt
        val number = if (forkedThread) reserveForkTurn(turn) else null
        execSQL("""INSERT INTO evt(eid,kind,turn,ordinal,observed,origin,data)
            SELECT ?, 'TURN', ?, coalesce(?,max(ordinal)+1,1), ?, 'CLIENT','{}' FROM evt WHERE kind='TURN'""",
            arrayOf(turn,turn,number,stamp))
    }
    val kind = if (msg.role == Role.User) "INPUT" else "GENERATION"
    execSQL("""INSERT INTO evt(eid,kind,turn,gen,parent,subject,observed,origin,data,clock_run,elapsed)
        VALUES(?,?,?,?,?,?,?,'CLIENT',?,?,?)""", arrayOf(eid, kind, turn, if (msg.role == Role.Assistant) eid else null, turn,
        source, if (copied) System.currentTimeMillis() else msg.sourceCreatedAt,
        if (copied) JSONObject().put("localCopy", true).toString() else "{}",
        if (copied) null else chatProcessClock, if (copied) null else elapsed()))
    execSQL("INSERT INTO chat_source(source,event) VALUES(?,?)", arrayOf(source,eid))
    return eid
}

internal fun SQLiteDatabase.retireSource(source: String, at: Long) {
    val event = query("SELECT event FROM chat_source WHERE source=? AND deleted=0", source)
        .use { if (it.moveToFirst()) it.getString(0) else null } ?: return
    execSQL("UPDATE chat_source SET deleted=1 WHERE event=?", arrayOf(event))
    execSQL("UPDATE evt SET data=? WHERE eid=?", arrayOf(JSONObject().put("deleted",true).toString(),event))
    execSQL("""INSERT INTO evt(eid,kind,turn,gen,parent,subject,observed,origin,data)
        SELECT ?, 'VERSION_DELETED', turn, gen, eid, ?, ?, 'CLIENT','{}' FROM evt WHERE eid=?""",
        arrayOf("delete:" + source, source, at, event))
}
