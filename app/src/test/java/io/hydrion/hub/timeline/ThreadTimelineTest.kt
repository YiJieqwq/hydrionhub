package io.hydrion.hub.timeline

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.TimelineFact as F
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ThreadTimelineTest {
    @get:Rule val temp = TemporaryFolder()
    private val initial = TimelineSettings("assistant", "fixture-provider", "model-a")
    private fun obj(id: String, f: F) = Observation(id, f, 1_000L)
    private fun frame(id: String, f: F, remote: String? = null) = Observation(id, f, 1_250L, Origin.PROVIDER, remote)

    private suspend fun create() = ThreadTimeline.create(temp.root, "one", initial)
    private suspend fun seed(s: ThreadTimeline) {
        s.append(listOf(obj("turn", F.Turn), obj("gen", F.Generation("turn")), obj("user", F.Input("gen", "Hello")),
            obj("req", F.Request("gen")), obj("attempt", F.Attempt("gen")),
            obj("send", F.Dispatch("req", "attempt", s.initialSettings, listOf(InputSlice("user", "Hello")), "prefix-a")),
            frame("r", F.Response("send", "p1"))))
    }
    private suspend fun rejected(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected an invalid fact to be rejected")
        } catch (_: IllegalArgumentException) {
            // Contract rejection; any other failure must escape.
        }
    }

    @Test fun fakeStreamReconnectsDeduplicatesAndPreservesTheObservedTerminal() = runBlocking<Unit> {
        create().use { s ->
            seed(s)
            val recovering = Observation("noticed", F.ItemEnd("r", "answer", Outcome.INTERRUPTED),
                2_000, Origin.RECOVERY, clockRun = "new-process", elapsedMs = 10)
            val beforeRestart = s.append(listOf(
                frame("start", F.ItemBegin("r", "answer", "user", ItemType.TEXT), "1"), recovering)).last()
            val incomplete = s.chat("gen", beforeRestart).last()
            assertEquals(Outcome.INTERRUPTED, incomplete.outcome)
            assertNull(incomplete.endedAtMs)
            assertEquals(Origin.RECOVERY, incomplete.terminalOrigin)
            val ends = s.append(listOf(
                obj("attempt2", F.Attempt("gen")),
                obj("resend", F.Dispatch("req", "attempt2", s.initialSettings, listOf(InputSlice("user", "Hello")))),
                frame("reconnected", F.Response("resend", "p1")),
                frame("done", F.ItemEnd("reconnected", "answer", Outcome.COMPLETED, 1_150L, "First"), "2"),
                frame("duplicate-done", F.ItemEnd("r", "answer", Outcome.COMPLETED, 1_150L, "First"), "2"),
            ))
            assertEquals(ends[3], ends[4])
            // The second response on this attempt reuses item and source IDs. End arrives before begin.
            s.append(listOf(frame("r2", F.Response("resend", "p2")),
                frame("done2", F.ItemEnd("r2", "answer", Outcome.COMPLETED, 1_200, "Second"), "2"),
                frame("begin2", F.ItemBegin("r2", "answer", "user", ItemType.TEXT), "1")))
            val h = s.watermark()
            val parts = s.chat("gen", h)
            assertEquals(listOf("Hello", "First", "Second"), parts.map { it.text })
            assertEquals(listOf("user", "user", "user"), parts.map { it.boundary })
            assertEquals(Origin.PROVIDER, parts[1].terminalOrigin)
            assertEquals(1_150L, parts[1].endedAtMs)
            assertNull(s.chat("gen", beforeRestart).last().text)
            assertEquals(listOf(1L, 2L), s.events("turn", h).filter { it.kind == FactKind.ATTEMPT }.map { it.number })
            val recovery = s.events("turn", h).single { it.id == "noticed" }
            assertEquals(2_000L, recovery.observedAtMs)
            assertEquals("new-process", recovery.clockRun)
            assertEquals(10L, recovery.elapsedMs)
            rejected {
                s.append(listOf(obj("rolled-back", F.Turn),
                    frame("conflict", F.ItemEnd("r", "answer", Outcome.COMPLETED, 1_150, "Changed"), "2")))
            }
            assertEquals(h, s.watermark())
            assertEquals(1L, s.turns(h).single().number)
        }
        ThreadTimeline.open(File(temp.root, "one")).use { reopened ->
            assertEquals("Second", reopened.chat("gen", reopened.watermark()).last().text)
            assertEquals(3, reopened.chat("gen", reopened.watermark()).size)
        }
    }

    @Test fun toolResultAndExactDeliveredSliceStaySeparateAndReplayHasNoSideEffects() = runBlocking<Unit> {
        var fixtureEffects = 0
        val long = "output-".repeat(30_000)
        create().use { s ->
            seed(s)
            s.append(listOf(frame("a", F.ToolProposed("r", "call-a", "ping")),
                frame("b", F.ToolProposed("r", "call-b", "ping")), obj("xa", F.ToolExecution("a")),
                obj("xb", F.ToolExecution("b")), frame("c", F.ToolProposed("r", "call-c", "count")),
                obj("xc", F.ToolExecution("c"))))
            fixtureEffects++ // Synthetic tool completed externally, then the recorder lost the confirmation.
            s.append(listOf(obj("rb", F.ToolResult("xb", ToolOutcome.SUCCEEDED, "B")),
                obj("ra", F.ToolResult("xa", ToolOutcome.SUCCEEDED, long)),
                obj("uncertain", F.ToolResult("xc", ToolOutcome.UNKNOWN)),
                obj("next", F.Request("gen")), obj("out", F.Dispatch("next", "attempt", s.initialSettings,
                    listOf(InputSlice("rb", "B"), InputSlice("ra", "preview")))),
                obj("delivery", F.ToolDelivery("ra", "out"))))
            assertEquals(long, s.tool("a", s.watermark())!!.fullOutput)
            assertEquals(listOf("out"), s.tool("a", s.watermark())!!.deliveries)
            assertEquals("B", s.tool("b", s.watermark())!!.fullOutput)
            assertEquals(listOf("B", "preview"), s.inputs("out", s.watermark()).map { it.text })
            assertEquals("preview", s.inputs("out", s.watermark(), afterPosition = 0).single().text)
            rejected { s.append(listOf(obj("unrelated", F.ToolDelivery("uncertain", "out")))) }
        }
        repeat(2) {
            ThreadTimeline.open(File(temp.root, "one")).use { s ->
                assertEquals(ToolOutcome.UNKNOWN, s.tool("c", s.watermark())!!.outcome)
                assertNull(s.tool("c", s.watermark())!!.fullOutput)
                assertEquals(1, fixtureEffects)
            }
        }
    }

    @Test fun fakeBashDisplaysCommittedChannelsDuringExecutionAndSendsOnlyTheFinalResult() = runBlocking<Unit> {
        create().use { s ->
            seed(s)
            s.append(listOf(frame("cmd", F.ToolProposed("r", "c", "bash")), obj("x", F.ToolExecution("cmd")),
                frame("other-cmd", F.ToolProposed("r", "other", "bash")), obj("y", F.ToolExecution("other-cmd"))))
            val one = F.ToolOutput("x", 1, OutputChannel.STDOUT, "first batch")
            val two = F.ToolOutput("x", 2, OutputChannel.STDERR, "diagnostic")
            ThreadTimeline.open(File(temp.root, "one")).use { screen ->
                val first = s.append(listOf(obj("piece1", one))).single()
                assertEquals(listOf("first batch"), screen.output("x", first)!!.chunks.map { it.text })
                val third = s.append(listOf(obj("piece3", F.ToolOutput("x", 3, OutputChannel.STDOUT, "third batch")))).single()
                assertEquals(listOf(3L), screen.outputChanges("x", first, third).map { it.chunk.number })
                s.append(listOf(obj("piece2", two), obj("piece2-replay", two),
                    obj("other-piece", F.ToolOutput("y", 1, OutputChannel.STDERR, "other execution"))))
                assertEquals(listOf(2L), screen.outputChanges("x", third, screen.watermark()).map { it.chunk.number })
                val observed = screen.output("x", screen.watermark(), afterNumber = 1)!!
                assertEquals(listOf(OutputChunk(2, OutputChannel.STDERR, "diagnostic"),
                    OutputChunk(3, OutputChannel.STDOUT, "third batch")), observed.chunks)
                assertEquals(ToolOutcome.UNKNOWN, observed.outcome)
                assertFalse(observed.hasFinalOutput)
                assertEquals(1, screen.output("x", first)!!.chunks.size)
                assertTrue(screen.tool("cmd", screen.watermark())!!.deliveries.isEmpty())
                rejected { s.append(listOf(obj("leak", F.Dispatch("req", "attempt", s.initialSettings,
                    listOf(InputSlice("piece1", "first batch")))))) }
            }
            // The fake producer's unpublished tail is lost here. No final event is synthesized on open.
        }
        ThreadTimeline.open(File(temp.root, "one")).use { s ->
            val partial = s.output("x", s.watermark())!!
            assertEquals(listOf(1L, 2L, 3L), partial.chunks.map { it.number })
            assertEquals(ToolOutcome.UNKNOWN, partial.outcome)
            assertNull(s.tool("cmd", s.watermark())!!.fullOutput)
            rejected { s.append(listOf(obj("changed-chunk", F.ToolOutput("x", 2, OutputChannel.STDOUT, "changed")))) }
            // Only an independently confirmed completion can deliver the synthetic result.
            s.append(listOf(obj("final", F.ToolResult("x", ToolOutcome.SUCCEEDED, "final view")),
                obj("follow", F.Request("gen")), obj("sent-final", F.Dispatch("follow", "attempt", s.initialSettings,
                    listOf(InputSlice("final", "final view")))), obj("delivered", F.ToolDelivery("final", "sent-final")),
                obj("delivery-replay", F.ToolDelivery("final", "sent-final"))))
            assertEquals(listOf("sent-final"), s.tool("cmd", s.watermark())!!.deliveries)
            assertEquals(listOf("final view"), s.inputs("sent-final", s.watermark()).map { it.text })
            assertTrue(s.output("x", s.watermark())!!.hasFinalOutput)
            assertEquals("other execution", s.output("y", s.watermark())!!.chunks.single().text)
        }
    }

    @Test fun steersKeepTheirOwnBoundaryAcrossStopsVersionsAndTheNextTurn() = runBlocking<Unit> {
        create().use { s ->
            seed(s)
            val submitted = s.append(listOf(
                obj("A", F.Input("gen", "same", true)), obj("B", F.Input("gen", "same", true)),
                obj("C", F.Input("gen", "same", true)))).last()
            s.append(listOf(obj("accepted-a", F.SteerAccepted("A")),
                obj("next", F.Request("gen")), obj("update", F.Dispatch("next", "attempt", s.initialSettings,
                    listOf(InputSlice("A", "same")))), obj("used-a", F.SteerApplied("A", "update")),
                frame("ack-response", F.Response("update", "update-id")),
                frame("ack-a", F.SteerAppliedToResponse("A", "ack-response")),
                frame("used-c", F.SteerAppliedToResponse("C", "r")),
                obj("stop", F.EntityEnd("gen", Outcome.CANCELLED)), obj("gen2", F.Generation("turn")),
                obj("t2", F.Turn), obj("g3", F.Generation("t2")), obj("q3", F.Request("g3")),
                obj("a3", F.Attempt("g3")), obj("s3", F.Dispatch("q3", "a3", s.initialSettings, emptyList())),
                frame("r3", F.Response("s3", "p1")), obj("late", F.SteerAccepted("B"))))
            val h = s.watermark()
            assertEquals(SteerState(true, false, null, null), s.steer("B", submitted))
            assertEquals(SteerState(true, true, null, null), s.steer("B", h))
            assertEquals(SteerState(true, true, "update", "ack-response"), s.steer("A", h))
            assertEquals("r", s.steer("C", h)!!.appliedResponse)
            rejected { s.append(listOf(frame("cross", F.SteerAppliedToResponse("B", "r3")))) }
            rejected { s.append(listOf(obj("carry", F.Dispatch("q3", "a3", s.initialSettings, listOf(InputSlice("B", "same")))))) }
            rejected { s.append(listOf(obj("not-sent", F.SteerApplied("B", "send")))) }
            assertTrue(s.chat("g3", h).isEmpty())
            assertEquals(listOf("user", "A", "B", "C"), s.chat("gen", h).map { it.boundary })
            assertEquals(listOf(2L, 1L), s.turns(h).map { it.number })
            assertEquals("gen2", s.selectedGeneration("turn", h))
            s.append(listOf(obj("pick", F.GenerationSelected("gen"))))
            assertEquals("gen", s.selectedGeneration("turn", s.watermark()))
        }
    }

    @Test fun immutableSettingsCompactionAndOpaqueDataSurviveAClosedThreadCopy() = runBlocking<Unit> {
        val other = initial.copy(model = "model-b")
        val bytes = "private synthetic artifact".toByteArray()
        lateinit var revision: String
        lateinit var asset: AppAsset
        var cut = 0L
        create().use { s ->
            seed(s)
            revision = s.registerSettings(other)
            asset = s.registerAsset("synthetic attachment".byteInputStream())
            assertEquals(asset, s.registerAsset("synthetic attachment".byteInputStream()))
            s.append(listOf(obj("asset", F.Asset("user", asset)),
                obj("system", F.RequestContext("req", ContextPart.SYSTEM, "fixture instruction"))))
            val produced = s.append(listOf(
                frame("opaque", F.Opaque("r", "compaction", bytes, "prefix-a")),
                obj("product", F.CompactionProduced("gen", "user", "r", "opaque")))).last()
            assertNull(s.context("gen", produced).appliedProduct)
            s.append(listOf(obj("used", F.CompactionApplied("product")), obj("cursor", F.CursorMoved("gen", "used")),
                obj("frozen", F.Dispatch("req", "attempt", s.initialSettings, listOf(InputSlice("used", null), InputSlice("asset", null), InputSlice("system", "fixture instruction")), "prefix-a")),
                obj("changed", F.SettingsChanged("turn", revision))))
            cut = s.watermark()
            assertEquals(other, s.settingsAt(cut))
            assertEquals(initial, s.settingsAt(produced))
            for ((config, prefix) in listOf(revision to "prefix-a", s.initialSettings to "different", s.initialSettings to null)) {
                rejected { s.append(listOf(obj("bad", F.Dispatch("req", "attempt", config, listOf(InputSlice("used", null)), prefix)))) }
            }
            assertEquals(ContextSelection("used", "product"), s.context("gen", cut))
            assertFalse(s.events("turn", cut).toString().contains(bytes.toString(Charsets.UTF_8)))
            assertEquals(listOf("Hello"), s.chat("gen", cut).map { it.text })
        }
        val original = File(temp.root, "one")
        val moved = File(temp.root, "portable")
        assertTrue(original.copyRecursively(moved))
        assertEquals("synthetic attachment", File(File(moved, "assets"), asset.hash).readText())
        ThreadTimeline.open(moved).use { s ->
            assertEquals("one", s.threadId)
            assertEquals(cut, s.watermark())
            assertEquals(s.initialSettings, s.dispatch("frozen", cut)!!.settingsRevision)
            val slices = s.inputs("frozen", cut)
            assertEquals(digest(bytes), slices[0].opaqueDigest)
            assertNull(slices[0].text)
            assertEquals(asset.hash, slices[1].assetDigest)
            assertEquals("fixture instruction", slices[2].text)
            assertEquals(other, s.settingsAt(cut))
        }
        SQLiteDatabase.openDatabase(File(moved, "timeline.db").path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.query("SELECT body FROM provider_body WHERE hash=?", digest(bytes)).use { rows ->
                assertTrue(rows.moveToFirst())
                assertArrayEquals(bytes, rows.getBlob(0))
            }
        }
        val config = File(moved, "settings/$revision.json")
        config.writeText("{}")
        ThreadTimeline.open(moved).use { s ->
            assertTrue(runCatching { s.settingsAt(cut) }.exceptionOrNull() is IllegalStateException)
        }
        assertEquals(other, ThreadTimeline.open(original).use { it.settingsAt(cut) })
    }

    @Test fun backgroundReaderSeesCommittedBatchesAndRetainsItsPageAnchor() = runBlocking<Unit> {
        create().use { s ->
            seed(s)
            ThreadTimeline.open(File(temp.root, "one")).use { reader ->
                val cut = reader.watermark()
                val wrote = CountDownLatch(1)
                val proceed = CountDownLatch(1)
                val batch = sequence {
                    yield(obj("t2", F.Turn))
                    wrote.countDown()
                    check(proceed.await(20, TimeUnit.SECONDS))
                    yield(obj("t3", F.Turn))
                }
                val writer = async(Dispatchers.IO) { s.append(batch.asIterable()) }
                try {
                    assertTrue(wrote.await(20, TimeUnit.SECONDS))
                    withTimeout(5_000) {
                        assertEquals(cut, reader.watermark())
                        assertEquals(listOf("turn"), reader.turns(cut).map { it.id })
                    }
                } finally {
                    proceed.countDown()
                }
                writer.await()
                val end = reader.watermark()
                val first = reader.turns(end, limit = 1).single()
                assertEquals("t3", first.id)
                assertEquals(listOf("t2", "turn"), reader.turns(end, first.seq).map { it.id })
                assertEquals(listOf("turn"), reader.turns(cut).map { it.id })
            }
        }
    }
}
