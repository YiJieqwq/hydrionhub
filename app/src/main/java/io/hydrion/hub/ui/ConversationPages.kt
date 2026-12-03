package io.hydrion.hub.ui

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.material3.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.ui.messages.LocalMessageStyle
import io.hydrion.hub.ui.messages.MessageTone
import io.hydrion.hub.ui.messages.timelineScheme
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/** Only the home list keeps its bottom inset while the side pages use the folded editor.
 * This prevents a near-tail reading position from being clamped when the keyboard disappears. */
internal class ThreadChatViewport(private val pager: PagerState) {
    private var homeBottom = 0.dp
    private var liveBottom by mutableStateOf(0.dp)
    var returningToInput by mutableStateOf(false)

    fun padding(bars: PaddingValues): PaddingValues = object : PaddingValues by bars {
        override fun calculateBottomPadding(): Dp {
            val bottom = bars.calculateBottomPadding()
            liveBottom = bottom
            if (!returningToInput && pager.settledPage == 0 && pager.currentPage == 0 && !pager.isScrollInProgress)
                homeBottom = bottom
            return maxOf(homeBottom, bottom)
        }
    }

    suspend fun awaitEditor(imeShown: () -> Boolean) {
        // A cancelled or missing software keyboard must not keep extra space in the chat.
        withTimeoutOrNull(1_800) { snapshotFlow { imeShown() && liveBottom >= homeBottom }.first { it } }
    }
}

/** A pointer stream can open the drawer only if it began on the stationary chat page. */
internal class ChatSwipeOwner(private val pager: PagerState) {
    private var startedOnChat by mutableStateOf<Boolean?>(null)
    private val chatAtRest get() = !pager.isScrollInProgress && pager.settledPage == 0 && pager.currentPage == 0
    val isChat by derivedStateOf(structuralEqualityPolicy()) { startedOnChat ?: chatAtRest }

    // Observe before either recognizer, without consuming moves from the pager, rail or message content.
    val observe = Modifier.pointerInput(pager) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            startedOnChat = chatAtRest
            try {
                do {
                    val event = awaitPointerEvent(PointerEventPass.Final)
                } while (event.changes.any { it.pressed })
            } finally {
                startedOnChat = null
            }
        }
    }
}

/** On the chat page, let children take horizontal scrolls first and leave startward drags to the drawer.
 * On the detail pages the pager owns the ordinary bidirectional drag. */
@Composable
internal fun Modifier.chatPageSwipe(pager: PagerState, enabled: Boolean): Modifier {
    if (!enabled) return this
    val sign = if (LocalLayoutDirection.current == LayoutDirection.Ltr) -1f else 1f
    val scope = rememberCoroutineScope()
    val label = stringResource(R.string.conversation_timeline)
    return semantics {
        if (pager.currentPage == 0) customActions = listOf(CustomAccessibilityAction(label) { scope.launch { pager.animateScrollToPage(1) }; true })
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
internal fun ConversationPages(pager: PagerState, pagerSwipeEnabled: Boolean, bars: PaddingValues,
    timeline: @Composable () -> Unit, chat: @Composable () -> Unit) {
    val reading = remember(pager) {
        ConversationReadingPosition { pager.settledPage == 1 && !pager.isScrollInProgress }
    }
    LaunchedEffect(pager) {
        var previous = pager.settledPage
        snapshotFlow { pager.settledPage }.collect { page ->
            if (previous == 1 && page == 0) reading.returnToChat()
            previous = page
        }
    }
    CompositionLocalProvider(LocalConversationReading provides reading) {
        PageContents(pager, pagerSwipeEnabled, bars, timeline, chat)
    }
}

@Composable
private fun PageContents(pager: PagerState, pagerSwipeEnabled: Boolean, bars: PaddingValues,
    timeline: @Composable () -> Unit, chat: @Composable () -> Unit) {
    HorizontalPager(state = pager, modifier = Modifier.fillMaxSize().testTag("conversation-pages"),
        beyondViewportPageCount = pager.pageCount - 1,
        userScrollEnabled = pagerSwipeEnabled) { index ->
        if (index == 0) chat() else {
            val visible by remember(pager, index) { derivedStateOf { abs(pager.getOffsetDistanceInPages(index)) < 1f } }
            val holder = rememberSaveableStateHolder()
            if (visible) holder.SaveableStateProvider(index) {
                val tone = LocalMessageStyle.current.tone
                val colors = timelineScheme(tone)
                MaterialTheme(colorScheme = colors) {
                    Surface(Modifier.fillMaxSize().testTag("thread-timeline"),
                        color = if (tone == MessageTone.Dark) colors.background else colors.surface) {
                        Box(Modifier.fillMaxSize().padding(bars)) {
                            timeline()
                        }
                    }
                }
            }
        }
    }
}
