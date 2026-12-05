package io.hydrion.hub.model

import io.hydrion.hub.timeline.ContextPart
import io.hydrion.hub.timeline.InputSlice
import io.hydrion.hub.timeline.Observation
import io.hydrion.hub.timeline.Origin
import io.hydrion.hub.timeline.ThreadTimeline
import io.hydrion.hub.timeline.TimelineFact as Fact
import io.hydrion.hub.timeline.TimelineSettings
import io.hydrion.hub.timeline.digest
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ThreadPackageTest {
    @get:Rule val files = TemporaryFolder()
    private val id = "thread-one"
    private val secret = "synthetic-private-request-header"
    private val stage get() = File(files.root, id)
    private fun event(id: String, fact: Fact) = Observation(id, fact, 17)

    private suspend fun fixture() {
        val settings = TimelineSettings("assistant", "provider-a", "model-one")
        ThreadTimeline.create(files.root, id, settings).use { store ->
            val asset = store.registerAsset("owned asset".byteInputStream())
            val revised = store.registerSettings(settings.copy(model = "two"))
            store.append(listOf(event("turn", Fact.Turn), event("generation", Fact.Generation("turn")),
                event("attempt", Fact.Attempt("generation")), event("request", Fact.Request("generation")),
                event("input", Fact.Input("generation", "input", false)),
                event("asset", Fact.Asset("input", asset)),
                event("instructions", Fact.RequestContext("request", ContextPart.SYSTEM, "fixture")),
                event("dispatch", Fact.Dispatch("request", "attempt", store.initialSettings, listOf(InputSlice("input", "input")))),
                event("response", Fact.Response("dispatch", "provider-response")),
                Observation("artifact", Fact.Opaque("response", "compaction", "opaque".toByteArray(), "prefix"), 19, Origin.PROVIDER),
                event("product", Fact.CompactionProduced("generation", "input", "response", "artifact")),
                event("applied", Fact.CompactionApplied("product")),
                event("cursor", Fact.CursorMoved("generation", "applied")),
                event("send", Fact.Dispatch("request","attempt",store.initialSettings,
                    listOf(InputSlice("applied",null),InputSlice("instructions","fixture"),InputSlice("asset",null)),"prefix")),
                event("updated", Fact.SettingsChanged("turn", revised))))
        }
        val row = Message(id = "user", role = Role.User, text = "selected input",
            parameters = mapOf("headers" to secret, "model" to "model-one"))
        openDb(File(stage, "timeline.db"), false).use { db -> db.transaction {
            db.installChatTables()
            db.writeJson("thread", writeConversation(Conversation(id = id, title = "Synthetic")))
            db.execSQL("INSERT INTO chat_revision VALUES('user','user',0,0,1,'turn')")
            db.writeJson("body:user", writeMessage(row))
        } }
    }

    @Test fun logicalArchivePreservesActualObservedOpaqueAndSettingsWithoutTransportHeaders() = runBlocking {
        fixture()
        val pack = File(files.root, "thread.zip")
        ThreadPackage.pack(stage, id, pack)
        ZipFile(pack).use { z ->
            assertNull(z.getEntry("timeline.db"))
            val saved = z.getInputStream(z.getEntry("rows/saved_part")).readBytes().decodeToString()
            assertFalse(saved.contains(secret))
            assertFalse(saved.contains("headers"))
        }
        val restored = File(files.root, "restored")
        assertEquals(id, ThreadPackage.unpack(pack, restored))
        ThreadTimeline.open(restored, id).use { t ->
            val cut = t.watermark()
            assertEquals("two", t.settingsAt(cut).model)
            assertEquals("applied", t.context("generation",cut).cursor)
            assertEquals(digest("opaque".toByteArray()), t.inputs("send",cut)[0].opaqueDigest)
            assertEquals("fixture", t.inputs("send",cut)[1].text)
            val asset = t.inputs("send",cut)[2].assetDigest!!
            assertEquals("owned asset", File(restored, "assets/$asset").readText())
        }
        openDb(File(restored,"timeline.db")).use { db ->
            val message = db.readChat(id).first.messages.single()
            assertEquals(mapOf("model" to "model-one"), message.parameters)
        }
    }

    private fun fixtureArchive(archive: File, change: (MutableMap<String, ByteArray>) -> Unit): File {
        val broken = files.newFile()
        val data = ZipFile(archive).use { z -> z.entries().asSequence().associate { entry ->
            entry.name to z.getInputStream(entry).use { it.readBytes() }
        }.toMutableMap() }
        val header = JSONObject(data.remove("manifest.json")!!.decodeToString())
        change(data)
        val sums = JSONObject().also { m -> data.forEach { (k,v) -> m.put(k,digest(v)) } }
        data["manifest.json"] = header.put("sha256",sums).toString().toByteArray()
        ZipOutputStream(broken.outputStream()).use { output ->
            data.forEach { (name,bytes) -> output.putNextEntry(ZipEntry(name)); output.write(bytes); output.closeEntry() }
        }
        return broken
    }

    @Test fun untrustedRowsMustRebuildCleanlyEvenWhenTheSenderRecomputesChecksums() = runBlocking {
        fixture()
        val archive = File(files.root,"valid.zip")
        ThreadPackage.pack(stage, id, archive)
        fun mutate(change: (MutableMap<String,ByteArray>) -> Unit) {
            val broken = fixtureArchive(archive, change)
            val privateStage = File(files.root,"never-published")
            assertThrows(Exception::class.java) { ThreadPackage.unpack(broken, privateStage) }
            assertFalse(privateStage.exists())
        }
        mutate { rows -> rows["rows/evt"] = rows.getValue("rows/evt").copyOf(10) }
        mutate { rows -> rows["timeline.db"] = "not a supplied database".toByteArray() }
        mutate { rows -> rows["../unexpected"] = byteArrayOf(1) }
        mutate { rows -> rows.remove(rows.keys.single { it.startsWith("assets/") }) }
        mutate { rows -> rows["rows/provider_body"] = byteArrayOf(0) }
    }

    @Test fun assetInputOwnershipIsCheckedBeforeImportPublishesTheThread() = runBlocking {
        fixture()
        ThreadTimeline.open(stage, id).use { timeline ->
            timeline.append(listOf(event("other-version", Fact.Generation("turn"))))
        }
        val database = File(stage, "timeline.db")
        openDb(database, false).use { db -> db.transaction {
            // Ordinary Chat's input is source-backed and belongs directly to its turn.
            db.execSQL("""INSERT INTO evt(eid,kind,turn,parent,subject,observed,origin,data) VALUES
                ('source:user','INPUT','turn','turn','user',30,'CLIENT','{}'),
                ('source:retired','INPUT','turn','turn','retired',31,'CLIENT','{"deleted":true}'),
                ('delete:retired','VERSION_DELETED','turn','source:retired','retired',32,'CLIENT','{}')""")
            db.execSQL("INSERT INTO chat_source VALUES('user','source:user',0),('retired','source:retired',1)")
            db.execSQL("""INSERT INTO evt(eid,kind,turn,parent,observed,origin,data)
                SELECT 'chat-asset','ASSET',turn,'source:user',33,'CLIENT',data FROM evt WHERE eid='asset'""")
        } }
        val valid = files.newFile("both-writer-shapes.zip")
        ThreadPackage.pack(stage, id, valid)

        val target = files.newFolder()
        val existing = SavedWorkspace(history = listOf(Conversation(id = "existing", title = "Keep this thread")))
        val store = ThreadChatStore(target)
        assertTrue(store.write(HistoryChanges().full(existing)))
        val beforeFiles = File(target, "shared-v1/files").list()!!.toSet()
        var publications = 0
        val transfer = ThreadTransfer(RuntimeEnvironment.getApplication(), ThreadChatStore(target,
            beforeThreadImportCommit = { publications++ }))
        val table = ThreadPackageTable("evt", threadRowColumns.getValue("evt"))
        val inconsistencies = listOf(
            "UPDATE evt SET parent='attempt' WHERE eid='input'",
            "UPDATE evt SET gen='other-version' WHERE eid IN ('input','asset')",
            "UPDATE evt SET gen=NULL WHERE eid IN ('input','asset')",
            "UPDATE evt SET parent=NULL WHERE eid='generation'",
            "UPDATE evt SET parent='turn' WHERE eid='chat-asset'",
        )
        for (statement in inconsistencies) {
            val eventRows = openDb(database,false).use { db ->
                db.beginTransaction()
                try {
                    db.execSQL(statement)
                    ByteArrayOutputStream().also { ThreadPackageRows.write(db, table, id, it) }.toByteArray()
                } finally { db.endTransaction() }
            }
            val sample = fixtureArchive(valid) { it[table.path] = eventRows }
            assertThrows(IllegalArgumentException::class.java) { runBlocking { transfer.importThread(sample) } }
            assertEquals(0, publications)
            assertEquals(existing, ThreadChatStore(target).load())
            assertEquals(beforeFiles, File(target, "shared-v1/files").list()!!.toSet())
        }
        assertEquals(id, transfer.importThread(valid).first.id)
        assertEquals(1, publications)
        ThreadChatStore(target).database(id).use { db ->
            assertEquals(2L, db.compileStatement("SELECT count(*) FROM evt WHERE kind='ASSET'").use { it.simpleQueryForLong() })
            assertEquals(1L, db.compileStatement("SELECT deleted FROM chat_source WHERE source='retired'").use { it.simpleQueryForLong() })
            assertNull(db.readOptionalJson("body:retired"))
        }
    }

    @Test fun writtenSlotsMustNameUnambiguousConfirmedCallsInTheirOwningRevision() = runBlocking {
        fixture()
        val source = "reply"
        val call = ReplyToolCall(ASK_USER, ToolCallState.Completed, result = "synthetic", slot = 0,
            delivery = ToolResultDelivery.Unconfirmed)
        val reply = Message(id = source, sourceId = source, role = Role.Assistant, toolCalls = listOf(call))
        val dbFile = File(stage, "timeline.db")
        openDb(dbFile, false).use { db -> db.transaction {
            db.execSQL("""INSERT INTO evt(eid,kind,turn,gen,parent,subject,observed,origin,data)
                VALUES('source:reply','GENERATION','turn','source:reply','turn','reply',40,'CLIENT','{}')""")
            db.execSQL("INSERT INTO chat_revision VALUES('reply','reply',1,0,1,'turn')")
            db.execSQL("INSERT INTO chat_source VALUES('reply','source:reply',0)")
            db.writeJson("body:reply", writeMessage(reply))
            db.execSQL("""INSERT INTO evt(eid,kind,turn,gen,parent,observed,origin,data,clock_run) VALUES
                ('followup','REQUEST','turn','source:reply','source:reply',41,'CLIENT','{"delivery":"written"}','fixture'),
                ('receipt','TOOL_RESULTS_WRITTEN','turn','source:reply','followup',42,'CLIENT','{"toolResultSlots":[0]}','fixture')""")
        } }
        val valid = files.newFile("confirmed.zip")
        ThreadPackage.pack(stage, id, valid)
        val table = ThreadPackageTable("saved_part", threadRowColumns.getValue("saved_part"))
        val partial = call.copy(state = ToolCallState.Incomplete, delivery = null, result = null)
        for (calls in listOf(listOf(partial), listOf(call.copy(slot = 1)), listOf(call, partial))) {
            val bodyRows = openDb(dbFile, false).use { db ->
                db.beginTransaction()
                try {
                    db.execSQL("DELETE FROM saved_part WHERE owner=?", arrayOf("body:reply"))
                    db.writeJson("body:reply", writeMessage(reply.copy(toolCalls = calls)))
                    ByteArrayOutputStream().also { ThreadPackageRows.write(db, table, id, it) }.toByteArray()
                } finally { db.endTransaction() }
            }
            val sample = fixtureArchive(valid) { it[table.path] = bodyRows }
            val destination = File(files.root, "incoming")
            assertThrows(IllegalArgumentException::class.java) { ThreadPackage.unpack(sample, destination) }
            assertFalse(destination.exists())
        }
    }

    @Test fun settingsAndNestedMetadataHaveExplicitFieldAndDuplicateChecks() = runBlocking {
        assertThrows(IllegalArgumentException::class.java) {
            packageJson("""{"outer":{"field":1,"field":2}}""".toByteArray())
        }
        fixture()
        openDb(File(stage, "timeline.db"), false).use { db ->
            val extra = JSONObject().put("assistant","valid").put("headers",JSONObject().put("private","sentinel")).toString().toByteArray()
            val hash = digest(extra)
            File(stage, "settings/$hash.json").writeBytes(extra)
            db.execSQL("UPDATE evt SET data=? WHERE eid='updated'", arrayOf(JSONObject().put("revision",hash).toString()))
        }
        val archive = File(files.root,"unpublished.zip")
        assertThrows(IllegalArgumentException::class.java) { ThreadPackage.pack(stage,id,archive) }
        assertFalse(archive.exists())
    }

}
