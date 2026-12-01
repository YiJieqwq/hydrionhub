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
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.roundToIntRect
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.drawToBitmap
import androidx.lifecycle.ViewModelProvider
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
        val owner = LocalAssistant.Default.copy(chatModel = sample.modelRoutes?.get(Mode.Chat))
        HistoryFile(this).save(SavedWorkspace(history = listOf(sample, over, unknown, totalOnly),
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
        awaitText(id)
    }

    @Test fun opensFromTheChipAboveAFocusedDraftAndNavigatesToTheRealAssistantLimit() {
        openFixture("Reading")
        val field = screen.onNodeWithContentDescription("消息输入框")
        field.performClick().assertIsFocused().assertTextContains("Existing draft")
        val anchor = chip().fetchSemanticsNode().boundsInRoot
        tapChip()
        screen.onNodeWithText("200 / 1,000 (20%)").assertIsDisplayed()
        part(ContextPart.Unattributed).assertTextContains("200").assertTextContains("20%")
        part(ContextPart.Messages).assertTextContains("Not measured")
        part(ContextPart.Free).assertTextContains("800").assertTextContains("80%")
        screen.onNodeWithTag("context-model-limit").assertTextContains("1,000")
        awaitText("≈10")
        screen.onNodeWithTag("context-visible-history").assertTextContains("≈10")
        tag("context-usage-ring").assert(hasStateDescription("This request’s input · Server reported · 200 / 1000"))
        val panel = tag("context-window").fetchSemanticsNode().boundsInRoot
        assertTrue("anchor=$anchor panel=$panel", panel.top >= anchor.bottom && panel.left <= anchor.center.x && panel.right >= anchor.center.x)
        val density = screen.density.density
        assertEquals(12f * density, panel.left, 1f)
        assertEquals("v45 right edge on a 407 dp window", anchor.left + 288f * density, panel.right, 1f)
        assertTrue("Enough room to show more than the previous cap", panel.height > 384f * density)
        assertEquals(0f, summaryScroll().fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].maxValue(), 0f)
        screen.onNodeWithText("Context Management").assertIsDisplayed()
        assertNull("Fully visible summary must have no painted scrollbar", scrollbarInk())
        println("Full summary: x=" + panel.left / density + ".." + panel.right / density + " dp, height=" + panel.height / density + " dp")
        assertEquals(anchor, chip().fetchSemanticsNode().boundsInRoot)
        val bar = tag("context-segments").fetchSemanticsNode().boundsInRoot
        val bitmap = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
        fun ink(x: Float) = bitmap.getPixel((bar.left + bar.width * x).roundToInt(), bar.center.y.roundToInt())
        assertEquals(0xFFA79AD1.toInt(), ink(.15f))
        assertEquals(0xFF383838.toInt(), ink(.30f))
        field.assertIsFocused().performTextReplacement("Existing draft with edits")
        screen.onNodeWithText("200 / 1,000 (20%)").assertIsDisplayed()
        back()
        tag("context-window").assertDoesNotExist()
        field.assertIsFocused().assertTextContains("Existing draft with edits")
        tapChip()
        screen.onNodeWithText("Context Management").performScrollTo().performTouchInput { click() }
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
        // Drive the Activity's real inset consumer. Robolectric supplies no physical keyboard.
        fun keyboard(dp: Int) = screen.runOnUiThread {
            val content = screen.activity.findViewById<View>(android.R.id.content)
            val frame = WindowInsetsCompat.Builder(ViewCompat.getRootWindowInsets(content) ?: WindowInsetsCompat.CONSUMED)
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, (dp * density).roundToInt()))
                .setVisible(WindowInsetsCompat.Type.ime(), dp > 0).build()
            ViewCompat.dispatchApplyWindowInsets(content, frame)
        }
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
        keyboard(260)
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
        keyboard(284)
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
        screen.onNodeWithText("Context Management").assertIsDisplayed()
        println("Painted scrollbar: first=" + first.thumb + ", resized=" + top.thumb +
            ", middle=" + middle.thumb + ", bottom=" + bottom.thumb + ", track=" + bottom.track)

        val preview = screen.onNodeWithText("Context preview")
        preview.performScrollTo().assertIsDisplayed().performTouchInput { click() }
        tag("context-preview").assertIsDisplayed()
        assertEquals("The preview keeps its previous reading width", 296f * density, bounds("context-window").width, 1f)
        back()
        field.assertIsFocused().assertTextContains("Keep! editing this draft")
        screen.onNodeWithText("Context Management").performScrollTo().assertIsDisplayed().performTouchInput { click() }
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
            screen.onNodeWithText("1,250 / 1,000（125%）").assertIsDisplayed()
            part(ContextPart.Free).assertTextContains("0").assertTextContains("0%")
            val anchor = chip().fetchSemanticsNode().boundsInRoot
            assertTrue(tag("context-window").fetchSemanticsNode().boundsInRoot.top >= anchor.bottom)
            val bar = tag("context-segments").fetchSemanticsNode().boundsInRoot
            val pixel = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap().getPixel(bar.center.x.roundToInt(), bar.center.y.roundToInt()) }
            assertEquals(0xFF736498.toInt(), pixel)
            tapChip()
            screen.mainClock.advanceTimeBy(32)
            tag("context-window").assertDoesNotExist()
            screen.mainClock.autoAdvance = true
            openFixture("Unknown")
            tapChip()
            screen.onNodeWithText("27 / 上限未知").assertIsDisplayed()
            screen.onNodeWithText("本轮请求输入 · 服务端实报").assertIsDisplayed()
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
                screen.onNodeWithText("200 / 1,000 (20%)").assertIsDisplayed()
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
