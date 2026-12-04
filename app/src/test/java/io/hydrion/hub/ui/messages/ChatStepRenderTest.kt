package io.hydrion.hub.ui.messages

import android.graphics.Bitmap
import android.graphics.Color
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.CONTEXT_WINDOW_PARAMETER
import io.hydrion.hub.timeline.PlainChatFixture
import java.io.File
import kotlin.math.roundToInt
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatStepRenderTest : PlainChatFixture() {
    @After fun releaseChat() = screen.runOnUiThread { owner.viewModelStore.clear() }

    @Test @Config(qualifiers = "en-rUS-w393dp-h851dp-night-xhdpi")
    fun englishChatStepsAndAnchoredUsage() = inspectChat(chinese = false)

    @Test @Config(qualifiers = "en-rUS-w320dp-h851dp-night-xhdpi")
    fun englishNarrowChatStepsAndAnchoredUsage() = inspectChat(chinese = false)

    @Test @Config(qualifiers = "zh-rCN-w393dp-h851dp-night-xhdpi")
    fun chineseChatStepsAndAnchoredUsage() = inspectChat(chinese = true)

    @Test @Config(qualifiers = "zh-rCN-w320dp-h851dp-night-xhdpi")
    fun chineseNarrowChatStepsAndAnchoredUsage() = inspectChat(chinese = true)

    private fun inspectChat(chinese: Boolean) {
        fun local(en: String, zh: String) = if (chinese) zh else en
        val question = Message(id = "greenhouse-question", role = Role.User, createdAt = 1_795_500_000_000L,
            text = local("How warm was the greenhouse today?", "今天温室里有多暖？"))
        val query = local(
            "spring greenhouse temperature ranges for basil seedlings and young tomato plants growing side by side during their first weeks",
            "查询早春温室里罗勒幼苗与刚移栽的番茄在同一张苗床生长时，适宜的白天气温和夜间温度范围，以及不同生长阶段的差异")
        val thought = local("I’ll compare the readings from both beds.", "我会把两块苗床的读数放在一起比较。")
        val output = local("Basil 22 °C · Tomatoes 24 °C", "罗勒 22 °C · 番茄 24 °C")
        val search = ReplyToolCall("search_web", ToolCallState.Completed, 0, slot = 1,
            arguments = JSONObject().put("query", query).toString(),
            result = local("Both crops prefer a warm daytime temperature.", "两种作物都适合温暖的白天气温。"))
        val shell = ReplyToolCall("workspace_shell", ToolCallState.Completed, 0, slot = 2,
            arguments = JSONObject().put("command", "printf '%s' '22 °C / 24 °C'").toString(),
            result = JSONObject().put("stdout", output).put("exitCode", 0).toString())
        val reply = Message(id = "greenhouse-answer", role = Role.Assistant, replyTo = question.id,
            createdAt = question.createdAt + 3_340, thought = thought,
            parameters = mapOf(CONTEXT_WINDOW_PARAMETER to "1024"),
            text = local("The basil bed reached 22 °C and the tomatoes reached 24 °C.", "罗勒苗床升到了 22 °C，番茄苗床升到了 24 °C。"),
            toolCalls = listOf(search, shell), replySteps = listOf(ReplyStep.Thought(0, 0, 0, thought.length, 820),
                ReplyStep.Tool(1, 1_320), ReplyStep.Tool(2, 460)),
            usage = TokenUsage(176, 48, 224, 32, 8), timing = ReplyTiming(120, 2_700, 3_340),
            requestTimeline = listOf(
                RequestTimeline(1, startedMs = 20_000, toolMs = listOf(20_840, 20_880), endedMs = 20_900),
                RequestTimeline(2, startedMs = 22_590, firstBodyMs = 22_700, endedMs = 23_340)))
        val chat = Conversation(title = local("Greenhouse journal", "温室观察记录"), messages = listOf(question, reply),
            updatedAt = reply.createdAt)
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat),
            lastThreads = mapOf(chat.assistantId to chat.id)))))
        val vm = attach(app, null, ResponsesTransport { error("Rendering saved records must stay offline") })
        screen.runOnIdle { vm.openConversation(chat.id) }

        val resources = screen.activity.resources
        val locale = local("en-", "zh-") + resources.configuration.screenWidthDp
        fun text(value: String) = screen.onNodeWithText(value, useUnmergedTree = true)
        val hint = resources.getString(R.string.chat_message_hint, LocalAssistant.Default.name)
        val thoughtLabel = resources.getString(R.string.turn_thinking)
        val fold = screen.onNodeWithTag("steps-fold-control")
        fun durations() = screen.onAllNodesWithTag("step-duration-bar", useUnmergedTree = true)
        text(reply.text).assertIsDisplayed()
        text(hint).assertIsDisplayed()
        text(thoughtLabel).assertDoesNotExist()
        val title = text(search.stepTitle(resources)).assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        title.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(2, layouts.single().lineCount)
        assertTrue("Long titles must ellipsize at two lines", layouts.single().isLineEllipsized(1))
        val collapsedFrame = frame("$locale-collapsed")
        val collapsedSegments = try {
            measuredSegments(collapsedFrame, listOf(820, 2_140, 2_600))
        } finally { collapsedFrame.recycle() }

        fold.performClick()
        text(output).assertDoesNotExist()
        screen.onNode(hasText(thoughtLabel) and hasClickAction()).performClick()
        screen.onNodeWithTag("step-inline-toggle:tool:2").performClick()
        text(thought).assertIsDisplayed()
        text(output).assertIsDisplayed()
        text(reply.text).assertIsDisplayed()
        text(hint).assertIsDisplayed()
        durations().assertCountEquals(3)
        assertTrue("The Shell duration precedes its output",
            durations()[2].getUnclippedBoundsInRoot().bottom <= text(output).getUnclippedBoundsInRoot().top)
        val chatFrame = frame("$locale-expanded")
        try {
            val expandedSegments = measuredSegments(chatFrame, listOf(0, 820, 2_140, 2_600))
            assertEquals("Revealing the thought must not move the tool segments horizontally",
                collapsedSegments, expandedSegments.drop(1))
            val usage = screen.onNodeWithTag("turn-usage-button").assertIsDisplayed()
            usage.performClick()
            screen.onNodeWithTag("turn-usage-panel").assertIsDisplayed()
            val insideUsage = hasAnyAncestor(hasTestTag("turn-usage-panel"))
            val composition = screen.onNodeWithTag("usage-input-bar", useUnmergedTree = true).assertIsDisplayed()
            screen.onAllNodes(insideUsage and SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
                .assertCountEquals(0)
            screen.onNodeWithTag("usage-input-breakdown").assertTextEquals(resources.getString(R.string.turn_cached),
                "18.2%", "32", resources.getString(R.string.turn_uncached), "81.8%", "144")

            fun usageRow(label: Int, vararg values: String) {
                val row = screen.onNode(insideUsage and hasText(resources.getString(label))).assertIsDisplayed()
                values.forEach { value -> row.assert(hasText(value)) }
            }
            val window = resources.getString(R.string.context_used_of, "176", "1024")
            usageRow(R.string.turn_total, "224")
            usageRow(R.string.thread_context, resources.getString(R.string.context_used_share, window, "17.2%"))
            usageRow(R.string.turn_input, "176")
            usageRow(R.string.turn_cached, "32", "18.2%")
            usageRow(R.string.turn_uncached, "144", "81.8%")
            usageRow(R.string.turn_output, "48")
            usageRow(R.string.turn_reasoning, "8", "16.7%")
            usageRow(R.string.turn_usage_other_output, "40", "83.3%")
            usageRow(R.string.turn_elapsed, resources.getString(R.string.turn_millis, 750))
            usageRow(R.string.turn_tps, resources.getString(R.string.turn_tps_value, 64.0))
            usageRow(R.string.turn_first_response, resources.getString(R.string.thread_not_recorded))
            val popupFrame = frame("$locale-usage")
            try {
                // Sample the actual composited screen, including the distinct Popup window.
                val bounds = screen.runOnIdle {
                    val popup = WindowInspector.getGlobalWindowViews().last()
                    check(popup !== screen.activity.window.decorView)
                    val params = popup.layoutParams as WindowManager.LayoutParams
                    android.graphics.Rect(params.x, params.y, params.x + popup.width, params.y + popup.height)
                }
                assertTrue("Usage popup is on screen", bounds.intersect(0, 0, popupFrame.width, popupFrame.height))
                checkCacheBarPixels(composition, popupFrame, bounds)
                var changed = 0
                for (y in bounds.top until bounds.bottom step 4) {
                    for (x in bounds.left until bounds.right step 4) {
                        if (chatFrame.getPixel(x, y) != popupFrame.getPixel(x, y)) changed++
                    }
                }
                assertTrue("Usage popup must be painted over the chat", changed > bounds.width() * bounds.height() / 400)
            } finally { popupFrame.recycle() }
        } finally { chatFrame.recycle() }
    }

    private fun measuredSegments(frame: Bitmap, boundariesMs: List<Int>): List<IntRange> {
        val bars = screen.onAllNodesWithTag("step-duration-bar", useUnmergedTree = true)
        bars.assertCountEquals(boundariesMs.size - 1)
        val track = bars[0].fetchSemanticsNode().boundsInWindow
        return boundariesMs.zipWithNext().mapIndexed { index, (startMs, endMs) ->
            val box = bars[index].assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            assertEquals("Track start", track.left, box.left, 0f)
            assertEquals("Track end", track.right, box.right, 0f)
            val width = box.width.roundToInt()
            val height = box.height.roundToInt()
            assertEquals("Step track height", with(screen.density) { 8.dp.roundToPx() }, height)
            val left = box.left.roundToInt()
            val top = box.top.roundToInt()
            val start = width * (startMs / 2_600f)
            val end = width * (endMs / 2_600f)
            val fill = frame.getPixel(left + ((start + end) / 2).toInt(), top + height / 2)
            val trackX = if (startMs == 0) width - height else height
            val trackColor = frame.getPixel(left + trackX, top + height / 2)
            val background = frame.getPixel(left - 2, top + height / 2)
            assertNotEquals("The full comparison track remains visible", background, trackColor)
            assertTrue("Measured interval is brighter than its remaining track", Color.luminance(fill) > Color.luminance(trackColor))
            fun solidPixels(y: Int) = (0 until width).filter { frame.getPixel(left + it, top + y) == fill }
            val middle = solidPixels(height / 2)
            assertEquals("Measured interval start", start, middle.first().toFloat(), 1.5f)
            assertEquals("Measured interval end", end, middle.last() + 1f, 1.5f)
            assertEquals("A step has one contiguous interval", middle.last() - middle.first() + 1, middle.size)
            for (edge in listOf(0, height - 1)) {
                val cap = solidPixels(edge)
                assertTrue("The two ends curve back at the edge",
                    cap.first() > middle.first() + 1 && cap.last() < middle.last() - 1)
                assertEquals("Rounded track start", background, frame.getPixel(left, top + edge))
                assertEquals("Rounded track end", background, frame.getPixel(left + width - 1, top + edge))
            }
            (left + middle.first())..(left + middle.last())
        }
    }

    private fun checkCacheBarPixels(bar: SemanticsNodeInteraction, frame: Bitmap, popup: android.graphics.Rect) {
        val box = bar.fetchSemanticsNode().boundsInRoot
        val width = box.width.roundToInt()
        val height = box.height.roundToInt()
        val left = popup.left + box.left.roundToInt()
        val top = popup.top + box.top.roundToInt()
        fun pixel(x: Int, y: Int) = frame.getPixel(left + x, top + y)
        assertEquals(with(screen.density) { 8.dp.roundToPx() }, height)
        val gap = with(screen.density) { 2.dp.roundToPx() }
        val mid = height / 2
        val panel = pixel(-gap, mid)
        val hit = pixel(width / 12, mid)
        val miss = pixel(width / 2, mid)
        assertEquals("Cache hits use the blue legend color", 0xffacc8f9.toInt(), hit)
        assertNotEquals("Cache misses have their own fill", hit, miss)
        assertNotEquals("The miss segment is painted above the panel", panel, miss)

        val lastHit = (0 until width / 2).last { pixel(it, mid) == hit }
        val firstMiss = (0..width / 2).first { pixel(it, mid) == miss }
        val uncovered = (lastHit + 1 until firstMiss).count { pixel(it, mid) == panel }
        // Fractional endpoints can antialias one pixel of the exposed gap.
        assertTrue("Expected a ${gap}px panel-colored gap; found $uncovered", uncovered in gap - 1..gap)
        assertEquals("Two ends meet around the measured cache ratio",
            width * (32f / 176f), (lastHit + firstMiss) / 2f, 2f)
        for (y in listOf(0, height - 1)) {
            assertEquals("Hit cap curves back from the gap", panel, pixel(lastHit - 1, y))
            assertEquals("Miss cap curves back from the gap", panel, pixel(firstMiss + 1, y))
            assertEquals("Hit segment fills the full height", hit, pixel(width / 12, y))
            assertEquals("Miss segment fills the full height", miss, pixel(width / 2, y))
        }
    }

    private fun frame(name: String): Bitmap {
        screen.waitForIdle()
        val frame = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        System.getenv("HYDRION_CHAT_STEP_PREVIEW_DIR")?.let { directory ->
            val output = File(directory)
            check(output.isDirectory || output.mkdirs())
            File(output, "$name.png").outputStream().use { check(frame.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
        return frame
    }
}
