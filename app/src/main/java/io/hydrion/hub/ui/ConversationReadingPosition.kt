package io.hydrion.hub.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.staticCompositionLocalOf

/** Lives with a single thread pager. Both surfaces report keys from measured lazy items. */
internal class ConversationReadingPosition(val timelineAtRest: () -> Boolean) {
    var chatTurn: () -> String? = { null }
    var locateChat: (String) -> Unit = {}
    var timelineTurn: String? = null

    fun enterTimeline(): String? {
        timelineTurn = null
        return chatTurn()
    }

    fun returnToChat() {
        timelineTurn?.takeUnless { it == chatTurn() }?.let(locateChat)
        timelineTurn = null
    }
}

internal val LocalConversationReading = staticCompositionLocalOf<ConversationReadingPosition?> { null }

internal fun LazyListState.readingKey(): String? {
    val layout = layoutInfo
    val top = layout.viewportStartOffset + layout.beforeContentPadding
    val bottom = layout.viewportEndOffset - layout.afterContentPadding
    return layout.visibleItemsInfo.firstOrNull { it.offset + it.size > top && it.offset < bottom }?.key as? String
}
