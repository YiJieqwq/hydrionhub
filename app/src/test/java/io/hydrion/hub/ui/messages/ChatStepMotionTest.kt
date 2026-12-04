package io.hydrion.hub.ui.messages

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Looper
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.roundToIntRect
import androidx.test.platform.app.InstrumentationRegistry
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.timeline.PlainChatFixture
import java.io.File
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

internal fun withStepTestMotion(scale: Float, block: () -> Unit) {
    fun setScale(value: Float) = ReflectionHelpers.callStaticMethod<Any?>(ValueAnimator::class.java, "setDurationScale",
        ReflectionHelpers.ClassParameter.from(Float::class.javaPrimitiveType, value))
    val original = ValueAnimator.getDurationScale()
    try { setScale(scale); block() } finally { setScale(original) }
}

@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h851dp-night-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatStepMotionTest : PlainChatFixture() {
    private val measuredTime = AtomicLong(1_000)
    private val events = Channel<Pair<String, JSONObject>>(Channel.UNLIMITED)
    private lateinit var vm: HubViewModel
    private val reply get() = vm.state.value.current.messages.last()
    private val turn get() = hasAnyAncestor(hasTestTag("message-turn-" + reply.id))
    private fun tagged(tag: String) = screen.onNode(turn and hasTestTag(tag), useUnmergedTree = true)
    private fun text(label: String) = screen.onNode(turn and hasText(label), useUnmergedTree = true)
    private fun bars() = screen.onAllNodes(turn and hasTestTag("step-duration-bar"), useUnmergedTree = true)
    private val thoughtLabel get() = screen.activity.getString(R.string.turn_thinking)
    private val thought = "Comparing greenhouse readings."
    private val tool = "local_records"

    private fun start() {
        vm = attach(isolatedApp(), null) { _, _, pending -> flow {
            val reducer = ResponsesEventAccumulator(pending, clockMs = measuredTime::get)
            emit(reducer.message)
            for ((type, data) in events) if (reducer.accept(data, type).deliver { emit(it) }) break
        } }
        val model = ProviderModel("sample", "Local fixture")
        screen.runOnIdle { vm.providers.save(Provider("example", Mode.Chat, "Fixture", ChatProtocol.ResponsesHttp.label,
            "https://fixture.invalid/v1", listOf(model)), "offline-example", model.id) }
        screen.onNodeWithContentDescription("消息输入框").performTextReplacement("Compare the readings")
        screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
        awaitReply { it.status == Generation.Generating }
        screen.mainClock.autoAdvance = false
    }

    @After fun close() {
        screen.mainClock.autoAdvance = true
        events.cancel()
        screen.runOnUiThread { owner.viewModelStore.clear() }
    }

    private fun awaitReply(condition: (Message) -> Boolean) = screen.waitUntil(12_000) {
        shadowOf(Looper.getMainLooper()).idle()
        vm.state.value.current.messages.lastOrNull()?.let { it.role == Role.Assistant && condition(it) } == true
    }
    private fun item(slot: Int, type: String, state: String, done: Boolean) {
        val item = JSONObject().put("id", "example-$slot").put("type", type).put("status", state)
        if (type == "reasoning") item.put("summary", JSONArray().put(JSONObject().put("type", "summary_text").put("text", thought)))
        else item.put("name", tool)
        check(events.trySend((if (done) "response.output_item.done" else "response.output_item.added") to
            JSONObject().put("output_index", slot).put("item", item)).isSuccess)
    }
    private fun respond(outcome: String) {
        check(events.trySend("response.$outcome" to JSONObject().put("response", JSONObject().put("status", outcome))).isSuccess)
    }
    private fun settle() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(180))
        screen.mainClock.advanceTimeBy(540)
        screen.waitForIdle()
    }
    private fun measuredAt(time: Long) { measuredTime.set(time); settle() }
    private fun bounds(node: SemanticsNodeInteraction): Rect {
        val r = node.assertIsDisplayed().fetchSemanticsNode().boundsInWindow.roundToIntRect()
        return Rect(r.left, r.top, r.right, r.bottom)
    }
    private fun frame(name: String? = null): Bitmap {
        screen.waitForIdle()
        val pixels = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        val output = System.getenv("HYDRION_CHAT_STEP_PREVIEW_DIR")
        if (name != null && output != null) {
            val directory = File(output)
            check(directory.isDirectory || directory.mkdirs())
            File(directory, "$name.png").outputStream().use { check(pixels.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
        return pixels
    }
    private fun changes(a: Bitmap, b: Bitmap, box: Rect): Int {
        var changed = 0
        for (y in box.top until box.bottom) for (x in box.left until box.right) {
            if (a.getPixel(x, y) != b.getPixel(x, y)) changed++
        }
        return changed
    }

    private fun crests(frame: Bitmap, wave: Rect): Map<Int, Double> {
        // For each interior x, locate the centre of the bright stroke over the quieter track.
        // A pulsing solid rectangle has no vertical travel and cannot satisfy this check.
        val centers = mutableMapOf<Int, Double>()
        for (x in wave.left + wave.height() until wave.right - wave.height() step 2) {
            val rows = wave.top until wave.bottom
            val levels = rows.map { y -> Color.green(frame.getPixel(x, y)) }
            val low = levels.min()
            val high = levels.max()
            if (high - low > 12) centers[x] = rows.filter { y -> levels[y - wave.top] >= low + .7 * (high - low) }.average()
        }
        return centers
    }

    private fun staysOnGlyphs(a: Bitmap, b: Bitmap, text: Rect) {
        val background = a.getPixel(text.right - 1, text.bottom - 1)
        for (y in text.top until text.bottom) for (x in text.left until text.right) {
            if (a.getPixel(x, y) == background && abs(Color.green(b.getPixel(x, y)) - Color.green(background)) > 2)
                fail("Highlight painted outside the text glyphs at ($x,$y)")
        }
    }
    private fun assertStatic(box: Rect) {
        val before = frame()
        try {
            screen.mainClock.advanceTimeBy(370)
            val after = frame()
            try { assertEquals("Static area $box", 0, changes(before, after, box)) } finally { after.recycle() }
        } finally { before.recycle() }
    }

    private fun assertStraightSpan(pixels: Bitmap, bar: Rect, from: Float, to: Float) {
        assertEquals("Reserved slot height", with(screen.density) { 10.dp.roundToPx() }, bar.height())
        val y = bar.centerY()
        val interiorX = bar.left + (bar.width() * (from + to) / 2).toInt()
        val fill = pixels.getPixel(interiorX, y)
        val thickness = with(screen.density) { 4.dp.roundToPx() }
        val top = bar.top + (bar.height() - thickness) / 2
        val background = pixels.getPixel(bar.left - 2, y)
        val straightRows = (bar.top until bar.bottom).filter { pixels.getPixel(interiorX, it) != background }
        assertEquals("Straight ink is 4dp and centered in the slot", (top until top + thickness).toList(), straightRows)
        val occupied = (bar.left until bar.right).filter { pixels.getPixel(it, y) == fill }
        assertEquals("Left edge of the recorded interval", bar.left + bar.width() * from, occupied.first().toFloat(), 1.5f)
        assertEquals("Right edge of the recorded interval", bar.left + bar.width() * to, occupied.last() + 1f, 1.5f)
        assertEquals("One contiguous measured interval", occupied.last() - occupied.first() + 1, occupied.size)
        assertNotEquals("Painted interval differs from the space above the track", pixels.getPixel(bar.centerX(), bar.top - 1), fill)
    }

    private fun centerBelowHeader(index: Int, label: String): Int {
        val header = screen.onNode(turn and hasText(label) and hasClickAction())
        return bounds(bars()[index]).centerY() - bounds(header).bottom
    }

    private fun assertSharedPaintedBoundary(first: Rect, second: Rect, settled: Boolean, targetFraction: Float = 2f / 3f) {
        val pixels = frame(if (settled) null else "steps-10-plus-5-in-transition")
        try {
            val quiet = Color.green(pixels.getPixel(second.left + second.width() / 4, second.centerY()))
            val bright = Color.green(pixels.getPixel(first.left + first.width() / 4, first.centerY()))
            assertTrue("Completed ink stands out from the quiet track", bright > quiet)
            val threshold = quiet + (bright - quiet) / 5
            fun painted(x: Int, y: Int) = Color.green(pixels.getPixel(x, y)) > threshold
            val completedEnd = 1 + (first.left until first.right).last { x -> painted(x, first.centerY()) }
            // The tip of the round wavy stroke can be above or below the center scanline.
            val runningStart = (second.left until second.right).first { x ->
                (second.top until second.bottom).any { y -> painted(x, y) }
            }
            assertEquals("Both rows share one painted boundary", completedEnd.toFloat(), runningStart.toFloat(), 1.5f)
            val target = first.left + first.width() * targetFraction
            if (settled) assertEquals("Measured share after the spring settles", target, completedEnd.toFloat(), 1.5f)
            else assertTrue("The shared boundary is still travelling from 1 to 2/3: x=$completedEnd",
                completedEnd > target + 1.5f && completedEnd < first.right - 1.5f)
        } finally { pixels.recycle() }
    }

    /** The measurement clock remains frozen. All pixel differences below are from real UI animation. */
    private fun checkRunningFrame(index: Int, start: Float, label: String, time: String, staticLabel: String? = null,
        name: String = if (index == 0) "single-running" else "10-plus-5-running") {
        bars()[index].performScrollTo()
        settle()
        val bar = bounds(bars()[index])
        val wave = bounds(tagged("step-running-wave"))
        val title = bounds(tagged("step-running-title").assertTextEquals(label))
        val timer = bounds(tagged("step-running-duration").assertTextEquals(time))
        val historical = staticLabel?.let { bounds(text(it)) }
        assertEquals("Wave starts at recorded fraction", bar.left + start * bar.width(), wave.left.toFloat(), 1.5f)
        assertEquals("Wave reaches the end of the live interval", bar.right.toFloat(), wave.right.toFloat(), 1.5f)
        assertEquals("Reserved slot height", with(screen.density) { 10.dp.roundToPx() }, bar.height())
        assertEquals(bar.top, wave.top)
        assertEquals(bar.bottom, wave.bottom)
        val before = frame("steps-$name-a")
        val beforeCrests = crests(before, wave)
        assertTrue("A curved stroke spans the interior", beforeCrests.size > wave.width() / 5 &&
            beforeCrests.values.max() - beforeCrests.values.min() >= 2.0)
        if (start == 0f) {
            // Use an entire measured row, where at least one complete wave fits between the caps.
            val middle = wave.left + wave.height() until wave.right - wave.height()
            val baseline = Color.green(before.getPixel(wave.centerX(), wave.top - 1))
            val peak = middle.maxOf { x -> (wave.top until wave.bottom).maxOf { y -> Color.green(before.getPixel(x, y)) } }
            val inkRows = (wave.top until wave.bottom).filter { y ->
                middle.any { x -> Color.green(before.getPixel(x, y)) > (baseline + peak) / 2 }
            }
            assertEquals("Wave reaches the top of its slot", wave.top.toFloat(), inkRows.first().toFloat(), 1f)
            assertEquals("Wave reaches the bottom of its slot", wave.bottom.toFloat(), inkRows.last() + 1f, 1f)
        }
        var changedTitle = false
        var changedTimer = false
        try {
            // Material's default speed is one wavelength per second. Compare a quarter-cycle
            // rather than two equivalent phases, then continue across a complete text shimmer.
            val startTime = screen.mainClock.currentTime
            for (offset in 125L..1_750L step 125L) {
                screen.mainClock.advanceTimeBy(startTime + offset - screen.mainClock.currentTime)
                val after = frame(if (offset == 250L) "steps-$name-b" else null)
                try {
                    if (offset == 250L) {
                        val afterCrests = crests(after, wave)
                        val moved = beforeCrests.count { (x, y) -> afterCrests[x]?.let { abs(it - y) >= 1.0 } == true }
                        assertTrue("Measured wave moves at a quarter-cycle", moved > beforeCrests.size / 4)
                    }
                    if (changes(before, after, title) > 3) changedTitle = true
                    if (changes(before, after, timer) > 2) changedTimer = true
                    staysOnGlyphs(before, after, title)
                    staysOnGlyphs(before, after, timer)
                    historical?.let { assertEquals("Completed title has no shimmer", 0, changes(before, after, it)) }
                    assertEquals("Wave stays out of the preceding time", 0,
                        changes(before, after, Rect(bar.left - 2, bar.top, wave.left - 1, bar.bottom)))
                    assertEquals("Right gutter", 0, changes(before, after, Rect(bar.right, bar.top, bar.right + 2, bar.bottom)))
                    for (y in listOf(bar.top - 1, bar.bottom)) {
                        assertEquals("No moving pixels beyond the track", 0, changes(before, after, Rect(bar.left, y, bar.right, y + 1)))
                    }
                    for (x in listOf(wave.left, wave.right - 1)) for (y in listOf(wave.top, wave.bottom - 1)) {
                        assertEquals("No wave outside the rounded cap", before.getPixel(x, y), after.getPixel(x, y))
                    }
                } finally { after.recycle() }
            }
        } finally { before.recycle() }
        assertTrue("Active title has a moving highlight", changedTitle)
        assertTrue("Active duration has a moving highlight", changedTimer)
    }

    @Test fun onlyTheActiveThoughtOrToolMovesOnTheRecordedScale() = withStepTestMotion(1f) {
        start()
        item(0, "reasoning", "in_progress", false)
        awaitReply { it.thought == thought && it.replySteps.singleOrNull()?.liveTime != null }
        measuredAt(990)
        bars().assertCountEquals(0)
        tagged("step-running-title").assertDoesNotExist()
        measuredAt(1_000)
        text("0.0s").assertIsDisplayed()
        tagged("step-running-wave").assertDoesNotExist()
        measuredAt(11_000)
        bars().assertCountEquals(1)
        checkRunningFrame(0, 0f, thoughtLabel, "10.0s")
        val thoughtCenter = centerBelowHeader(0, thoughtLabel)

        item(0, "reasoning", "completed", true)
        awaitReply { it.replySteps.singleOrNull()?.observedMs == 10_000L }
        settle()
        tagged("step-running-wave").assertDoesNotExist()
        tagged("step-running-title").assertDoesNotExist()
        assertEquals("Thought baseline is stable when finished", thoughtCenter, centerBelowHeader(0, thoughtLabel))
        assertStatic(bounds(bars()[0]))

        item(1, "mcp_call", "in_progress", false)
        awaitReply { it.replySteps.size == 2 && it.toolCalls.single().state == ToolCallState.Running }
        measuredAt(11_000)
        bars().assertCountEquals(2)
        text("0.0s").assertIsDisplayed()
        tagged("step-running-wave").assertDoesNotExist()
        val first = bounds(bars()[0])
        val second = bounds(bars()[1])
        assertEquals(first.left, second.left)
        assertEquals(first.right, second.right)
        assertTrue("Each interval has its own row", first.bottom < second.top)
        measuredTime.set(16_000)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(180))
        screen.mainClock.advanceTimeBy(320)
        tagged("step-running-duration").assertTextEquals("5.0s")
        assertSharedPaintedBoundary(bounds(bars()[0]), bounds(bars()[1]), settled = false)
        screen.mainClock.advanceTimeBy(2_000)
        assertSharedPaintedBoundary(bounds(bars()[0]), bounds(bars()[1]), settled = true)
        checkRunningFrame(1, 2f / 3, tool, "5.0s", thoughtLabel)
        val toolCenter = centerBelowHeader(1, tool)
        val active = frame()
        try { assertStraightSpan(active, bounds(bars()[0]), 0f, 2f / 3) } finally { active.recycle() }

        item(1, "mcp_call", "completed", true)
        awaitReply { it.replySteps.last().observedMs == 5_000L }
        settle()
        tagged("step-running-wave").assertDoesNotExist()
        tagged("step-running-duration").assertDoesNotExist()
        assertEquals("Tool baseline is stable when finished", toolCenter, centerBelowHeader(1, tool))
        respond("completed")
        awaitReply { it.status == Generation.Completed }
        measuredAt(65_000)
        val saved = frame("steps-10-plus-5-finished")
        try {
            assertStraightSpan(saved, bounds(bars()[0]), 0f, 2f / 3)
            assertStraightSpan(saved, bounds(bars()[1]), 2f / 3, 1f)
        } finally { saved.recycle() }
        assertStatic(bounds(bars()[1]))
        assertEquals(listOf(10_000L, 5_000L), reply.replySteps.map { it.observedMs })
    }

    @Test fun liveToolAfterProseSharesTheCompletedThoughtScale() = withStepTestMotion(1f) {
        start()
        item(0, "reasoning", "in_progress", false)
        awaitReply { it.replySteps.singleOrNull()?.liveTime != null }
        measuredTime.set(11_000)
        item(0, "reasoning", "completed", true)
        awaitReply { it.replySteps.singleOrNull()?.observedMs == 10_000L }
        val prose = "Here is the first reading."
        check(events.trySend("response.output_text.delta" to JSONObject().put("output_index", 1)
            .put("content_index", 0).put("delta", prose)).isSuccess)
        awaitReply { it.text == prose }
        item(2, "mcp_call", "in_progress", false)
        awaitReply { message ->
            val call = message.toolCalls.singleOrNull()
            call?.state == ToolCallState.Running && call.bodyOffset == prose.length
        }
        measuredAt(11_000)
        bars().assertCountEquals(2)
        val body = bounds(text(prose))
        assertTrue("Prose separates the two step groups", bounds(bars()[0]).bottom <= body.top && body.bottom <= bounds(bars()[1]).top)
        text("0.0s").assertIsDisplayed()
        tagged("step-running-wave").assertDoesNotExist()
        val initial = frame()
        try { assertStraightSpan(initial, bounds(bars()[0]), 0f, 1f) } finally { initial.recycle() }

        for (seconds in listOf(2, 5)) {
            measuredAt(11_000L + seconds * 1_000L)
            screen.mainClock.advanceTimeBy(2_000)
            tagged("step-running-duration").assertTextEquals("${seconds}.0s")
            assertSharedPaintedBoundary(bounds(bars()[0]), bounds(bars()[1]), settled = true,
                targetFraction = 10f / (10 + seconds))
        }
        checkRunningFrame(1, 2f / 3, tool, "5.0s", thoughtLabel, name = "prose-10-plus-5")
        item(2, "mcp_call", "completed", true)
        respond("completed")
        awaitReply { it.status == Generation.Completed }
        settle()
        assertEquals(listOf(10_000L, 5_000L), reply.replySteps.map { it.observedMs })
        tagged("step-running-wave").assertDoesNotExist()
    }

    @Test fun reducedMotionKeepsTheRunningMeasurementStatic() = withStepTestMotion(0f) {
        start()
        item(0, "mcp_call", "in_progress", false)
        awaitReply { it.toolCalls.singleOrNull()?.state == ToolCallState.Running }
        measuredAt(3_000)
        val bar = bounds(bars()[0])
        val title = bounds(text(tool))
        val time = bounds(text("2.0s"))
        val still = frame("steps-reduced-motion")
        try { assertStraightSpan(still, bar, 0f, 1f) } finally { still.recycle() }
        assertStatic(Rect(minOf(title.left, bar.left), minOf(title.top, time.top), maxOf(time.right, bar.right), bar.bottom))
        measuredAt(6_000)
        text("5.0s").assertIsDisplayed()
        assertTrue(reply.status.isActive)
    }

    @Test fun anActiveReplyAloneCannotAnimateUnmeasuredSteps() = withStepTestMotion(1f) {
        start()
        // A public thought delta has no observed start. A function call request is not execution.
        check(events.trySend("response.reasoning_summary_text.delta" to
            JSONObject().put("output_index", 0).put("delta", thought)).isSuccess)
        awaitReply { it.thought == thought }
        item(1, "function_call", "in_progress", false)
        awaitReply { it.toolCalls.singleOrNull()?.state == ToolCallState.Requested }
        measuredAt(11_000)
        assertTrue(reply.status.isActive)
        assertTrue(reply.replySteps.all { it.liveTime == null && it.observedMs == null })
        bars().assertCountEquals(0)
        tagged("step-running-title").assertDoesNotExist()
        tagged("step-running-duration").assertDoesNotExist()
        tagged("step-running-wave").assertDoesNotExist()
        assertStatic(bounds(text(thoughtLabel)))
        assertStatic(bounds(text(tool)))
    }

    @Test fun cancellationKeepsOnlyFinishedEvidence() = checkInterrupted(cancel = true)
    @Test fun transportErrorKeepsOnlyFinishedEvidence() = checkInterrupted(cancel = false)

    private fun checkInterrupted(cancel: Boolean) = withStepTestMotion(1f) {
        start()
        item(0, "reasoning", "in_progress", false)
        awaitReply { it.replySteps.singleOrNull()?.liveTime != null }
        measuredTime.set(11_000)
        item(0, "reasoning", "completed", true)
        awaitReply { it.replySteps.singleOrNull()?.observedMs == 10_000L }
        item(1, "mcp_call", "in_progress", false)
        awaitReply { it.toolCalls.singleOrNull()?.state == ToolCallState.Running }
        measuredAt(16_000)
        tagged("step-running-duration").assertTextEquals("5.0s")
        if (cancel) screen.onNodeWithContentDescription("停止生成").performClick() else respond("failed")
        awaitReply { it.status == if (cancel) Generation.Stopped else Generation.Error }
        measuredAt(76_000)
        assertEquals(listOf(10_000L, null), reply.replySteps.map { it.observedMs })
        assertEquals(ToolCallState.Incomplete, reply.toolCalls.single().state)
        tagged("step-running-wave").assertDoesNotExist()
        tagged("step-running-title").assertDoesNotExist()
        text("5.0s").assertDoesNotExist()
        text("10.0s").assertIsDisplayed()
        bars().assertCountEquals(1)
        assertStatic(bounds(bars()[0]))
    }
}
