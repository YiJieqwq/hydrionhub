package io.hydrion.hub.model

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.ThreadDirectory
import io.hydrion.hub.timeline.TimelineSettings
import io.hydrion.hub.timeline.digest
import io.hydrion.hub.timeline.query
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject

internal fun Message.chatTurnId(): String = "turn:" + id

/** Only the index and an ID-only commit record live outside a thread. A multi-thread save
 * prepares a delta inside each participating directory before publishing the commit record.
 * Restart finishes a published transaction before reading. It never replays a chat or tool. */
internal class ThreadChatStore(val root: File, internal val processId: String = chatProcessClock) {
    // Retain the explicit fork intent across conflated writes until the new thread is committed.
    // A discarded, never-saved thread need not be kept alive by this staging map.
    private val pendingForks = java.util.Collections.synchronizedMap(java.util.WeakHashMap<String, Map<String, List<String>>>())
    fun stageFork(fork: Conversation) {
        pendingForks[fork.id] = fork.slots().values.groupBy({ it.turn }, { it.message.sourceId })
    }

    private class Publication {
        var saved: SavedWorkspace? = null
        var order = 0L
        var newest = 0L
        val preparations = mutableSetOf<String>()
        var cleaned = false
        val revision = MutableStateFlow(0L)
    }
    private companion object { val locks = mutableMapOf<File, Publication>() }
    private val publication = synchronized(locks) { locks.getOrPut(root.absoluteFile) { Publication() } }
    val revision get() = publication.revision
    private val catalog get() = File(root, "index.json")
    private val journal get() = File(root, "commit.json")
    fun directory(id: String) = File(root, digest(id.toByteArray(Charsets.UTF_8)))

    fun load(): SavedWorkspace = synchronized(publication) {
        recover()
        if (!publication.cleaned) {
            // Only the new installation's own directory is traversed. A crashed prepare may
            // leave unpublished deltas. No abandoned delta is eligible for replay or export.
            root.listFiles()?.filter { it.isDirectory }?.forEach(::discardAbandoned)
            publication.cleaned = true
        }
        if (!catalog.exists()) return@synchronized SavedWorkspace().also { publication.saved = it }
        val index = JSONObject(catalog.readText())
        val base = decodeWorkspace(index.getJSONObject("settings"))
        val history = mutableListOf<Conversation>()
        val parked = mutableListOf<Conversation>()
        val drafts = mutableMapOf<String, Draft>()
        var unsent: Conversation? = null
        for (entry in index.getJSONArray("threads").rows()) {
            val id = entry.getString("id")
            val (chat, draft) = database(id).use { db ->
                val state = db.readChat(id)
                db.reconcileInterrupted(state.first, processId)
                state
            }
            if (draft != null) drafts[id] = draft
            when (entry.getString("collection")) {
                "history" -> history += chat
                "unsent" -> { check(unsent == null); unsent = chat }
                "parked" -> parked += chat
                else -> error("Invalid thread collection")
            }
        }
        base.copy(history = history, drafts = drafts, unsent = unsent, otherUnsent = parked).also { publication.saved = it }
    }

    fun write(batch: HistoryWrite): Boolean = synchronized(publication) {
        recover()
        if (batch.order < publication.newest) return@synchronized false
        if (batch.order == publication.order) return@synchronized true
        publication.newest = batch.order
        val snapshot = if (batch.replies.isEmpty()) batch.base else batch.base.copy(history = batch.base.history.map { chat ->
            val reply = batch.replies[chat.id] ?: return@map chat
            chat.copy(messages = chat.messages.map { if (it.sourceId == reply.sourceId && it.status.isActive) reply else it })
        })
        val before = publication.saved ?: load()
        val index = snapshot.index()
        val old = before.threads().associateBy { it.id }
        val current = snapshot.threads()
        val changed = current.filter { it !== old[it.id] || before.drafts[it.id] != snapshot.drafts[it.id] }
        val removed = old.keys - current.map { it.id }.toSet()
        check(root.isDirectory || root.mkdirs())
        if (changed.size == 1 && removed.isEmpty() && catalog.isFile && index.toString() == before.index().toString()) {
            val chat = changed.single()
            database(chat.id).use { db -> db.applyDelta(delta(old[chat.id], chat, snapshot.drafts[chat.id])) }
        } else if (changed.isNotEmpty() || removed.isNotEmpty() || !catalog.isFile || index.toString() != before.index().toString()) {
            prepare(snapshot, old, changed, removed, index, journal)
            recover()
        }
        changed.forEach { pendingForks.remove(it.id) }
        publication.order = batch.order
        publication.saved = snapshot
        publication.revision.value++
        true
    }

    private fun prepare(snapshot: SavedWorkspace, old: Map<String, Conversation>, changed: List<Conversation>,
        removed: Set<String>, index: JSONObject, decision: File) {
        val transaction = newId()
        try {
            for (chat in changed) {
                val folder = directory(chat.id)
                if (!folder.exists()) {
                    val route = chat.modelRoutes?.get(chat.mode)
                    ThreadDirectory.create(root, chat.id, TimelineSettings(chat.assistantId, route?.providerId, route?.modelId), folder.name)
                }
                // The eventual commit references only this nonce, never a prior prepared file.
                atomic(File(folder, "next-" + transaction + ".json"), delta(old[chat.id], chat, snapshot.drafts[chat.id]).put("transaction", transaction))
            }
            atomic(decision, JSONObject().put("transaction", transaction).put("writes", JSONArray(changed.map { it.id }))
                .put("removed", JSONArray(removed.toList())).put("index", index))
        } catch (failure: Throwable) {
            if (!decision.exists() || decision != journal) changed.forEach {
                Files.deleteIfExists(File(directory(it.id), "next-" + transaction + ".json").toPath())
            }
            throw failure
        }
    }

    private fun discardAbandoned(dir: File) {
        dir.listFiles()?.forEach { file ->
            if (file.name.startsWith("next-") && (file.name.endsWith(".json") || file.name.endsWith(".json.writing")) &&
                file.name.removePrefix("next-").substringBefore('.') !in publication.preparations)
                Files.deleteIfExists(file.toPath())
        }
    }

    internal class Replacement(val commit: () -> Unit, private val discard: () -> Unit) : java.io.Closeable {
        override fun close() = discard()
    }

    fun prepareReplacement(next: SavedWorkspace): Replacement = synchronized(publication) {
        recover()
        val before = publication.saved ?: load()
        val old = before.threads().associateBy { it.id }
        val current = next.threads()
        val changed = current.filter { it != old[it.id] || before.drafts[it.id] != next.drafts[it.id] }
        val removed = old.keys - current.map { it.id }.toSet()
        check(root.isDirectory || root.mkdirs())
        val decision = File.createTempFile("restore-", ".pending", root)
        val order = publication.order
        prepare(next, old, changed, removed, next.index(), decision)
        val transaction = JSONObject(decision.readText()).getString("transaction")
        publication.preparations += transaction
        Replacement(commit = {
            synchronized(publication) {
                check(!journal.exists() && order == publication.order)
                Files.move(decision.toPath(), journal.toPath(), ATOMIC_MOVE)
                publication.saved = null
                publication.preparations -= transaction
                publication.revision.value++
            }
        }, discard = {
            synchronized(publication) {
                if (decision.delete()) changed.forEach { Files.deleteIfExists(File(directory(it.id), "next-" + transaction + ".json").toPath()) }
                publication.preparations -= transaction
                Unit
            }
        })
    }

    private fun recover() {
        if (!journal.exists()) return
        publication.saved = null
        val change = JSONObject(journal.readText())
        val transaction = change.getString("transaction")
        val writes = change.getJSONArray("writes").strings()
        for (id in writes) {
            val file = File(directory(id), "next-" + transaction + ".json")
            database(id).use { db ->
                if (file.exists()) {
                    val delta = JSONObject(file.readText())
                    check(delta.getString("transaction") == transaction)
                    db.applyDelta(delta)
                    Files.delete(file.toPath())
                } else check(db.readOptionalJson("applied")?.getString("transaction") == transaction) {
                    "Missing prepared thread transaction"
                }
            }
        }
        atomic(catalog, change.getJSONObject("index"))
        for (id in change.getJSONArray("removed").strings()) {
            val dir = directory(id)
            if (dir.exists()) check(dir.deleteRecursively())
        }
        check(journal.delete())
    }

    internal fun database(id: String): SQLiteDatabase {
        val dir = ThreadDirectory.read(directory(id), id)
        return openDb(File(dir.root, "timeline.db"), false).apply {
            try {
                dir.verifyDatabase(this)
                rawQuery("PRAGMA secure_delete=ON", null).use { check(it.moveToFirst() && it.getInt(0) == 1) }
                installParts()
                execSQL("""CREATE TABLE IF NOT EXISTS chat_revision(source TEXT PRIMARY KEY, slot TEXT NOT NULL,
                    position INTEGER NOT NULL, version INTEGER NOT NULL, selected INTEGER NOT NULL, turn_id TEXT NOT NULL)""")
                execSQL("CREATE INDEX IF NOT EXISTS chat_layout ON chat_revision(position,version)")
                execSQL("CREATE INDEX IF NOT EXISTS chat_turn ON chat_revision(turn_id,position,version)")
                execSQL("""CREATE TABLE IF NOT EXISTS chat_source(source TEXT PRIMARY KEY, event TEXT UNIQUE NOT NULL REFERENCES evt(eid),
                    deleted INTEGER NOT NULL DEFAULT 0)""")
                execSQL("""CREATE TABLE IF NOT EXISTS chat_input_ref(request TEXT NOT NULL REFERENCES evt(eid),
                    position INTEGER NOT NULL, source TEXT NOT NULL REFERENCES chat_source(source), PRIMARY KEY(request,position))""")
            } catch (failure: Throwable) { close(); throw failure }
        }
    }

    fun <T> thread(id: String, block: (SQLiteDatabase) -> T): T = synchronized(publication) {
        recover()
        database(id).use { db -> db.transaction { block(db) } }.also { publication.revision.value++ }
    }

    fun finishIfPresent(id: String, block: (SQLiteDatabase) -> Unit) {
        synchronized(publication) {
            recover()
            if (directory(id).isDirectory) thread(id, block)
        }
    }

    private fun SavedWorkspace.threads() = history + listOfNotNull(unsent) + otherUnsent
    private fun SavedWorkspace.index(): JSONObject {
        val entries = JSONArray()
        fun entry(c: Conversation, collection: String) { entries.put(JSONObject().put("id", c.id).put("collection", collection)) }
        history.forEach { entry(it, "history") }
        unsent?.let { entry(it, "unsent") }
        otherUnsent.forEach { entry(it, "parked") }
        return JSONObject().put("settings", encodeWorkspace(copy(history = emptyList(), drafts = emptyMap(), unsent = null, otherUnsent = emptyList())))
            .put("threads", entries)
    }

    private data class Slot(val message: Message, val position: Int, val version: Int, val selected: Boolean, val turn: String)
    private fun Conversation.slots(): Map<String, Slot> = buildMap {
        var turn = ""
        messages.forEachIndexed { position, row ->
            if (position == 0 || row.role == Role.User) turn = row.chatTurnId()
            val revisions = versions[row.id]
            (revisions?.ordered(row) ?: listOf(row)).forEachIndexed { n, revision ->
                check(put(revision.sourceId, Slot(revision, position, n, (revisions?.selected ?: 0) == n, turn)) == null)
            }
        }
    }

    private fun delta(old: Conversation?, chat: Conversation, draft: Draft?): JSONObject {
        val data = JSONObject().put("thread", writeConversation(chat.copy(messages = emptyList(), versions = emptyMap())))
        draft?.let { data.put("draft", encodeWorkspace(SavedWorkspace(drafts = mapOf(chat.id to it))).getJSONObject("drafts")) }
        val changes = JSONArray()
        val removed = JSONArray()
        if (old?.messages !== chat.messages || old?.versions !== chat.versions) {
            val previous = old?.slots().orEmpty()
            val current = chat.slots()
            previous.keys.filterNot(current::containsKey).forEach(removed::put)
            for ((id, slot) in current) {
                val prior = previous[id]
                if (prior == slot) continue
                changes.put(JSONObject().put("source", id).put("slot", slot.message.id).put("position", slot.position)
                    .put("version", slot.version).put("selected", if (slot.selected) 1 else 0).put("turn", slot.turn)
                    .apply { if (slot.message != prior?.message) put("body", writeMessage(slot.message)) })
            }
        }
        pendingForks[chat.id]?.let { prefix ->
            val turns = JSONArray()
            prefix.forEach { (turn, sources) -> turns.put(JSONObject().put("turn", turn).put("sources", JSONArray(sources))) }
            data.put("forkPrefix", turns)
        }
        return data.put("changes", changes).put("removed", removed).put("observed", System.currentTimeMillis())
    }
}

private fun atomic(file: File, data: JSONObject) {
    val tmp = File(file.parentFile, file.name + ".writing")
    tmp.writeSynced(data.toString().toByteArray(Charsets.UTF_8))
    Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
}

internal inline fun <T> SQLiteDatabase.transaction(block: () -> T): T {
    beginTransaction()
    try { return block().also { setTransactionSuccessful() } } finally { endTransaction() }
}
private fun JSONArray.rows(): List<JSONObject> = List(length(), ::getJSONObject)
private fun JSONArray.strings(): List<String> = List(length(), ::getString)

private fun SQLiteDatabase.replaceRecord(owner: String, json: JSONObject?) {
    execSQL("DELETE FROM saved_part WHERE owner=?", arrayOf(owner))
    if (json != null) writeJson(owner, json)
}

private fun SQLiteDatabase.applyDelta(data: JSONObject) = transaction {
    data.optString("transaction").takeIf(String::isNotEmpty)?.let {
        replaceRecord("applied", JSONObject().put("transaction", it))
    }
    replaceRecord("thread", data.getJSONObject("thread"))
    replaceRecord("draft", data.optJSONObject("draft"))
    for (id in data.getJSONArray("removed").strings()) {
        retireSource(id, data.getLong("observed"))
        execSQL("DELETE FROM chat_revision WHERE source=?", arrayOf(id))
        replaceRecord("body:" + id, null)
    }
    for (row in data.getJSONArray("changes").rows()) {
        val id = row.getString("source")
        check(!query("SELECT 1 FROM chat_source WHERE source=? AND deleted=1", id).use { it.moveToFirst() }) { "Deleted revision cannot be restored" }
        execSQL("INSERT OR REPLACE INTO chat_revision VALUES(?,?,?,?,?,?)", arrayOf(id, row.getString("slot"), row.getInt("position"),
            row.getInt("version"), row.getInt("selected"), row.getString("turn")))
        row.optJSONObject("body")?.let { replaceRecord("body:" + id, it) }
    }
    data.optJSONArray("forkPrefix")?.let { turns ->
        // This navigation index contains only the new thread's IDs. Copied text is not a dispatch.
        execSQL("CREATE TABLE IF NOT EXISTS chat_fork_turn(number INTEGER PRIMARY KEY, turn TEXT NOT NULL UNIQUE)")
        execSQL("CREATE TABLE IF NOT EXISTS chat_fork_source(source TEXT PRIMARY KEY)")
        for (turn in turns.rows()) {
            reserveForkTurn(turn.getString("turn"))
            for (source in turn.getJSONArray("sources").strings()) execSQL(
                "INSERT OR IGNORE INTO chat_fork_source SELECT source FROM chat_revision WHERE source=?", arrayOf(source))
        }
    }
}

private fun SQLiteDatabase.reconcileInterrupted(chat: Conversation, processId: String) {
    val active = chat.messages.filter { it.status.isActive }
    if (active.isEmpty()) return
    transaction {
        for (row in active) {
            val gen = "source:" + row.sourceId
            execSQL("""INSERT OR IGNORE INTO evt(eid,kind,turn,gen,parent,observed,origin,data)
                SELECT ?, 'ENTITY_END', turn, gen, gen, ?, 'RECOVERY', ? FROM evt
                WHERE kind='REQUEST' AND gen=? AND clock_run<>? LIMIT 1""",
                arrayOf("end:" + row.sourceId, System.currentTimeMillis(), JSONObject().put("outcome","INTERRUPTED").toString(), gen, processId))
        }
    }
}

internal fun SQLiteDatabase.readChat(id: String): Pair<Conversation,Draft?> {
    val chat = readConversation(readJson("thread"))
    check(chat.id == id)
    val draft = readOptionalJson("draft")?.let { decodeWorkspace(JSONObject().put("drafts", it)).drafts.getValue(id) }
    val visible = mutableListOf<Message>()
    val revisions = mutableMapOf<String, MessageVersions>()
    val group = mutableListOf<Message>()
    var selected = -1
    fun flush() {
        if (group.isEmpty()) return
        val row = group.removeAt(selected)
        visible += row
        if (group.isNotEmpty()) revisions[row.id] = MessageVersions(selected, group.toList())
        group.clear()
        selected = -1
    }
    query("""SELECT r.source,r.position,r.version,r.selected,p.part,p.bytes FROM chat_revision r
        LEFT JOIN saved_part p ON p.owner=('body:' || r.source) ORDER BY r.position,r.version,p.part""").use { rows ->
        while (rows.moveToNext()) {
            if (rows.isNull(4) || rows.getInt(4) != 0) error("Missing first revision chunk")
            if (rows.getInt(2) == 0) flush()
            check(visible.size == rows.getInt(1) && group.size == rows.getInt(2))
            if (rows.getInt(3) == 1) { check(selected == -1); selected = group.size }
            val source = rows.getString(0)
            val bytes = java.io.ByteArrayOutputStream()
            var part = 0
            do {
                check(rows.getInt(4) == part++)
                bytes.write(rows.getBlob(5))
            } while (rows.moveToNext() && rows.getString(0) == source)
            rows.moveToPrevious()
            group += readMessage(JSONObject(bytes.toString(Charsets.UTF_8.name()))).also { check(it.sourceId == source) }
        }
    }
    flush()
    return chat.copy(messages = visible, versions = revisions) to draft
}
