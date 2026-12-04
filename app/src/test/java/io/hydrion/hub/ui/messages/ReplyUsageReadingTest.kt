package io.hydrion.hub.ui.messages

import io.hydrion.hub.model.*
import org.junit.Assert.*
import org.junit.Test

class ReplyUsageReadingTest {
    private val reply = Message(role = Role.Assistant, text = "Hello")

    @Test fun partitionsNeverDoubleCountAndUnknownIsDifferentFromZero() {
        val reading = requireNotNull(replyUsageReading(reply.copy(
            parameters = mapOf("context_window_tokens" to "200"),
            usage = TokenUsage(inputTokens = 80, outputTokens = 20, cachedInputTokens = 20, reasoningTokens = 4))))
        assertEquals(100L, reading.total)
        assertEquals(.8, reading.inputShareOfTotal!!, 1e-9)
        assertEquals(.4, reading.windowUsed!!, 1e-9)
        assertEquals(60L, reading.input.remainder)
        assertEquals(16L, reading.output.remainder)
        assertEquals(.25, reading.input.fraction!!, 1e-9)
        assertEquals(.2, reading.output.fraction!!, 1e-9)
        assertEquals(0L, UsagePartition(10, 10).remainder)
        assertNull(UsagePartition(0, 0).fraction)
        assertNull(UsagePartition(10, null).remainder)
        assertNull(UsagePartition(2, 3).remainder)
        val mismatch = requireNotNull(replyUsageReading(reply.copy(usage = TokenUsage(8, 9, totalTokens = 100))))
        assertNull(mismatch.inputShareOfTotal)
        assertNull(mismatch.windowUsed)
        val unknownLimit = requireNotNull(replyUsageReading(reply.copy(
            parameters = mapOf("context_window_tokens" to "128000"), usage = TokenUsage(inputTokens = 2))))
        assertNull(unknownLimit.window)
    }

    @Test fun firstSubstantiveEventStartsAtDispatchAndAnUnrecordedThoughtIsNeverSubstituted() {
        var now = 0L
        val generation = ReplyObservation { now }
        val meter = RequestInputMeter(reply) { now }
        meter.begin("fixture")
        val wire = requireNotNull(meter.wire)
        now = 400
        wire.start()
        now = 650
        val empty = reply.copy(text = "", status = Generation.Generating)
        wire.observe(empty)
        generation.record(empty, true)
        now = 1000
        val thought = empty.copy(thought = "Considering the question")
        wire.observe(thought)
        generation.record(thought, true)
        now = 1600
        val body = thought.copy(text = "Hello")
        wire.observe(body)
        generation.record(body, true)
        now = 2000
        val complete = body.copy(status = Generation.Completed)
        wire.observe(complete)
        val saved = generation.record(complete, true).copy(requestTimeline = meter.finishTimeline())
        assertEquals(1000L, saved.timing!!.firstTokenMs)
        assertEquals(1600L, saved.requestTimeline.single().firstBodyMs)
        // Actual first response was 600 ms. The wire stores no first-reasoning instant.
        assertNull(requireNotNull(replyUsageReading(saved)).firstResponseMs)
        assertEquals(1600L, requireNotNull(replyUsageReading(saved)).durationMs)
    }

    @Test fun oneCompletedWireWithObservedTextOrToolCanReportFirstResponse() {
        var now = 400L
        val meter = RequestInputMeter(reply) { now }
        meter.begin("fixture")
        val wire = requireNotNull(meter.wire)
        wire.start()
        now = 600
        val empty = reply.copy(text = "", status = Generation.Generating)
        wire.observe(empty)
        now = 1000
        val tool = ReplyToolCall("lookup", ToolCallState.Requested, slot = 0)
        wire.observe(empty.copy(toolCalls = listOf(tool)))
        now = 1600
        val complete = reply.copy(toolCalls = listOf(tool), usage = TokenUsage(outputTokens = 12))
        wire.observe(complete)
        val row = complete.copy(requestTimeline = meter.finishTimeline())
        val reading = requireNotNull(replyUsageReading(row))
        assertEquals(600L, reading.firstResponseMs)
        assertEquals(10.0, reading.tokensPerSecond!!, 1e-9)
        assertFalse(reading.textOnly)
        val first = row.requestTimeline.single()
        val textOnly = reply.copy(requestTimeline = listOf(first.copy(toolMs = emptyList())))
        assertEquals(1200L, requireNotNull(replyUsageReading(textOnly)).firstResponseMs)
        assertNull(requireNotNull(replyUsageReading(row.copy(status = Generation.Stopped))).firstResponseMs)
        assertNull(requireNotNull(replyUsageReading(row.copy(requestTimeline = listOf(first, first.copy(number = 2))))).firstResponseMs)
    }
    @Test fun aLegacyToolOrInterruptedContinuationCannotBorrowThePreviousRequestsRate() {
        val receipt = TokenUsage(100, 20, 120)
        val tool = ReplyToolCall("search", ToolCallState.Completed, slot = 0)
        val legacy = reply.copy(usage = receipt, toolCalls = listOf(tool), timing = ReplyTiming(100, 500, 2000))
        val reading = requireNotNull(replyUsageReading(legacy))
        assertEquals(2000L, reading.durationMs)
        assertEquals(20L, reading.output.total)
        assertNull(reading.tokensPerSecond)
        val rounds = listOf(RequestTimeline(1, 100, toolMs = listOf(200), endedMs = 300),
            RequestTimeline(2, 1000, endedMs = 1400))
        for (status in listOf(Generation.Error, Generation.Stopped)) {
            val stopped = requireNotNull(replyUsageReading(legacy.copy(status = status, requestTimeline = rounds)))
            assertNull(stopped.total)
            assertNull(stopped.output.total)
            assertNull(stopped.tokensPerSecond)
            assertEquals(400L, stopped.durationMs)
        }
        val complete = requireNotNull(replyUsageReading(legacy.copy(requestTimeline = rounds)))
        assertEquals(50.0, complete.tokensPerSecond!!, 1e-9)
        val openLast = requireNotNull(replyUsageReading(legacy.copy(requestTimeline =
            listOf(rounds.first(), rounds.last().copy(endedMs = null)))))
        assertNull(openLast.durationMs)
        assertNull(openLast.tokensPerSecond)
    }

}
