package io.hydrion.hub.ui

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.ui.chrome.ChatHeaderLayout
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.timelineScheme
import io.hydrion.hub.ui.theme.HubStyle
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
internal fun ConversationPages(pager: PagerState, allowSwipe: Boolean, detail: ConversationInfoPage,
    info: @Composable () -> Unit, timeline: @Composable () -> Unit, chat: @Composable () -> Unit) {
    val scope = rememberCoroutineScope()
    fun goToPage(index: Int) { scope.launch { pager.animateScrollToPage(index) } }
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
                    if (index == 1) {
                        ConversationPageFrame("thread-info", header = {
                            if (detail == ConversationInfoPage.Summary) {
                                ConversationPageHeader(R.string.thread_information, R.string.thread_home,
                                    onPrevious = { goToPage(0) }, onTimeline = { goToPage(2) })
                            }
                        }, content = info)
                    } else {
                        ConversationPageFrame("thread-timeline", header = {
                            ConversationPageHeader(R.string.conversation_timeline, R.string.thread_information,
                                onPrevious = { goToPage(1) })
                        }, content = timeline)
                    }
                }
            }
        }
    }
}

@Composable
private fun ConversationPageFrame(tag: String, header: @Composable () -> Unit, content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxSize().testTag(tag)) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = ChatHeaderLayout.MaxWidth).fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(
                WindowInsetsSides.Top + WindowInsetsSides.Bottom)).imePadding()) {
                header()
                Box(Modifier.fillMaxWidth().weight(1f)) { content() }
            }
        }
    }
}

@Composable
private fun ConversationPageHeader(title: Int, previous: Int, onPrevious: () -> Unit, onTimeline: (() -> Unit)? = null) {
    BoxWithConstraints(Modifier.fillMaxWidth().testTag("thread-page-header")
        .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 4.dp)) {
        val titleMaxWidth = maxWidth * .4f
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            // Equal side slots keep the heading on the screen center even when the last page has no next link.
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                PageLink(stringResource(previous), forward = false, onClick = onPrevious)
            }
            Text(stringResource(title), Modifier.widthIn(max = titleMaxWidth).padding(horizontal = 6.dp)
                .semantics { heading() }, fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                if (onTimeline != null) PageLink(stringResource(R.string.conversation_timeline), forward = true, onClick = onTimeline)
            }
        }
    }
}

@Composable
private fun PageLink(label: String, forward: Boolean, onClick: () -> Unit) {
    Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).clip(CircleShape)
        .clickable(role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Row(Modifier.heightIn(min = 44.dp).background(HubStyle.Raised, CircleShape)
            .border(HubStyle.SettingsOutline, CircleShape).padding(horizontal = 9.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!forward) Icon(Icons.AutoMirrored.Outlined.ArrowBack, null, Modifier.size(HubStyle.ControlIcon), tint = Color.White)
            Text(label, Modifier.weight(1f, fill = false), color = Color.White, fontSize = 14.sp, lineHeight = 18.sp,
                fontWeight = FontWeight.Medium, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (forward) Icon(Icons.AutoMirrored.Outlined.ArrowForward, null, Modifier.size(HubStyle.ControlIcon), tint = Color.White)
        }
    }
}
