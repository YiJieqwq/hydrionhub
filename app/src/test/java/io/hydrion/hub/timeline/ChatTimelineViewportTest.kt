package io.hydrion.hub.timeline

import android.graphics.Bitmap
import android.os.Looper
import android.view.View
import android.view.WindowInsetsAnimation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.drawToBitmap
import io.hydrion.hub.R
import io.hydrion.hub.model.*
import io.hydrion.hub.ui.openConversationTimeline
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.roundToInt
import kotlin.math.abs

@OptIn(ExperimentalTestApi::class)
@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h851dp-night-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChatTimelineViewportTest : PlainChatFixture() {
    private var hideRequests = 0
    private var showRequests = 0

    @Composable override fun AppContent() {
        val platform = LocalSoftwareKeyboardController.current
        val observed = remember(platform) {
            object : SoftwareKeyboardController {
                override fun show() { showRequests++; platform?.show() }
                override fun hide() { hideRequests++; platform?.hide() }
            }
        }
        CompositionLocalProvider(LocalSoftwareKeyboardController provides observed) { super.AppContent() }
    }

    private val tagDraft = hasSetTextAction() and hasContentDescription("消息输入框")
    private fun tag(id: String) = screen.onNodeWithTag(id, true)
    private fun rect(id: String) = tag(id).fetchSemanticsNode().boundsInRoot
    private fun back() = screen.runOnUiThread { screen.activity.onBackPressedDispatcher.onBackPressed() }

    private val content get() = screen.activity.findViewById<View>(android.R.id.content)

    private fun insets(height: Int): WindowInsetsCompat {
        val type = WindowInsetsCompat.Type.ime()
        return WindowInsetsCompat.Builder(ViewCompat.getRootWindowInsets(content) ?: WindowInsetsCompat.CONSUMED)
            .setInsets(type, Insets.of(0, 0, 0, height)).setVisible(type, height > 0).build()
    }

    private fun ime(height: Int) = screen.runOnUiThread { ViewCompat.dispatchApplyWindowInsets(content, insets(height)) }

    private fun closingAnimation(from: Int): WindowInsetsAnimation = screen.runOnUiThread {
        val animation = WindowInsetsAnimation(WindowInsetsCompat.Type.ime(), null, 200)
        content.dispatchWindowInsetsAnimationPrepare(animation)
        ViewCompat.dispatchApplyWindowInsets(content, insets(0))
        content.dispatchWindowInsetsAnimationStart(animation, WindowInsetsAnimation.Bounds(
            android.graphics.Insets.NONE, android.graphics.Insets.of(0, 0, 0, from)))
        animation
    }

    private fun open(draft: String = "Original unsent draft"): List<Message> {
        val app = isolatedApp()
        val store = ThreadChatStore(AppRestoreStore.current(app).threads(app.filesDir))
        val messages = buildList {
            repeat(54) { n ->
                val user = Message(role = Role.User, text = "Observation $n")
                add(user)
                add(Message(role = Role.Assistant, text = "An extended response for paragraph $n. ".repeat(45), replyTo = user.id))
            }
        }
        val chat = Conversation(title = "Viewport", messages = messages)
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat),
            drafts = mapOf(chat.id to Draft(text = draft))))))
        for ((user, reply) in messages.chunked(2)) runBlocking {
            val dispatch = ChatDispatch(store, chat.id, reply) { true }
            dispatch.inputs = listOf(user)
            dispatch.beforeWrite(local = true)
            dispatch.finish(Outcome.COMPLETED)
        }
        val vm = attach(app, null, ResponsesTransport { error("Navigation opened a transport") })
        screen.runOnIdle { vm.openConversation(chat.id) }
        return messages
    }

    @After fun close() = screen.runOnUiThread { owner.viewModelStore.clear() }

    private fun rail() {
        screen.waitUntil(12_000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.onAllNodesWithTag("timeline-rail", true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun swipingWithAnOpenKeyboardTransfersFocusAndRestoresTheDraftAndEditorDock() {
        open()
        val draft = screen.onNode(tagDraft)
        val originalDock = rect("composer-capsule")
        val originalViewport = rect("message-timeline")
        draft.performClick()
        ime(260)
        draft.performTextInputSelection(TextRange(2, 8))
        assertEquals(TextRange(2, 8), draft.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        val before = rect("composer-capsule")
        val hidesBeforeSwipe = hideRequests
        screen.openConversationTimeline()
        rail()
        val search = tag("page-search-editor")
        val timelineHint = screen.activity.getString(R.string.timeline_search_hint)
        val hintLayouts = mutableListOf<TextLayoutResult>()
        screen.onNodeWithText(timelineHint, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(hintLayouts) }
        assertEquals("Timeline keeps its search placeholder ink", 0xFFAFAFAF.toInt(), hintLayouts.single().layoutInput.style.color.toArgb())
        search.assertIsFocused().performTextReplacement("Observation")
        val selectedMatch = screen.onNode(SemanticsMatcher("Highlighted Timeline search result") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("page-match:") == true
        }, true).fetchSemanticsNode().config[SemanticsProperties.TestTag]
        assertTrue(rect("composer-capsule").bottom <= before.bottom + 1)
        tag("header-previous-page").performClick()
        draft.assertIsFocused().assertTextContains("Original unsent draft")
        assertEquals(TextRange(2, 8), draft.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        assertEquals(before, rect("composer-capsule"))
        assertEquals("Page handoff hid the open IME", hidesBeforeSwipe, hideRequests)

        screen.openConversationTimeline()
        rail()
        search.assertIsFocused().assertTextContains("Observation")
        tag(selectedMatch).assertIsDisplayed()
        back()
        ime(144)
        ime(0)
        search.assertIsNotFocused().assertTextContains("Observation")
        val showsAfterDismiss = showRequests
        val page = tag("conversation-pages")
        page.performTouchInput {
            down(percentOffset(.18f, .31f))
            moveTo(percentOffset(.52f, .31f), 300)
        }
        val timeline = rect("thread-timeline-list")
        val chat = rect("message-timeline")
        assertTrue("Expected both pages to be visible: $chat $timeline", chat.width > 0 && timeline.width > 0)
        assertEquals(chat.right, timeline.left, 1f)
        assertEquals(originalViewport.bottom, chat.bottom, 1f)
        assertEquals(chat.bottom, timeline.bottom, 1f)
        val pageBounds = rect("conversation-pages")
        val position = 1f - (rect("thread-timeline").left - pageBounds.left) / pageBounds.width
        checkRim((position * 2f - 1f).coerceIn(0f, 1f))
        page.performTouchInput { moveTo(percentOffset(.91f, .31f), 200); up() }
        draft.assertIsNotFocused()
        assertEquals(originalDock, rect("composer-capsule"))
        assertEquals("Returning home reopened the IME", showsAfterDismiss, showRequests)
        screen.openConversationTimeline()
        search.assertIsNotFocused().assertTextContains("Observation")
        tag("header-previous-page").performClick()
        draft.assertIsNotFocused()
        assertEquals(originalDock, rect("composer-capsule"))
    }

    @Test fun measuredImeMovesTheListRailAndSearchOnceAndReleasesTheHomeDock() {
        open()
        val home = rect("composer-capsule")
        screen.openConversationTimeline()
        rail()
        val search = tag("page-search-editor")
        search.performClick()
        val parked = rect("composer-capsule")
        val list = rect("thread-timeline-list")
        var closing: WindowInsetsAnimation? = null
        var paintedBehindSearch = false
        for (inset in listOf(96, 260, 144)) {
            if (inset == 144) {
                closing = closingAnimation(260)
                screen.runOnUiThread {
                    content.dispatchWindowInsetsAnimationProgress(requireNotNull(insets(inset).toWindowInsets()),
                        listOf(requireNotNull(closing)))
                }
            } else ime(inset)
            val bar = rect("composer-capsule")
            val rows = rect("thread-timeline-list")
            val axis = rect("timeline-rail")
            val lag = if (inset == 144) ((260 - inset) * inset / 260f * .28f).toInt() else 0
            assertEquals(list.bottom - inset, rows.bottom, 1f)
            assertEquals(bar.top - lag, axis.bottom, 1f)
            assertEquals(list.top, rows.top, 1f)
            // The capsule narrows into its dock as the keyboard closes. With no navigation inset
            // its bottom clearance follows the same interpolation as its horizontal inset (within 1 px).
            assertEquals(list.bottom - inset - bar.left, bar.bottom, 1f)
            if (checkRim()) paintedBehindSearch = true
        }
        assertTrue("Timeline content should be visible through the fade above the search capsule", paintedBehindSearch)
        screen.runOnUiThread { content.dispatchWindowInsetsAnimationEnd(requireNotNull(closing)) }
        search.assertIsNotFocused()
        assertEquals(parked, rect("composer-capsule"))
        checkRim()
        back()
        screen.onNode(tagDraft).assertIsNotFocused()
        assertEquals(home, rect("composer-capsule"))
    }

    private fun frame(name: String) {
        val dir = System.getenv("HYDRION_NAV_PREVIEW_DIR") ?: return
        screen.runOnIdle {
            val bitmap = screen.activity.window.decorView.drawToBitmap()
            try {
                File(dir, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { bitmap.recycle() }
        }
    }

    @Test fun heldSwipeReversesAcrossHalfAndFortyPercentReleaseStillTurnsThePage() {
        open()
        val clock = screen.mainClock
        val root = screen.onRoot()
        val width = rect("conversation-pages").width
        val left = rect("header-drawer-capsule")
        val title = rect("conversation-chip")
        val right = rect("header-actions-capsule")
        val dock = rect("composer-capsule")
        frame("parked-00")
        val y = rect("conversation-pages").height * .32f
        val start = width * .96f
        var x = start
        fun position() = 1f - rect("thread-timeline").left / width
        fun move(target: Float) {
            x -= (target - position()) * width
            root.performTouchInput { moveTo(Offset(x, y), 180) }
            clock.advanceTimeBy(32)
            assertEquals("actual page at $target", target, position(), .009f)
        }
        fun checkChrome(p: Float) {
            val f = (2f * p - 1f).coerceIn(0f, 1f)
            val l = rect("header-drawer-capsule")
            val r = rect("header-actions-capsule")
            val h = rect("composer-capsule")
            assertEquals(left.left, l.left, 0f)
            assertEquals(left.width + 12f * f, l.width, 1f)
            assertEquals(right.right, r.right, 0f)
            assertEquals(right.width - 57f * f, r.width, 1f)
            assertEquals(title.left + 12f * f, rect("conversation-chip").left, 1f)
            assertEquals(dock.width, h.width, 0f)
            assertEquals(dock.bottom, h.bottom, 0f)
            assertEquals(dock.height + (48f - dock.height) * f, h.height, 1f)
        }
        fun checkLocked() {
            // Merged semantics expose the same available actions as the accessibility tree.
            for (id in listOf("conversation-chip", "composer-capsule", "message-timeline", "thread-timeline-list")) {
                screen.onNodeWithTag(id).assertDoesNotExist()
            }
        }
        clock.autoAdvance = false
        try {
            root.performTouchInput {
                down(Offset(start, y))
                x -= 42f
                moveTo(Offset(x, y), 150)
            }
            clock.advanceTimeBy(32)
            for ((n, target) in listOf(.49f, .55f, .45f, .84f, .94f, .40f).withIndex()) {
                move(target)
                checkChrome(position())
                checkLocked()
                if (n == 0) screen.waitUntil(8_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    clock.advanceTimeByFrame()
                    screen.onAllNodesWithTag("timeline-rail", true).fetchSemanticsNodes().isNotEmpty()
                }
                frame("parked-${n + 1}-${(target * 100).roundToInt()}")
                if (target == .55f) {
                    val card = screen.onAllNodes(SemanticsMatcher("Visible turn toggle") {
                        it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("preview-toggle:") == true &&
                            it.boundsInRoot.width > 16 && it.boundsInRoot.center.y in 200f..500f
                    }, true).fetchSemanticsNodes().first().boundsInRoot
                    val attach = rect("chat-composer-attach").center
                    for (point in listOf(title.center, attach, card.center)) {
                        root.performTouchInput { down(1, point); up(1) }
                    }
                    clock.advanceTimeByFrame()
                    tag("context-window").assertDoesNotExist()
                    tag("chat-attachments-page").assertDoesNotExist()
                    screen.onAllNodes(SemanticsMatcher("Expanded turn step") {
                        it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("preview-step:") == true
                    }, true).assertCountEquals(0)
                    checkChrome(position())
                }
            }
            root.performTouchInput { up() }
            checkLocked()
            root.performTouchInput { click(title.center) }
            var beforeHalf = false
            var afterHalf = false
            repeat(45) {
                clock.advanceTimeByFrame()
                val p = position()
                if (p < .99f) {
                    checkChrome(p)
                    checkLocked()
                    if (p <= .5f) beforeHalf = true else afterHalf = true
                }
            }
            assertTrue("40% release must animate across the shape threshold", beforeHalf && afterHalf)
        } finally { clock.autoAdvance = true }
        rail()
        assertEquals("", tag("page-search-editor").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        tag("context-window").assertDoesNotExist()
        screen.onNodeWithContentDescription("Thread data management").assertIsEnabled().assertHasClickAction()
        frame("parked-7-settled")
        tag("conversation-chip").performClick()
        tag("context-window").assertIsDisplayed()
        back()
        tag("header-previous-page").performClick()
        screen.onNode(tagDraft).assertTextContains("Original unsent draft")
        assertEquals(dock, rect("composer-capsule"))
        // Same short distance as a rebounding drag, but fast enough to commit.
        root.performTouchInput { swipe(Offset(start, y), Offset(start - width * .24f, y), 70) }
        rail()
        tag("header-previous-page").assertIsDisplayed()
    }

    @Test fun foldedHintStaysInPlaceAndOpenEditorOnlyFlattensAfterHalf() {
        open(draft = "")
        val root = screen.onRoot()
        val clock = screen.mainClock
        val width = rect("conversation-pages").width
        val folded = rect("composer-capsule")
        val promptX = rect("composer-editable-text").left - folded.left
        for (raised in listOf(false, true)) {
            if (raised) {
                screen.onNode(tagDraft).performClick()
                ime(260)
            }
            val dock = rect("composer-capsule")
            checkRim(0f)
            val hides = hideRequests
            val y = rect("conversation-pages").height * .36f
            val start = width * .96f
            fun pos() = 1f - rect("thread-timeline").left / width
            clock.autoAdvance = false
            try {
                // A slow release just below the existing commit distance rebounds to Home.
                root.performTouchInput { down(Offset(start, y)); moveTo(Offset(start - width * .22f, y), 240) }
                clock.advanceTimeBy(32)
                assertTrue(pos() in .1f.. .29f)
                root.performTouchInput { up() }
                val center = rect("conversation-chip").center
                root.performTouchInput { click(center) }
                // Let the platform measure and draw each pager frame while the test clock advances.
                repeat(50) {
                    clock.advanceTimeByFrame()
                    screen.waitForIdle()
                }
                tag("context-window").assertDoesNotExist()
                tag("thread-timeline").assertDoesNotExist()
                assertEquals(dock, rect("composer-capsule"))

                root.performTouchInput { down(Offset(start, y)); moveTo(Offset(start - width * .45f, y), 190) }
                clock.advanceTimeBy(32)
                assertTrue(pos() in .3f.. .5f)
                assertEquals(dock, rect("composer-capsule"))
                root.performTouchInput { moveTo(Offset(start - width * .82f, y), 120) }
                clock.advanceTimeBy(32)
                val progress = pos()
                val middle = rect("composer-capsule")
                assertEquals(dock.width, middle.width, 0f)
                assertEquals(dock.bottom, middle.bottom, 0f)
                assertEquals(dock.height + (48f - dock.height) * (progress * 2 - 1), middle.height, 1f)
                if (raised) assertTrue("Raised composer must flatten", middle.height < dock.height)
                else assertEquals(dock, middle)
                frame(if (raised) "raised-in-motion" else "folded-in-motion")
                root.performTouchInput { up() }
                clock.advanceTimeBy(800)
            } finally { clock.autoAdvance = true }
            val search = tag("page-search-editor")
            assertEquals(dock.width, rect("composer-capsule").width, 0f)
            assertEquals(promptX, rect("page-search-editor").left - rect("composer-capsule").left, 1f)
            if (raised) search.assertIsFocused() else search.assertIsNotFocused()
            assertEquals(hides, hideRequests)
            tag("header-previous-page").performClick()
            assertEquals(dock, rect("composer-capsule"))
        }
    }

    private fun checkRim(timelineFraction: Float = 1f): Boolean {
        val r = tag("composer-capsule").fetchSemanticsNode().boundsInWindow
        return screen.runOnIdle {
            val bitmap = screen.activity.window.decorView.drawToBitmap()
            try {
                val x = r.center.x.roundToInt()
                val y = r.top.roundToInt()
                val home = 1f - timelineFraction
                val fill = lerp(Color(0xFF303030), Color(0xFF262B2D), home)
                val rim = lerp(Color(0xFF4F4F4F), Color(0xFFB1B570), home)
                fun sample(expected: Color, row: Int) {
                    val pixel = bitmap.getPixel(x, row)
                    if (timelineFraction == 1f || timelineFraction == 0f) assertEquals(expected.toArgb(), pixel)
                    else {
                        // Bounds round to pixels while the pager animates in fractional coordinates.
                        val actual = Color(pixel)
                        assertTrue(abs(actual.red - expected.red) <= .008f && abs(actual.green - expected.green) <= .008f &&
                            abs(actual.blue - expected.blue) <= .008f)
                    }
                }
                sample(rim, y)
                // At mdpi only the chat editor owns a second pixel. It fades into the backing
                // during a held swipe and exactly restores Timeline's single-pixel edge.
                sample(rim.copy(alpha = home).compositeOver(fill), y + 1)
                sample(fill, y + 2)
                bitmap.getPixel(x, y - 1) != android.graphics.Color.BLACK
            } finally { bitmap.recycle() }
        }
    }

    @Test fun noScrollRoundTripKeepsTheSameMessageOffsetAndScrollingUsesTheFirstWholeTurn() {
        val messages = open()
        val id = messages[37].id // in the middle of a long assistant reply
        val list = tag("message-timeline")
        list.performScrollToKey(id).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 110f) }
        val before = rect("message-turn-$id")
        screen.openConversationTimeline()
        rail()
        back()
        assertEquals("Read position on Back", before, rect("message-turn-$id"))
        screen.openConversationTimeline()
        rail()
        tag("conversation-pages").performTouchInput { swipeRight() }
        assertEquals("Read position on swipe", before, rect("message-turn-$id"))

        screen.openConversationTimeline()
        rail()
        val timeline = tag("thread-timeline-list")
        val n = 24
        val turn = messages[n * 2].chatTurnId()
        timeline.performScrollToKey(turn)
        timeline.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 55f) }
        val following = messages[(n + 1) * 2]
        val card = rect("preview-card:" + following.chatTurnId())
        assertTrue("Expected a complete next card: $card", card.top > rect("thread-timeline-list").top &&
            card.bottom <= rect("thread-timeline-list").bottom)
        back()
        val target = rect("message-turn-" + following.id)
        val previous = screen.onAllNodesWithTag("message-turn-" + messages[n * 2 + 1].id, true).fetchSemanticsNodes().firstOrNull()
        val header = rect("floating-header").bottom
        assertTrue("Previous turn still exposed: $previous", previous == null || previous.boundsInRoot.bottom <= header + 12)
        assertTrue("Target should start at reading edge: $target / $header", target.top in header..header + 25)
    }
}
