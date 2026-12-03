package io.hydrion.hub.timeline

import android.os.Looper
import android.view.View
import android.view.WindowInsetsAnimation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.drawToBitmap
import io.hydrion.hub.model.*
import io.hydrion.hub.ui.openConversationTimeline
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.roundToInt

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

    private fun open(): List<Message> {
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
            drafts = mapOf(chat.id to Draft(text = "Original unsent draft"))))))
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
        checkRim()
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

    private fun checkRim(): Boolean {
        val r = tag("composer-capsule").fetchSemanticsNode().boundsInWindow
        return screen.runOnIdle {
            val bitmap = screen.activity.window.decorView.drawToBitmap()
            try {
                val x = r.center.x.roundToInt()
                val y = r.top.roundToInt()
                assertEquals(0xff303030.toInt(), bitmap.getPixel(x, y + 4))
                assertEquals(0xff4f4f4f.toInt(), bitmap.getPixel(x, y))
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
