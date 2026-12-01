package io.hydrion.hub.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeTestRule

/** Start above the composer, in the body of the current chat. */
internal fun ComposeTestRule.openConversationInfo() {
    val editorTop = onNodeWithTag("composer-capsule", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
    onNodeWithTag("conversation-pages").performTouchInput {
        val y = minOf(height * .28f, editorTop - 24f).coerceAtLeast(1f)
        swipe(Offset(width * .8f, y), Offset(width * .18f, y), 360)
    }
    onNodeWithTag("thread-info").assertIsDisplayed()
}
