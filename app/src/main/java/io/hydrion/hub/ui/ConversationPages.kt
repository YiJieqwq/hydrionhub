package io.hydrion.hub.ui

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.ui.chrome.ChatHeaderLayout
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.timelineScheme
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs

internal enum class ConversationInfoPage { Summary, Usage, Timeline, Preview }

/** On the chat page, let children take horizontal scrolls first and leave startward drags to the drawer.
 * On the detail pages the pager owns the ordinary bidirectional drag. */
@Composable
internal fun Modifier.chatPageSwipe(pager: PagerState, enabled: Boolean): Modifier {
    if (!enabled) return this
    val sign = if (LocalLayoutDirection.current == LayoutDirection.Ltr) -1f else 1f
    val scope = rememberCoroutineScope()
    val label = stringResource(R.string.thread_information)
    return semantics {
        customActions = listOf(CustomAccessibilityAction(label) { scope.launch { pager.animateScrollToPage(1) }; true })
    }.pointerInput(pager, sign) {
        coroutineScope {
            val motion = this
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (pager.currentPage != 0 || pager.isScrollInProgress) return@awaitEachGesture
                var travel = Offset.Zero
                val tracker = VelocityTracker().apply { addPosition(down.uptimeMillis, down.position) }
                var drag: Channel<Float>? = null
                var destination = 0
                try {
                    while (true) {
                        val event = awaitPointerEvent()
                        val touch = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (touch.isConsumed || event.changes.count { it.pressed } > 1) break
                        val delta = touch.positionChange()
                        tracker.addPosition(touch.uptimeMillis, touch.position)
                        if (!touch.pressed) {
                            if (drag != null && (travel.x * sign > size.width * .30f ||
                                    tracker.calculateVelocity().x * sign > 400.dp.toPx())) destination = 1
                            break
                        }
                        travel += delta
                        if (drag == null) {
                            val slop = viewConfiguration.touchSlop
                            if (abs(travel.y) > slop && abs(travel.y) >= abs(travel.x)) break
                            if (abs(travel.x) <= slop) continue
                            if (travel.x * sign <= 0f) break
                            val deltas = Channel<Float>(Channel.UNLIMITED)
                            drag = deltas
                            motion.launch {
                                pager.scroll(MutatePriority.UserInput) { for (dx in deltas) scrollBy(dx) }
                                pager.animateScrollToPage(destination)
                            }
                            deltas.trySend(travel.x * sign - slop)
                        } else drag.trySend(delta.x * sign)
                        touch.consume()
                    }
                } finally {
                    drag?.close()
                }
            }
        }
    }
}

@Composable
internal fun ConversationPages(pager: PagerState, allowSwipe: Boolean, detail: ConversationInfoPage, back: () -> Unit,
    info: @Composable () -> Unit, timeline: @Composable () -> Unit, chat: @Composable () -> Unit) {
    HorizontalPager(state = pager, modifier = Modifier.fillMaxSize().testTag("conversation-pages"),
        // Keep the live chat editor and message list attached even on the timeline.
        beyondViewportPageCount = pager.pageCount - 1,
        userScrollEnabled = allowSwipe && pager.settledPage != 0 && detail == ConversationInfoPage.Summary) { index ->
        if (index == 0) chat() else {
            val visible by remember(pager, index) { derivedStateOf { abs(pager.getOffsetDistanceInPages(index)) < 1f } }
            val holder = rememberSaveableStateHolder()
            // Keep scroll positions, but stop history estimation and environment reads offscreen.
            if (visible) holder.SaveableStateProvider(index) {
                MaterialTheme(colorScheme = timelineScheme(LocalMessageStyle.current.tone)) {
                    if (index == 1) ConversationPageFrame(R.string.thread_information, "thread-info", back,
                        showHeader = detail == ConversationInfoPage.Summary, content = info)
                    else ConversationPageFrame(R.string.conversation_timeline, "thread-timeline", back, content = timeline)
                }
            }
        }
    }
}

@Composable
private fun ConversationPageFrame(title: Int, tag: String, back: () -> Unit, showHeader: Boolean = true, content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxSize().testTag(tag)) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = ChatHeaderLayout.MaxWidth).fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(
                WindowInsetsSides.Top + WindowInsetsSides.Bottom)).imePadding()) {
                if (showHeader) Box(Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    IconButton(back, Modifier.align(Alignment.CenterStart)) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.settings_back))
                    }
                    Text(stringResource(title), Modifier.align(Alignment.Center).padding(horizontal = 52.dp).semantics { heading() },
                        style = MaterialTheme.typography.titleMedium)
                }
                Box(Modifier.fillMaxWidth().weight(1f)) { content() }
            }
        }
    }
}
