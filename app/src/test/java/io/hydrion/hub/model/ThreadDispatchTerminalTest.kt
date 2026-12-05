package io.hydrion.hub.model

import io.hydrion.hub.timeline.Origin
import io.hydrion.hub.timeline.Outcome
import io.hydrion.hub.timeline.query
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ThreadDispatchTerminalTest {
    @get:Rule val temp = TemporaryFolder()
    private val thread = "terminal-fixture"
    private val user = Message(id = "question", role = Role.User, text = "Question")

    private fun reply(source: String, status: Generation, tools: List<ReplyToolCall> = emptyList()) =
        Message(id = "answer-slot", sourceId = source, role = Role.Assistant, replyTo = user.id,
            text = "Saved $source", status = status, toolCalls = tools)

    private fun save(store: ThreadChatStore, selected: Message, others: List<Message>) {
        val versions = if (others.isEmpty()) emptyMap() else mapOf(selected.id to MessageVersions(others.size, others))
        val chat = Conversation(id = thread, messages = listOf(user, selected), versions = versions)
        check(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat)))))
    }

    private fun dispatch(store: ThreadChatStore, message: Message) =
        ChatDispatch(store, thread, message) { true }.also { it.inputs = listOf(user) }

    private suspend fun ChatDispatch.sendFixture() = written(beforeWrite())

    private data class Terminal(val seq: Long, val id: String, val generation: String, val observed: Long,
        val origin: Origin, val data: String, val clockRun: String?, val elapsed: Long?) {
        val outcome: Outcome get() = Outcome.valueOf(JSONObject(data).getString("outcome"))
    }

    private fun terminals(store: ThreadChatStore): List<Terminal> = store.database(thread).use { db ->
        db.query("""SELECT seq,eid,gen,observed,origin,data,clock_run,elapsed FROM evt
            WHERE kind='ENTITY_END' ORDER BY seq""").use { c -> buildList {
            while (c.moveToNext()) add(Terminal(c.getLong(0), c.getString(1), c.getString(2), c.getLong(3),
                Origin.valueOf(c.getString(4)), c.getString(5), c.getString(6),
                if (c.isNull(7)) null else c.getLong(7)))
        } }
    }

    private fun eventCount(store: ThreadChatStore, kind: String): Int = store.database(thread).use { db ->
        db.query("SELECT count(*) FROM evt WHERE kind=?", kind).use { check(it.moveToFirst()); it.getInt(0) }
    }

    @Test fun coldRecoveryFindsUnclosedVersionsWithoutInferringAStopOrToolResult() = runBlocking {
        val root = temp.newFolder()
        val old = ThreadChatStore(root, "previous-process")
        val running = ReplyToolCall("fixture tool", ToolCallState.Running, slot = 0)
        val active = reply("older-active", Generation.Generating, listOf(running))
        // A saved Stopped label alone cannot distinguish an observed stop from cold recovery.
        val stopped = reply("older-stopped", Generation.Stopped)
        val selected = reply("never-dispatched", Generation.Stopped)
        save(old, selected, listOf(active, stopped))
        val first = dispatch(old, active).also { it.sendFixture() }
        val uncertainRequest = dispatch(old, stopped).beforeWrite()
        dispatch(old, selected).finish(Outcome.CANCELLED)
        ThreadChatStore(root, old.processId).load()
        assertTrue(terminals(old).isEmpty())

        val fresh = ThreadChatStore(root, "new-process")
        val restored = fresh.load().history.single()
        val ends = terminals(fresh)
        assertEquals(2, ends.size)
        assertEquals(setOf("source:" + active.sourceId, "source:" + stopped.sourceId), ends.map { it.generation }.toSet())
        ends.forEach {
            assertEquals(Outcome.INTERRUPTED, it.outcome)
            assertEquals(Origin.RECOVERY, it.origin)
            assertNull(it.clockRun)
            assertNull(it.elapsed)
            assertFalse(JSONObject(it.data).has("ended"))
        }
        val recovered = restored.versions.getValue(selected.id).others.single { it.sourceId == active.sourceId }
        assertEquals(Generation.Stopped, recovered.status)
        val savedTool = recovered.toolCalls.single()
        assertEquals(ToolCallState.Incomplete, savedTool.state)
        assertNull(savedTool.result)
        assertNull(savedTool.delivery)
        assertEquals(0, eventCount(fresh, "TOOL_RESULT"))
        assertEquals(2, eventCount(fresh, "REQUEST"))
        fresh.database(thread).use { db ->
            db.query("SELECT data FROM evt WHERE eid=?", uncertainRequest).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("unconfirmed", JSONObject(c.getString(0)).getString("delivery"))
            }
        }
        first.finish(Outcome.COMPLETED)
        ThreadChatStore(root, "third-process").load()
        assertEquals(ends, terminals(fresh))
    }

    @Test fun observedStopFailureAndSuccessKeepTheirOwnVersionAndOriginalTerminal() = runBlocking {
        val root = temp.newFolder()
        val store = ThreadChatStore(root, "recording-process")
        val completed = reply("response-completed", Generation.Completed)
        val failed = reply("response-failed", Generation.Error)
        val stopped = reply("response-cancelled", Generation.Stopped)
        save(store, completed, listOf(failed, stopped))
        val observations = listOf(stopped to Outcome.CANCELLED, failed to Outcome.FAILED, completed to Outcome.COMPLETED)
        for ((message, outcome) in observations) {
            val target = dispatch(store, message)
            target.sendFixture()
            target.finish(outcome)
            val before = terminals(store)
            val end = before.single { it.generation == "source:" + message.sourceId }
            assertEquals(Origin.CLIENT, end.origin)
            assertEquals(outcome, end.outcome)
            target.finish(if (outcome == Outcome.COMPLETED) Outcome.CANCELLED else Outcome.COMPLETED)
            assertEquals(before, terminals(store))
        }
        val recorded = terminals(store)
        ThreadChatStore(root, "later-process").load()
        assertEquals(recorded, terminals(store))
        assertEquals(3, recorded.size)
        assertEquals(3, eventCount(store, "REQUEST"))
    }

    @Test fun requestWritesSealTheirOwnResultSlotsEvenWhenCallbacksRepeatOrArriveLate() = runBlocking {
        val store = ThreadChatStore(temp.newFolder(), "recording")
        val answer = reply("selected", Generation.Generating, listOf(
            ReplyToolCall(ASK_USER, ToolCallState.Completed, slot = 0, delivery = ToolResultDelivery.Unconfirmed)))
        save(store, answer, emptyList())
        val owner = dispatch(store, answer)
        val emptyRequest = owner.beforeWrite()
        owner.written(emptyRequest)
        owner.written(emptyRequest, setOf(0))
        val followA = owner.beforeWrite()
        owner.written(followA, setOf(0))
        val followB = owner.beforeWrite()
        val foreign = dispatch(store, answer)
        foreign.written(followB, setOf(9))
        fun records() = store.database(thread).use { db ->
            db.query("SELECT eid,data FROM evt WHERE kind='REQUEST' ORDER BY seq").use { rows ->
                buildMap { while (rows.moveToNext()) put(rows.getString(0), JSONObject(rows.getString(1))) }
            }
        }
        assertEquals("unconfirmed", records().getValue(followB).getString("delivery"))
        store.database(thread).use { it.execSQL("""CREATE TRIGGER hub.reject_fixture_receipt BEFORE INSERT ON s_evt
            WHEN NEW.kind='TOOL_RESULTS_WRITTEN' BEGIN SELECT RAISE(ABORT,'Fixture receipt failure'); END""") }
        try {
            assertThrows(android.database.sqlite.SQLiteException::class.java) {
                runBlocking { owner.written(followB, setOf(0)) }
            }
            assertEquals("unconfirmed", records().getValue(followB).getString("delivery"))
            assertEquals(1, eventCount(store, "TOOL_RESULTS_WRITTEN"))
        } finally {
            store.database(thread).use { it.execSQL("DROP TRIGGER hub.reject_fixture_receipt") }
        }
        owner.written(followB, setOf(0))
        owner.close()
        owner.written(followB)
        owner.written(followA, setOf(9))
        val rows = records()
        assertEquals(3, rows.size)
        assertTrue(rows.values.all { it.getString("delivery") == "written" && !it.has(TOOL_RESULT_SLOTS) })
        store.database(thread).use { db ->
            val written = db.query("SELECT parent,data FROM evt WHERE kind='TOOL_RESULTS_WRITTEN' ORDER BY seq").use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0) to JSONObject(cursor.getString(1)).writtenToolSlots()) }
            }
            assertEquals(listOf(followA to setOf(0), followB to setOf(0)), written)
        }
    }

    @Test fun cancellingAnUnsentRevisionCreatesNoTimelineFacts() = runBlocking {
        val root = temp.newFolder()
        val store = ThreadChatStore(root, "before-dispatch")
        val unsent = reply("unsent", Generation.Stopped)
        save(store, unsent, emptyList())
        val skipped = dispatch(store, unsent)
        skipped.finish(Outcome.CANCELLED)
        skipped.finish(Outcome.COMPLETED)
        val fresh = ThreadChatStore(root, "after-reopen")
        assertEquals(unsent, fresh.load().history.single().messages.last())
        assertEquals(0, eventCount(fresh, "REQUEST"))
        assertEquals(0, eventCount(fresh, "GENERATION"))
        assertTrue(terminals(fresh).isEmpty())
    }

    @Test fun acceptedStopSurvivesConflatedFullWritesAndAThreadAndVersionSwitch() = runBlocking {
        val store = ThreadChatStore(temp.newFolder(), "recorder")
        val active = reply("same-source-in-two-threads", Generation.Generating)
        val original = Conversation(id = thread, messages = listOf(user, active))
        val sibling = original.copy(id = "sibling")
        val changes = HistoryChanges()
        val starting = SavedWorkspace(history = listOf(original, sibling))
        check(store.write(changes.full(starting)))
        val target = dispatch(store, active)
        target.sendFixture()
        // The other thread really dispatched the identical source and slot IDs too.
        ChatDispatch(store, sibling.id, active) { true }.also { it.inputs = listOf(user) }.sendFixture()
        val stopped = active.copy(status = Generation.Stopped)
        changes.recordTerminal(requireNotNull(target.observeTerminal(Outcome.CANCELLED)))
        val first = changes.full(starting.copy(history = listOf(original.copy(messages = listOf(user, stopped)), sibling)))
        // The queued chat write owns this stop. Even the earlier independent finalizer cannot
        // publish it before the matching saved revision, whether it saw the same outcome or a stale one.
        target.finish(Outcome.CANCELLED)
        target.finish(Outcome.COMPLETED)
        val waiting = store.load().history.single { it.id == thread }
        assertEquals(active, waiting.messages.last())
        assertTrue(terminals(store).isEmpty())

        val replacement = reply("new-selected-version", Generation.Sending)
        val changed = original.copy(messages = listOf(user, replacement),
            versions = mapOf(replacement.id to MessageVersions(1, listOf(stopped))))
        val next = starting.copy(history = listOf(changed, sibling), lastThreads = mapOf("default" to sibling.id))
        // Only the newest full snapshot reaches the writer before the discarded one arrives late.
        val latest = changes.full(next)
        assertTrue(terminals(store).isEmpty())
        // Fail the reply-body write, after the transaction has staged the end. Neither may escape.
        store.database(thread).use { db ->
            db.execSQL("""CREATE TRIGGER hub.fail_fixture_body BEFORE INSERT ON s_saved_part
                WHEN NEW.owner='body:same-source-in-two-threads'
                BEGIN SELECT RAISE(ABORT,'Fixture storage failure'); END""")
        }
        try {
            assertThrows(android.database.sqlite.SQLiteException::class.java) { store.write(latest) }
            assertTrue(terminals(store).isEmpty())
            assertEquals(active, store.load().history.single { it.id == thread }.messages.last())
        } finally {
            store.database(thread).use { it.execSQL("DROP TRIGGER hub.fail_fixture_body") }
        }
        assertTrue(store.write(latest))
        val recorded = terminals(store)
        val only = recorded.single()
        assertEquals("source:" + active.sourceId, only.generation)
        assertEquals(Origin.CLIENT, only.origin)
        assertEquals(Outcome.CANCELLED, only.outcome)
        val published = store.load().history.single { it.id == thread }
        assertEquals(stopped, published.versions.getValue(replacement.id).others.single())
        assertEquals(replacement, published.messages.last())
        assertFalse(store.write(first))
        target.observeTerminal(Outcome.COMPLETED)?.let(changes::recordTerminal)
        assertTrue(store.write(changes.full(next)))
        assertEquals(recorded, terminals(store))
        assertEquals(listOf(changed, sibling), store.load().history)
        store.database(sibling.id).use { db ->
            db.query("SELECT count(*) FROM evt WHERE kind='ENTITY_END'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(0, c.getInt(0))
            }
        }
        assertEquals(1, eventCount(store, "REQUEST"))
    }
}
