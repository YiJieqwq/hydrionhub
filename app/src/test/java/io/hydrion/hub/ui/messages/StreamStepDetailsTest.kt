package io.hydrion.hub.ui.messages

import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.ui.test.*
import androidx.core.view.drawToBitmap
import androidx.test.platform.app.InstrumentationRegistry
import io.hydrion.hub.R
import io.hydrion.hub.model.Generation
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.ResponsesEventAccumulator
import io.hydrion.hub.model.Role
import io.hydrion.hub.model.ToolCallState
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.timeline.PlainChatFixture
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h915dp-night-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StreamStepDetailsTest : PlainChatFixture() {
    private val frames = Channel<JSONObject>(Channel.UNLIMITED)
    private lateinit var vm: HubViewModel

    @After fun closeSession() {
        screen.runOnUiThread { owner.viewModelStore.clear() }
        frames.cancel()
    }

    private fun startChat() {
        vm = attach(isolatedApp(), null) { protocol, _, request ->
            check(protocol == ChatProtocol.ResponsesHttp)
            flow {
                val reducer = ResponsesEventAccumulator(request)
                emit(reducer.message)
                for (event in frames) {
                    if (reducer.accept(event, event.getString("type")).deliver { emit(it) }) break
                }
            }
        }
        val model = ProviderModel("fixture-model", "Fixture text")
        screen.runOnIdle {
            vm.providers.save(Provider("fixture-provider", Mode.Chat, "Local fixture", ChatProtocol.ResponsesHttp.label,
                "https://fixture.invalid/v1", listOf(model)), "unit-test-only", model.id)
        }
        screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement("Check the plant beds")
        screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
    }

    private fun sendFrame(type: String, slot: Int, key: String, value: Any) {
        frames.trySend(JSONObject().put("type", type).put("output_index", slot).put(key, value)).getOrThrow()
    }

    private fun tool(slot: Int, bed: String, output: String? = null, complete: Boolean = false) {
        val item = JSONObject().put("type", "mcp_call").put("id", "probe-$slot").put("name", "soil_probe")
            .put("arguments", JSONObject().put("bed", bed).toString()).put("status", if (complete) "completed" else "in_progress")
        if (output != null) item.put("output", output)
        sendFrame(if (complete) "response.output_item.done" else "response.output_item.added", slot, "item", item)
    }

    private fun awaitReply(matches: (Message) -> Boolean) {
        screen.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.state.value.current.messages.lastOrNull()?.let { it.role == Role.Assistant && matches(it) } == true
        }
    }

    private fun detail(key: String) = screen.onNodeWithTag("step-inline-detail:$key", useUnmergedTree = true)
    private fun field(key: String, value: String) = screen.onNode(hasText(value, substring = true) and
        hasAnyAncestor(hasTestTag("step-inline-detail:$key")), useUnmergedTree = true)
    private fun toggleTool(slot: Int) = screen.onNodeWithTag("step-inline-toggle:tool:$slot").performScrollTo().performClick()

    private fun savePreview(name: String) {
        val directory = System.getenv("HYDRION_CHAT_STEP_PREVIEW_DIR")?.let(::File) ?: return
        check(directory.isDirectory || directory.mkdirs())
        screen.waitForIdle()
        val image = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        try {
            File(directory, "live-$name.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            image.recycle()
        }
    }

    @Test fun liveThoughtAndParallelToolStepsDiscloseOnlyTheCurrentRecordAndKeepManualAccess() {
        startChat()
        sendFrame("response.output_item.added", 0, "item", JSONObject().put("type", "reasoning").put("id", "plan"))
        sendFrame("response.reasoning_summary_text.delta", 0, "delta", "Check")
        awaitReply { it.thought == "Check" }
        field("thought:0", "Check").assertIsDisplayed()
        sendFrame("response.reasoning_summary_text.delta", 0, "delta", " each bed.")
        awaitReply { it.thought == "Check each bed." }
        field("thought:0", "Check each bed.").assertIsDisplayed()
        savePreview("01-thought")

        tool(1, "north-bed")
        awaitReply { it.toolCalls.singleOrNull()?.state == ToolCallState.Running }
        detail("thought:0").assertDoesNotExist()
        field("tool:1", "north-bed").assertIsDisplayed()
        tool(1, "north-bed", "North sample available")
        awaitReply { it.toolCalls.singleOrNull()?.result == "North sample available" }
        field("tool:1", "North sample available").assertIsDisplayed()
        savePreview("02-tool-result")

        tool(2, "south-bed")
        awaitReply { it.toolCalls.size == 2 && it.toolCalls.all { call -> call.state == ToolCallState.Running } }
        detail("tool:1").assertDoesNotExist()
        field("tool:2", "south-bed").assertIsDisplayed()
        field("tool:2", "North sample available").assertDoesNotExist()
        tool(1, "north-bed", "North sample confirmed", complete = true)
        awaitReply { it.toolCalls.map { call -> call.state } == listOf(ToolCallState.Completed, ToolCallState.Running) }
        detail("tool:1").assertDoesNotExist()
        field("tool:2", "south-bed").assertIsDisplayed()
        tool(2, "south-bed", "South sample confirmed", complete = true)
        awaitReply { it.toolCalls.last().result == "South sample confirmed" }
        field("tool:2", "South sample confirmed").assertIsDisplayed()
        sendFrame("response.output_text.delta", 3, "delta", "Compared both beds.")
        awaitReply { it.text == "Compared both beds." }
        detail("tool:2").assertDoesNotExist()
        sendFrame("response.completed", 3, "response", JSONObject().put("status", "completed"))
        awaitReply { it.status == Generation.Completed }
        screen.onNodeWithText("Compared both beds.").assertIsDisplayed()
        savePreview("03-completed")

        toggleTool(1)
        field("tool:1", "North sample confirmed").assertIsDisplayed()
        field("tool:1", "north-bed").assertIsDisplayed()
        detail("tool:2").assertDoesNotExist()
        toggleTool(1)
        detail("tool:1").assertDoesNotExist()
        screen.onAllNodes(hasText("soil_probe") and hasClickAction())[0].performScrollTo().performClick()
        screen.onNode(hasAnyAncestor(hasTestTag("turn-action-sheet")) and hasText("North sample confirmed"),
            useUnmergedTree = true).assertIsDisplayed()
        screen.onNodeWithContentDescription(screen.activity.getString(R.string.turn_close_details)).performClick()
        screen.onNodeWithTag("steps-fold-control").performScrollTo().performClick()
        screen.onNode(hasText(screen.activity.getString(R.string.turn_thinking)) and hasClickAction()).performScrollTo().performClick()
        field("thought:0", "Check each bed.").assertIsDisplayed()
        screen.onNode(hasTestTag("step-detail-divider") and hasAnyAncestor(hasTestTag("step-inline-detail:thought:0")),
            useUnmergedTree = true).assertIsDisplayed()

        // This expanded step is followed by two tool rows. Its header connector must not run through its detail.
        val bounds = detail("thought:0").performScrollTo().fetchSemanticsNode().boundsInWindow
        val pixels = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
        val density = screen.activity.resources.displayMetrics.density
        val axisX = (bounds.left + 12 * density).roundToInt()
        val gutterX = (bounds.left + 6 * density).roundToInt()
        for (y in (bounds.top + bounds.height / 4).roundToInt() until (bounds.bottom - bounds.height / 4).roundToInt()) {
            for (x in axisX - 1..axisX + 1) assertEquals("Detail gutter ($x, $y)", pixels.getPixel(gutterX, y), pixels.getPixel(x, y))
        }
        pixels.recycle()
    }

    @Test fun stoppingAReplyClosesLiveDetailsWhileRetainingRecordedArguments() = checkInterruptedDetails(Generation.Stopped)
    @Test fun aWireErrorClosesLiveDetailsWithoutInventingToolSuccess() = checkInterruptedDetails(Generation.Error)

    private fun checkInterruptedDetails(expected: Generation) {
        startChat()
        tool(0, "west-bed")
        awaitReply { it.toolCalls.singleOrNull()?.state == ToolCallState.Running }
        field("tool:0", "west-bed").assertIsDisplayed()
        if (expected == Generation.Stopped) screen.onNodeWithContentDescription("停止生成").assertIsEnabled().performClick()
        else sendFrame("response.failed", 0, "response", JSONObject().put("error", JSONObject().put("message", "Synthetic fixture failure")))
        awaitReply { it.status == expected }
        detail("tool:0").assertDoesNotExist()
        val saved = vm.state.value.current.messages.last().toolCalls.single()
        assertNull(saved.result)
        assertFalse(saved.state == ToolCallState.Completed)
        toggleTool(0)
        field("tool:0", "west-bed").assertIsDisplayed()
    }
}
