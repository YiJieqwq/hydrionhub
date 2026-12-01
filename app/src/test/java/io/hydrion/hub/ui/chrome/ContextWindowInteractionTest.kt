package io.hydrion.hub.ui.chrome

import android.animation.ValueAnimator
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import android.view.View
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.roundToIntRect
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.drawToBitmap
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import io.hydrion.hub.ui.openConversationInfo
import io.hydrion.hub.MainActivity
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.ProviderStore
import io.hydrion.hub.provider.externalModelId
import io.hydrion.hub.provider.deepSeekProvider
import io.hydrion.hub.ui.ChatPanelMotionMillis
import io.hydrion.hub.ui.messages.MessageStyleStore
import io.hydrion.hub.ui.messages.MessageTone
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import kotlin.math.abs
import kotlin.math.roundToInt

// Seed only Robolectric's private app directory before the normal Activity restores its workspace.
class ContextWindowFixture : Application() {
    override fun onCreate() {
        super.onCreate()
        val base = deepSeekProvider.models.first()
        val known = base.copy(profile = base.profile.copy(contextWindowTokens = 1000))
        val opaque = base.copy(id = "fixture-opaque", profile = base.profile.copy(externalId = "fixture-opaque"))
        val provider = deepSeekProvider.copy(models = listOf(known, opaque))
        ProviderStore(this).apply {
            saveDefaults(provider, "", mapOf(Mode.Chat to known.id))
            setPerChatModel(true)
        }
        fun chat(id: String, model: String, usage: TokenUsage?, times: List<RequestTimeline> = emptyList()): Conversation {
            val route = RemoteModel(provider.id, model)
            val q = Message(id = id + "-q", role = Role.User, text = "A fixture question")
            val a = Message(id = id + "-a", role = Role.Assistant, replyTo = q.id, text = "A fixture reply", remoteModel = route,
                parameters = mapOf("model" to provider.models.single { it.id == model }.externalModelId), usage = usage,
                requestTimeline = times)
            return Conversation(id = id, title = id, messages = listOf(q, a), modelRoutes = mapOf(Mode.Chat to route))
        }
        val sample = chat("Reading", known.id, TokenUsage(200, 50, 250, 90, 20))
        val over = chat("Over", known.id, TokenUsage(inputTokens = 1250, totalTokens = 1400))
        val unknown = chat("Unknown", opaque.id, TokenUsage(inputTokens = 27), listOf(
            RequestTimeline(1, 100, toolMs = listOf(210), endedMs = 250), RequestTimeline(2, 900, 1100)))
        val totalOnly = chat("Total only", known.id, TokenUsage(totalTokens = 999))
        val code = "word ".repeat(72)
        val rich = sample.messages.last().copy(id = "axis-a1", thought = "Reflect", text = "A reply",
            toolCalls = listOf(ReplyToolCall("read_file", ToolCallState.Completed, 0, slot = 4),
                ReplyToolCall("shell", ToolCallState.Completed, 0, slot = 6)),
            replySteps = listOf(ReplyStep.Thought(0, 0, 0, 7, 900), ReplyStep.Tool(4, 5), ReplyStep.Tool(6, 3)),
            requestTimeline = listOf(RequestTimeline(1, 100, toolMs = listOf(260), endedMs = 330), RequestTimeline(2, 900, 1100)))
        val q2 = Message(id = "axis-q2", role = Role.User, text = "Second sample")
        val legacy = Message(id = "axis-a2", role = Role.Assistant, text = "~~~text\n$code\n~~~", thought = "Legacy",
            replyTo = q2.id, toolCalls = listOf(ReplyToolCall("old", ToolCallState.Completed)))
        val axis = sample.copy(id = "axis-thread-long-0123456789-1234567890", title = "Axis fixture",
            updatedAt = 1_700_000_000_000L, messages = listOf(sample.messages.first(), rich, q2, legacy))
        val longThread = sample.copy(id = "long-thread", title = "Long fixture")
        val lost = sample.copy(id = "missing-binding", title = "Missing binding", environmentId = "00000000-0000-4000-8000-000000000001")
        val owner = LocalAssistant.Default.copy(chatModel = sample.modelRoutes?.get(Mode.Chat))
        HistoryFile(this).save(SavedWorkspace(history = listOf(sample, over, unknown, totalOnly, axis, lost, longThread),
            drafts = mapOf(sample.id to Draft(text = "Existing draft")), assistants = listOf(owner), lastThreads = mapOf(owner.id to sample.id)))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ContextWindowFixture::class, qualifiers = "en-rUS-w407dp-h915dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class)
class ContextWindowInteractionTest {
    // Keep the test recomposer on the same duration scale as Android's animator.
    @get:Rule val screen = createAndroidComposeRule<MainActivity>(effectContext = object : MotionDurationScale {
        override val scaleFactor get() = ValueAnimator.getDurationScale()
    })
    private fun tag(name: String) = screen.onNodeWithTag(name, useUnmergedTree = true)
    private fun part(type: ContextPart) = screen.onNodeWithTag("context-part-" + type.name)
    private fun chip() = tag("conversation-chip")
    private fun summaryScroll() = screen.onNode(hasScrollAction() and hasAnyAncestor(hasTestTag("context-window")), useUnmergedTree = true)

    private data class ScrollInk(val track: IntRange, val thumb: IntRange) {
        val visibleShare get() = (thumb.last - thumb.first + 1f) / (track.last - track.first + 1f)
    }

    /** Sample the painted edge against its adjacent empty padding, clear of text and the token bar. */
    private fun scrollbarInk(): ScrollInk? {
        val panel = tag("context-window").fetchSemanticsNode().boundsInWindow.roundToIntRect()
        val density = screen.density.density
        return screen.runOnIdle {
            val bitmap = screen.activity.window.decorView.drawToBitmap()
            try {
                val x = (panel.right - 5.5f * density).toInt()
                val background = (panel.right - 10.5f * density).toInt()
                val inset = (14f * density).roundToInt()
                val track = mutableListOf<Int>()
                val thumb = mutableListOf<Int>()
                for (y in panel.top + inset until panel.bottom - inset) {
                    val difference = abs(Color.red(bitmap.getPixel(x, y)) - Color.red(bitmap.getPixel(background, y)))
                    if (difference > 10) track += y
                    if (difference > 75) thumb += y
                }
                if (track.isEmpty()) null else {
                    assertTrue("Visible rail without a thumb", thumb.isNotEmpty())
                    ScrollInk(track.first()..track.last(), thumb.first()..thumb.last())
                }
            } finally {
                bitmap.recycle()
            }
        }
    }
    private fun awaitText(text: String) {
        try {
            screen.waitUntil(10000) {
                shadowOf(Looper.getMainLooper()).idle()
                screen.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (timeout: ComposeTimeoutException) {
            val state = screen.runOnIdle { model().state.value }
            throw AssertionError("Missing '$text', current=" + state.current.title + ", saved=" + state.history.map { it.title }, timeout)
        }
    }
    // Drive the Activity's real inset consumer. Robolectric supplies no physical keyboard.
    private fun keyboard(dp: Int) = screen.runOnUiThread {
        val density = screen.density.density
        val content = screen.activity.findViewById<View>(android.R.id.content)
        val frame = WindowInsetsCompat.Builder(ViewCompat.getRootWindowInsets(content) ?: WindowInsetsCompat.CONSUMED)
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, (dp * density).roundToInt()))
            .setVisible(WindowInsetsCompat.Type.ime(), dp > 0).build()
        ViewCompat.dispatchApplyWindowInsets(content, frame)
    }

    private fun tapChip() = chip().performTouchInput { click() }
    private fun back() = screen.runOnIdle { screen.activity.onBackPressedDispatcher.onBackPressed() }
    private fun model() = ViewModelProvider(screen.activity)[HubViewModel::class.java]
    private fun systemScale(scale: Float) = ReflectionHelpers.callStaticMethod<Any?>(ValueAnimator::class.java, "setDurationScale",
        ReflectionHelpers.ClassParameter.from(Float::class.javaPrimitiveType, scale))
    private fun openFixture(id: String) {
        val vm = screen.runOnIdle { model() }
        screen.waitUntil(10000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.workspaceLoad.value == WorkspaceLoad.Ready
        }
        screen.runOnIdle { vm.openConversation(id) }
        val title = vm.state.value.current.title
        screen.waitUntil(10000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.onAllNodes(hasText(title) and hasAnyAncestor(hasTestTag("conversation-chip")), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun opensFromTheChipAboveAFocusedDraftAndNavigatesToTheRealAssistantLimit() {
        openFixture("Reading")
        val field = screen.onNodeWithContentDescription("消息输入框")
        field.performClick().assertIsFocused().assertTextContains("Existing draft")
        val anchor = chip().fetchSemanticsNode().boundsInRoot
        tapChip()
        screen.onNodeWithText("200 / 1,000 · 20%").assertIsDisplayed()
        screen.onNodeWithTag("thread-created").assertTextContains("Not recorded")
        screen.onNodeWithTag("thread-active").assertTextContains("Last active")
        tag("thread-copy").assertHasClickAction()
        part(ContextPart.Unattributed).assertDoesNotExist()
        tag("context-usage-ring").assert(hasStateDescription("This request’s input · Server reported · 200 / 1000"))
        val panel = tag("context-window").fetchSemanticsNode().boundsInRoot
        assertTrue("anchor=$anchor panel=$panel", panel.top >= anchor.bottom && panel.left <= anchor.center.x && panel.right >= anchor.center.x)
        val density = screen.density.density
        assertEquals(12f * density, panel.left, 1f)
        assertEquals("v45 right edge on a 407 dp window", anchor.left + 288f * density, panel.right, 1f)
        tag("thread-copy").assertIsDisplayed()
        assertEquals(0f, summaryScroll().fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].maxValue(), 0f)
        tag("thread-copy").assertIsDisplayed()
        assertNull("Fully visible summary must have no painted scrollbar", scrollbarInk())
        println("Full summary: x=" + panel.left / density + ".." + panel.right / density + " dp, height=" + panel.height / density + " dp")
        assertEquals(anchor, chip().fetchSemanticsNode().boundsInRoot)
        val bar = tag("thread-context-bar").fetchSemanticsNode().boundsInRoot
        val bitmap = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
        fun ink(x: Float) = bitmap.getPixel((bar.left + bar.width * x).roundToInt(), bar.center.y.roundToInt())
        assertNotEquals(ink(.15f), ink(.30f))
        assertEquals(ink(.30f), ink(.90f))
        bitmap.recycle()
        field.assertIsFocused().performTextReplacement("Existing draft with edits")
        screen.onNodeWithText("200 / 1,000 · 20%").assertIsDisplayed()
        back()
        tag("context-window").assertDoesNotExist()
        field.assertIsFocused().assertTextContains("Existing draft with edits")
        tapChip()
        tag("thread-context").performScrollTo().performTouchInput { click() }
        screen.onNodeWithContentDescription("Limit chat context").assertIsDisplayed().assertIsOff().performClick()
        screen.onNode(hasSetTextAction() and hasText("64")).performTextReplacement("3")
        screen.onNodeWithText("Save").performClick()
        screen.runOnIdle {
            assertEquals(3, model().state.value.assistants.single().contextLimit)
            assertEquals("Existing draft with edits", model().state.value.draft.text)
        }
        tapChip()
        // An adjacent capsule takes the original outside press and retains access to rename.
        screen.onNodeWithContentDescription("更多会话操作").performTouchInput { click() }
        awaitText("Rename conversation")
        tag("context-window").assertDoesNotExist()
    }

    @Test @Config(sdk = [35], application = ContextWindowFixture::class, qualifiers = "en-rUS-w320dp-h640dp-mdpi")
    fun narrowSummaryLeavesTheLiveEditorReachableWithAndWithoutTheKeyboard() {
        openFixture("Reading")
        val field = screen.onNodeWithContentDescription("消息输入框")
        val density = screen.density.density
        fun bounds(id: String) = tag(id).fetchSemanticsNode().boundsInRoot
        fun openAndMeasure(label: String): Float {
            val editor = bounds("composer-capsule")
            val message = bounds("message-turn-Reading-a")
            val anchor = chip().fetchSemanticsNode().boundsInRoot
            tapChip()
            val panel = bounds("context-window")
            assertEquals(12f * density, panel.left, 1f)
            assertEquals("v45 right edge on a 320 dp window", 308f * density, panel.right, 1f)
            assertEquals(anchor.bottom + 4f * density, panel.top, 1f)
            assertTrue("panel=$panel editor=$editor", editor.top - panel.bottom >= 12f * density - 1f)
            assertEquals(editor, bounds("composer-capsule"))
            assertEquals(message, bounds("message-turn-Reading-a"))
            println("$label: summary " + panel.width / density + " x " + panel.height / density +
                " dp, gap " + (editor.top - panel.bottom) / density + " dp")
            return panel.height
        }
        keyboard(0)
        val closedEditorTop = bounds("composer-capsule").top
        val closedHeight = openAndMeasure("IME hidden")
        val parkedPanelLeft = bounds("context-window").left
        assertTrue("The folded editor is inset further", parkedPanelLeft < bounds("composer-capsule").left)
        field.performTouchInput { click() }
        tag("context-window").assertDoesNotExist()
        field.assertIsFocused().performTextReplacement("Keep editing this draft")
        val caret = TextRange(4)
        field.performTextInputSelection(caret)
        keyboard(345)
        assertTrue("IME inset must actually move the editor", bounds("composer-capsule").top < closedEditorTop - 180f * density)
        val openHeight = openAndMeasure("IME shown")
        assertEquals("Both opened summaries use the actual expanded composer edge", bounds("composer-capsule").left, parkedPanelLeft, 1f)
        assertTrue(openHeight < closedHeight)
        val range = summaryScroll().fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertEquals(0f, range.value(), 0f)
        val first = requireNotNull(scrollbarInk()) { "Scrollbar missing before first scroll" }
        assertEquals(first.track.first.toFloat(), first.thumb.first.toFloat(), 2f)
        assertEquals(openHeight / (openHeight + range.maxValue()), first.visibleShare, .025f)
        assertEquals(caret, field.assertIsFocused().fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        field.performTextInput("!")
        tag("context-window").assertIsDisplayed()
        field.assertTextContains("Keep! editing this draft")
        keyboard(366)
        val smaller = bounds("context-window")
        assertTrue(smaller.height < openHeight)
        assertTrue(smaller.bottom <= bounds("composer-capsule").top - 12f * density + 1f)
        val top = requireNotNull(scrollbarInk())
        assertTrue(top.visibleShare < first.visibleShare)
        val scroll = summaryScroll()
        scroll.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, range.maxValue() / 2) }
        val middle = requireNotNull(scrollbarInk())
        assertEquals(.5f, range.value() / range.maxValue(), .02f)
        assertEquals(top.track, middle.track)
        assertEquals((middle.track.first + middle.track.last) / 2f, (middle.thumb.first + middle.thumb.last) / 2f, 2f)
        assertEquals(top.visibleShare, middle.visibleShare, .025f)
        scroll.performTouchInput { swipeUp() }
        val bottom = requireNotNull(scrollbarInk())
        assertEquals(range.maxValue(), range.value(), 1f)
        assertEquals(bottom.track.last.toFloat(), bottom.thumb.last.toFloat(), 2f)
        tag("thread-copy").assertIsDisplayed()
        println("Painted scrollbar: first=" + first.thumb + ", resized=" + top.thumb +
            ", middle=" + middle.thumb + ", bottom=" + bottom.thumb + ", track=" + bottom.track)

        back()
        field.assertIsFocused().assertTextContains("Keep! editing this draft")
        screen.openConversationInfo()
        screen.onNodeWithText("Context preview").performScrollTo().performTouchInput { click() }
        tag("context-preview").assertIsDisplayed()
        back()
        screen.onNodeWithText("Context Management").performScrollTo().performTouchInput { click() }
        screen.onNodeWithContentDescription("Limit chat context").assertIsDisplayed()
        screen.runOnIdle { assertEquals("Keep! editing this draft", model().state.value.draft.text) }
    }

    @Test @Config(sdk = [35], application = ContextWindowFixture::class, qualifiers = "zh-rCN-w360dp-h720dp")
    fun unknownLimitAndOverageRemainDistinctWithReducedMotionAndRealHeaderNavigation() {
        val previousScale = ValueAnimator.getDurationScale()
        val style = MessageStyleStore.shared(screen.activity)
        val original = style.style.value
        try {
            systemScale(0f)
            openFixture("Over")
            screen.runOnIdle { style.update { it.copy(tone = MessageTone.Light) } }
            screen.mainClock.autoAdvance = false
            tapChip()
            screen.mainClock.advanceTimeBy(32)
            screen.onNodeWithText("1,250 / 1,000 · 125%").assertIsDisplayed()
            part(ContextPart.Free).assertDoesNotExist()
            val anchor = chip().fetchSemanticsNode().boundsInRoot
            assertTrue(tag("context-window").fetchSemanticsNode().boundsInRoot.top >= anchor.bottom)
            val bar = tag("thread-context-bar").fetchSemanticsNode().boundsInRoot
            val bitmap = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
            assertEquals(bitmap.getPixel((bar.left + bar.width * .1f).roundToInt(), bar.center.y.roundToInt()),
                bitmap.getPixel((bar.left + bar.width * .9f).roundToInt(), bar.center.y.roundToInt()))
            bitmap.recycle()
            tapChip()
            screen.mainClock.advanceTimeBy(32)
            tag("context-window").assertDoesNotExist()
            screen.mainClock.autoAdvance = true
            openFixture("Unknown")
            tapChip()
            screen.onNodeWithText("27 / 上限未知").assertIsDisplayed()
            screen.onNodeWithText("本轮请求输入 · 服务端实报").assertIsDisplayed()
            back()
            screen.openConversationInfo()
            part(ContextPart.Free).assertTextContains("未统计")
            part(ContextPart.Unattributed).assertTextContains("27")
            screen.onNodeWithText("用量明细").performScrollTo().performClick()
            screen.onNodeWithText("请求时间轴").performScrollTo().performClick()
            screen.onNodeWithText("第 1 次请求").assertExists()
            screen.onNodeWithText("工具调用 1").performScrollTo().assertTextContains("+110 ms")
            screen.onNodeWithText("第 2 次请求").assertExists()
            screen.onNodeWithText("回复首字（可见正文）").performScrollTo().assertTextContains("+200 ms")
            screen.onAllNodesWithText("请求结束").assertCountEquals(1)
            back()
            back()
            back()
            tag("context-window").assertDoesNotExist()
            openFixture("Total only")
            tapChip()
            screen.onNodeWithText("— / 1,000").assertIsDisplayed()
            screen.onNodeWithText("本轮请求输入 · 未统计").assertIsDisplayed()
            back()
            screen.openConversationInfo()
            awaitText("≈10")
            screen.onNodeWithTag("context-visible-history").assertTextContains("≈10")
            part(ContextPart.Free).assertTextContains("未统计")
            part(ContextPart.Unattributed).assertDoesNotExist()
            screen.onNodeWithText("用量明细").performScrollTo().performTouchInput { click() }
            screen.onNodeWithTag("usage-estimate").assertTextContains("无可比估算")
            screen.onNodeWithTag("usage-reported-input").assertTextContains("未回传")
            screen.onNodeWithTag("usage-reported-total").assertTextContains("999")
            screen.onNodeWithTag("usage-input-difference").assertDoesNotExist()
            screen.onNodeWithText("请求时间轴").performScrollTo().performTouchInput { click() }
            screen.onNodeWithText("这条回复没有已记录的请求时间点。").assertIsDisplayed()
            screen.onNodeWithText("发起请求").assertDoesNotExist()
            back()
            screen.onNodeWithTag("context-usage-details").assertExists()
            back()
            screen.onNodeWithText("— / 1,000").assertIsDisplayed()
        } finally {
            screen.mainClock.autoAdvance = true
            systemScale(previousScale)
            screen.runOnIdle { style.update { original } }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w407dp-h915dp-night")
    fun titleGlyphsStayVisibleOnEveryReturnFrameByTapAndBack() {
        openFixture("Reading")
        val field = screen.onNodeWithContentDescription("消息输入框")
        field.performClick()
        val draft = field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertTrue("Fixture needs a draft with an interior caret", draft.length > 4)
        val caret = TextRange(4)
        field.performTextInputSelection(caret)
        val title = screen.onNode(hasText("Reading") and hasAnyAncestor(hasTestTag("conversation-chip")),
            useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.roundToIntRect()
        // The node locates the title. Sample the composited window so an overlay hiding its
        // glyphs is visible to the assertion even when the text node is still present.
        fun titlePixels() = screen.runOnIdle {
            val bitmap = screen.activity.window.decorView.drawToBitmap()
            try {
                IntArray(title.width * title.height).also {
                    bitmap.getPixels(it, 0, title.width, title.left, title.top, title.width, title.height)
                }
            } finally {
                bitmap.recycle()
            }
        }
        val reference = titlePixels()
        val glyphs = reference.indices.filter { Color.luminance(reference[it]) > .8f }
        assertTrue("No title ink in the closed reference: ${glyphs.size} pixels", glyphs.size >= 20)

        val previousScale = ValueAnimator.getDurationScale()
        val scale = .5f
        val clock = screen.mainClock
        val countsByRoute = mutableMapOf<String, List<Int>>()
        try {
            systemScale(scale)
            clock.autoAdvance = false
            for ((route, close) in mapOf("title tap" to ::tapChip, "system back" to ::back)) {
                tapChip()
                clock.advanceTimeByFrame()
                screen.waitForIdle()
                clock.advanceTimeBy(ChatPanelMotionMillis.toLong())
                screen.onNodeWithText("200 / 1,000 · 20%").assertIsDisplayed()
                close()
                // Include the frames that dispatch the close and the first settled frames.
                val finish = clock.currentTime + (ChatPanelMotionMillis * scale).toLong() + 64
                val counts = mutableListOf<Int>()
                while (clock.currentTime < finish) {
                    clock.advanceTimeByFrame()
                    val pixels = titlePixels()
                    counts += glyphs.count { Color.luminance(pixels[it]) > .6f }
                }
                countsByRoute[route] = counts
                tag("context-window").assertDoesNotExist()
                field.assertIsFocused().assertTextContains(draft)
                assertEquals(caret, field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
            }
        } finally {
            clock.autoAdvance = true
            systemScale(previousScale)
        }
        assertTrue("Visible title pixels per frame (reference ${glyphs.size}): $countsByRoute",
            countsByRoute.values.all { frames -> frames.all { it >= glyphs.size * .95f } })
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-mdpi")
    fun longThreadAndWorkspaceNamesLeaveTheShortcutsReachableAndHandleAMissingBinding() {
        openFixture("long-thread")
        val vm = screen.runOnIdle { model() }
        val title = "这是用于核对两行标题的合成会话".repeat(6)
        val name = "长工作环境名称".repeat(7)
        val store = vm.environments
        val env = runBlocking {
            store.saveContainer(null, "Synthetic", null)
            store.createEnvironment(store.catalog().containers.single().id, name)
            store.catalog().environments.single()
        }
        screen.runOnIdle {
            vm.rename("long-thread", title)
            vm.viewModelScope.launch { vm.bindEnvironment("long-thread", env.id) }
        }
        awaitText(name)
        tapChip()
        val titleNode = screen.onNode(hasText(title) and hasAnyAncestor(hasTestTag("context-window")), useUnmergedTree = true)
        val titleBounds = titleNode.fetchSemanticsNode().boundsInRoot
        val editBounds = tag("thread-rename").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(titleBounds.right <= editBounds.left + 1)
        titleNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { get ->
            val result = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            assertTrue(get(result))
            assertEquals(2, result.single().lineCount)
        }
        screen.onNodeWithTag("thread-environment").assertTextContains(name).assertHasClickAction()
        tag("thread-context").performScrollTo().assertIsDisplayed()
        back()
        openFixture("missing-binding")
        tapChip()
        awaitText("环境不可用")
        screen.onNodeWithTag("thread-environment").assertTextContains("环境不可用")
        back()
        screen.openConversationInfo()
        screen.onNodeWithTag("panel-action:Files").performScrollTo().assertIsNotEnabled()
        screen.onNodeWithTag("panel-action:Path").assertIsNotEnabled()
    }

    @Test fun floatingActionsUseTheStoredThreadAndLeaveUnboundWorkspacesUnbound() {
        val id = "axis-thread-long-0123456789-1234567890"
        openFixture(id)
        val vm = screen.runOnIdle { model() }
        val before = vm.state.value.current
        tapChip()
        tag("thread-copy").performScrollTo().performClick()
        val clipboard = screen.activity.getSystemService(android.content.ClipboardManager::class.java)
        assertEquals(id, clipboard.primaryClip!!.getItemAt(0).text.toString())
        tag("thread-environment").performClick()
        screen.onNodeWithText(screen.activity.getString(io.hydrion.hub.R.string.settings_environments)).assertIsDisplayed()
        screen.onNodeWithContentDescription("Back").performClick()
        screen.onNode(isDialog()).assertDoesNotExist()
        assertEquals(before, vm.state.value.current)
        tapChip()
        tag("thread-rename").assertIsDisplayed()
        tag("thread-rename").performTouchInput { click() }
        screen.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement("Renamed fixture")
        screen.onNodeWithText("Save").performClick()
        screen.onNodeWithTag("conversation-chip").assertTextContains("Renamed fixture")
        assertEquals(id, vm.state.value.current.id)
    }

    @Test fun horizontalPagesKeepTheEditorAndPaintAnUnbrokenAxisAcrossTurns() {
        val id = "axis-thread-long-0123456789-1234567890"
        openFixture(id)
        val field = screen.onNodeWithContentDescription("消息输入框")
        val range = TextRange(3, 7)
        field.performClick().performTextReplacement("Keep this selection")
        field.performTextInputSelection(range)
        val closed = field.fetchSemanticsNode().boundsInRoot.top
        keyboard(160)
        val editor = field.fetchSemanticsNode().boundsInRoot
        assertTrue(editor.top < closed - 80f * screen.density.density)

        // Start with a horizontally scrollable code sample. Its gesture must never page away.
        val code = screen.onNode(hasText("word word", substring = true) and hasScrollAction(), useUnmergedTree = true)
        code.performScrollTo().performTouchInput { swipeLeft() }
        assertTrue(code.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange].value() > 0)
        tag("thread-info").assertDoesNotExist()
        val position = tag("message-turn-axis-a2").fetchSemanticsNode().boundsInRoot.top
        screen.openConversationInfo()
        tag("context-visible-history").assertExists()
        screen.onNodeWithText("Context Management").performScrollTo().assertIsDisplayed()
        tag("thread-info").performTouchInput { swipeLeft() }
        tag("thread-timeline").assertIsDisplayed()
        tag("timeline-turn-axis-a1").assertIsDisplayed()
        tag("timeline-turn-axis-a2").assertIsDisplayed()
        tag("timeline-event-axis-a1-4").assertDoesNotExist()
        val ordered = listOf("Deep thinking", "read_file", "shell", "Reply").mapIndexed { i, label ->
            val row = tag("timeline-event-axis-a1-" + i)
            screen.onNode(hasText(label) and hasAnyAncestor(hasTestTag("timeline-event-axis-a1-" + i)), useUnmergedTree = true)
                .assertIsDisplayed()
            row.fetchSemanticsNode().boundsInWindow
        }
        val last = tag("timeline-event-axis-a2-0").fetchSemanticsNode().boundsInWindow
        screen.onNodeWithText("Event order not recorded").assertIsDisplayed()
        val bitmap = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
        try {
            val x = (ordered.first().left + 8 * screen.density.density).roundToInt()
            val start = ordered.first().center.y.roundToInt()
            val end = last.center.y.roundToInt()
            val colors = setOf(0xFFBCA2EB.toInt(), 0xFF80C6A5.toInt(), 0xFFE7B66F.toInt(), 0xFF88C4E8.toInt(), 0xFF89909C.toInt())
            val painted = (start..end).map { y -> bitmap.getPixel(x, y) }
            val other = painted.withIndex().filter { it.value !in colors }
            assertTrue("Axis x=$x y=$start..$end, distinct=${painted.distinct().map(Integer::toHexString)} " +
                "unexpected y=${other.take(20).map { start + it.index }} of ${other.size}", other.isEmpty())
            assertEquals(colors, painted.toSet())
        } finally { bitmap.recycle() }
        back()
        tag("thread-info").assertIsDisplayed()
        back()
        field.assertIsFocused().assertTextContains("Keep this selection")
        assertEquals(range, field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        assertEquals(editor, field.fetchSemanticsNode().boundsInRoot)
        assertEquals(position, tag("message-turn-axis-a2").fetchSemanticsNode().boundsInRoot.top, 1f)
        tag("conversation-pages").performTouchInput { swipeRight() }
        tag("drawer-conversation-list").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "en-rUS-w320dp-h480dp-mdpi")
    fun narrowEnglishPagesHaveCenteredFloatingNavigation() =
        checkFloatingNavigation("Home", "Thread info", "Timeline")

    @Test @Config(qualifiers = "zh-rCN-w320dp-h480dp-mdpi")
    fun narrowChinesePagesHaveCenteredFloatingNavigation() =
        checkFloatingNavigation("主页", "线程信息", "时间轴")

    private fun checkFloatingNavigation(home: String, info: String, timeline: String) {
        val id = "axis-thread-long-0123456789-1234567890"
        openFixture(id)
        val editor = screen.onNodeWithContentDescription("消息输入框")
        editor.performClick().performTextReplacement("Header fixture")
        keyboard(120)
        screen.openConversationInfo()
        val header = hasAnyAncestor(hasTestTag("thread-page-header"))
        fun link(text: String) = screen.onNode(header and hasText(text) and hasClickAction())
        fun label(text: String) = screen.onNode(header and hasText(text), useUnmergedTree = true)
        fun checkHeader(title: String, previous: String, next: String?, firstItem: SemanticsNodeInteraction) {
            val frame = tag("thread-page-header").fetchSemanticsNode().boundsInWindow
            val page = tag("conversation-pages").fetchSemanticsNode().boundsInWindow
            val heading = label(title).fetchSemanticsNode().boundsInWindow
            val left = link(previous).fetchSemanticsNode().boundsInWindow
            val right = next?.let { link(it).fetchSemanticsNode().boundsInWindow }
            assertEquals(page.center.x, heading.center.x, 1f)
            assertTrue(left.right < heading.left && (right == null || heading.right < right.left))
            val minTarget = 48 * screen.density.density
            listOfNotNull(left, right).forEach { assertTrue(it.width >= minTarget && it.height >= minTarget) }
            screen.onAllNodes(header and hasClickAction()).assertCountEquals(if (next == null) 1 else 2)
            listOfNotNull(title, previous, next).forEach { text ->
                label(text).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read ->
                    val layouts = mutableListOf<TextLayoutResult>()
                    assertTrue(read(layouts))
                    val layout = layouts.single()
                    val lastLine = layout.lineCount - 1
                    assertFalse("$text was ellipsized", layout.isLineEllipsized(lastLine))
                    assertEquals(text.length, layout.getLineEnd(lastLine, visibleEnd = true))
                    assertTrue(layout.multiParagraph.height <= layout.size.height + 1f)
                }
            }
            assertTrue(firstItem.assertIsDisplayed().fetchSemanticsNode().boundsInWindow.top >= frame.bottom)
            val bitmap = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
            try {
                val base = bitmap.getPixel(frame.center.x.toInt(), frame.top.toInt() + 1)
                fun at(x: Float) = bitmap.getPixel(x.toInt(), left.center.y.toInt())
                assertEquals(base, at((left.right + heading.left) / 2))
                assertEquals(base, at((heading.right + (right?.left ?: frame.right)) / 2))
                assertEquals(0xFF303030.toInt(), bitmap.getPixel(left.center.x.toInt(), left.top.toInt() + 6))
                val betweenPills = left.right.toInt() + 1 until (right?.left ?: frame.right).toInt()
                val glyphs = betweenPills.filter { x ->
                    (heading.top.toInt() until heading.bottom.toInt()).any { y ->
                        abs(Color.red(bitmap.getPixel(x, y)) - Color.red(base)) > 90
                    }
                }
                assertTrue("No painted heading for $title", glyphs.isNotEmpty())
                val inkCenter = (glyphs.first() + glyphs.last() + 1) / 2f
                assertEquals("$title painted center", page.center.x, inkCenter, 2f)
                println("$title viewport=${page.width}, ink center=$inkCenter, left gap=${heading.left - left.right}, " +
                    "right gap=${right?.let { it.left - heading.right }}")
            } finally { bitmap.recycle() }
        }
        fun scrollWithoutMovingHeader(scroll: SemanticsNodeInteraction) {
            val before = tag("thread-page-header").fetchSemanticsNode().boundsInWindow
            scroll.performTouchInput { swipeUp() }
            assertTrue(scroll.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value() > 0f)
            assertEquals(before, tag("thread-page-header").fetchSemanticsNode().boundsInWindow)
        }
        val context = screen.activity.getString(io.hydrion.hub.R.string.context_window)
        checkHeader(info, home, timeline,
            screen.onNode(hasText(context) and hasAnyAncestor(hasTestTag("thread-info")), useUnmergedTree = true))
        scrollWithoutMovingHeader(screen.onNode(hasScrollAction() and hasAnyAncestor(hasTestTag("thread-info")),
            useUnmergedTree = true))
        link(timeline).performTouchInput { click() }
        checkHeader(timeline, info, null, tag("timeline-turn-axis-a1"))
        scrollWithoutMovingHeader(tag("thread-timeline-list"))
        link(info).performTouchInput { click() }
        link(home).performTouchInput { click() }
        editor.assertIsFocused().assertTextContains("Header fixture")
        assertEquals(id, screen.runOnIdle { model().state.value.current.id })
    }

    @Test fun panelTravelsDownFromThePillAndReturnsThroughAnIntermediateFrame() {
        openFixture("Reading")
        val previousScale = ValueAnimator.getDurationScale()
        val clock = screen.mainClock
        fun frame() = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
        fun startTransition() {
            // The header lives in a subcomposed Scaffold. Deliver its Android layout pass
            // before advancing the Compose clock to the frame we want to measure.
            clock.advanceTimeByFrame()
            screen.waitForIdle()
        }
        try {
            systemScale(1f)
            val anchor = chip().fetchSemanticsNode().boundsInRoot
            val center = anchor.center.x.roundToInt()
            val band = (anchor.right.roundToInt() + 2)..(anchor.right.roundToInt() + 10)
            val before = frame()
            clock.autoAdvance = false
            tapChip()
            startTransition()
            clock.advanceTimeBy(128)
            val opening = frame()
            clock.advanceTimeBy(450)
            val expanded = tag("context-window").fetchSemanticsNode().boundsInRoot.top.roundToInt()
            val surface = frame().getPixel(center, expanded + 2)
            // Closing removes the accessibility pane and leaves the pill unobstructed.
            // Track the painted shell just outside the pill where it still crosses the header.
            fun shellTop(bitmap: Bitmap): Int? = (anchor.top.roundToInt()..expanded + 4).firstOrNull { y ->
                band.count { x -> bitmap.getPixel(x, y) == surface } >= 7
            }
            assertNull("unopened surface", shellTop(before))
            assertTrue("expanded=$expanded anchor=$anchor", expanded >= anchor.bottom)
            val openingTop = shellTop(opening)
            assertTrue("opening=$openingTop expanded=$expanded", openingTop != null && openingTop > anchor.top && openingTop < expanded)
            back()
            startTransition()
            clock.advanceTimeBy(144)
            val closing = shellTop(frame())
            assertTrue("anchor=$anchor closing=$closing expanded=$expanded", closing != null && closing > anchor.top && closing < expanded)
            clock.advanceTimeBy(450)
            tag("context-window").assertDoesNotExist()
            assertNull("returned to the title pill", shellTop(frame()))
        } finally {
            clock.autoAdvance = true
            systemScale(previousScale)
        }
    }
}
