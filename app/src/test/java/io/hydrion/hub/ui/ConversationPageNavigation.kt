package io.hydrion.hub.ui

import android.view.View
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import io.hydrion.hub.MainActivity
import io.hydrion.hub.R
import kotlin.math.roundToInt
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeTestRule

/** Start above the composer, in the body of the current chat. */
internal fun ComposeTestRule.openConversationTimeline() {
    val editorTop = onNodeWithTag("composer-capsule", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
    onNodeWithTag("conversation-pages").performTouchInput {
        val y = minOf(height * .28f, editorTop - 24f).coerceAtLeast(1f)
        swipe(Offset(width * .8f, y), Offset(width * .18f, y), 360)
    }
    onNodeWithTag("thread-timeline").assertIsDisplayed()
}

internal fun AndroidComposeTestRule<*, MainActivity>.openChatTools() {
    val gear = hasContentDescription(activity.getString(R.string.panel_open_toolbox))
    fun ime(height: Int) = runOnUiThread {
        val view = activity.findViewById<View>(android.R.id.content)
        val type = WindowInsetsCompat.Type.ime()
        ViewCompat.dispatchApplyWindowInsets(view, WindowInsetsCompat.Builder(ViewCompat.getRootWindowInsets(view)
            ?: WindowInsetsCompat.CONSUMED).setInsets(type, Insets.of(0, 0, 0, (height * density.density).roundToInt()))
            .setVisible(type, height > 0).build())
    }
    if (onAllNodes(gear).fetchSemanticsNodes().isEmpty()) {
        onNode(hasSetTextAction() and hasContentDescription("消息输入框")).performClick()
        ime(240)
    }
    onNode(gear).performClick()
    ime(0)
    onNodeWithTag("chat-tools-page").assertIsDisplayed()
}

internal fun AndroidComposeTestRule<*, MainActivity>.openInteractionContext() {
    openChatTools()
    onNodeWithTag("panel-action:InteractionContext").performScrollTo().performClick()
    onNodeWithTag("agent-thread-context").performScrollTo().performClick()
    onNodeWithTag("context-usage-summary").assertExists()
}

internal fun AndroidComposeTestRule<*, MainActivity>.contextBack() {
    onNode(hasContentDescription(activity.getString(R.string.settings_back)) and
        hasAnyAncestor(hasTestTag("interaction-context-window"))).performClick()
}

internal fun AndroidComposeTestRule<*, MainActivity>.closeInteractionContext() {
    contextBack()
    onNodeWithContentDescription(activity.getString(R.string.settings_back)).performClick()
    onNodeWithTag("composer-panel-dismiss").performTouchInput { click(percentOffset(.5f, .04f)) }
}
