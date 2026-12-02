package io.hydrion.hub.ui.chrome

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.time.ZoneId
import kotlin.math.abs
import io.hydrion.hub.R
import io.hydrion.hub.ui.theme.HubShapes
import kotlin.math.roundToInt

/** The regular chat history provides ordered phases, without comparable start/end pairs for every phase. */
internal data class TurnAxisBands(val colors: List<Color>, val completed: Boolean)

private fun DrawScope.drawTurnBands(bands: TurnAxisBands, x: Float, top: Float, bottom: Float, gap: Float = 0f) {
    val width = 4.dp.toPx()
    var y = top
    for ((i, ink) in bands.colors.withIndex()) {
        val end = if (i == bands.colors.lastIndex) bottom + gap else
            (top + (bottom - top) * (i + 1) / bands.colors.size).roundToInt().toFloat().coerceIn(top, bottom)
        if (end > y) drawRect(ink, Offset(x - width / 2, y), Size(width, end - y))
        y = end
    }
}

private fun DrawScope.tick(x: Float, y: Float, solid: Boolean, ink: Color) {
    val left = x - 6.dp.toPx()
    val unit = 1.dp.toPx()
    if (solid) drawRect(ink, Offset(left, y), Size(12 * unit, unit))
    else for (i in 0..2) drawRect(ink, Offset(left + 4.5f * i * unit, y), Size(3 * unit, unit))
}

internal fun Modifier.localTurnAxis(bands: TurnAxisBands, first: Boolean, last: Boolean, ink: Color) = drawBehind {
    val x = if (layoutDirection == LayoutDirection.Ltr) 8.dp.toPx() else size.width - 8.dp.toPx()
    val gap = if (last) 0f else 12.dp.roundToPx().toFloat()
    val bottom = (size.height - gap).coerceAtLeast(0f)
    drawTurnBands(bands, x, 0f, bottom, gap)
    if (first) tick(x, 0f, true, ink)
    tick(x, if (last) (bottom - 1.dp.toPx()).coerceAtLeast(0f) else bottom + gap / 2, bands.completed, ink)
}

@Composable
private fun RailModeButton(full: Boolean, toggle: () -> Unit) {
    val label = stringResource(R.string.timeline_rail_mode)
    val state = stringResource(if (full) R.string.timeline_rail_full else R.string.timeline_rail_local)
    // A single dark plate keeps the white active symbol legible in either message theme.
    Row(Modifier.padding(start = 8.dp).height(48.dp).width(64.dp)
        .testTag("timeline-rail-mode").clickable(role = Role.Button, onClick = toggle)
        .semantics { contentDescription = label; stateDescription = state },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        Canvas(Modifier.size(60.dp, 30.dp).clip(HubShapes.Small).background(Color(0xFF303030))) {
            val unit = 1.dp.toPx()
            fun line(x: Int, from: Int, to: Int, ink: Color) {
                drawLine(ink, Offset(x * unit, from * unit), Offset(x * unit, to * unit), 2 * unit)
            }
            val secondary = Color(0xFFADADAD)
            val localInk = if (full) secondary else Color.White
            val fullInk = if (full) Color.White else secondary
            line(18, 5, 8, localInk)
            line(18, 10, 13, localInk)
            line(18, 15, 25, localInk)
            line(42, 5, 25, fullInk)
        }
    }
}

/** Capture the visible slice at drag start. Scrolling to a hit must not move the gesture's own target range. */
private fun Modifier.seekRail(list: LazyListState, count: Int, full: Boolean, onHold: (RailHold?) -> Unit) =
    pointerInput(list, full, count) {
        if (count == 0) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown()
            // Exclude the platform's extended minimum hit bounds outside this gutter.
            if (down.position.x !in 0f..size.width.toFloat()) return@awaitEachGesture
            val page = list.layoutInfo
            val visible = if (full) emptyList() else page.visibleItemsInfo.map { VisibleTurn(it.index, it.offset, it.size) }
            var target: Pair<Int, Int>? = null
            var dragging = false
            fun point(y: Float, scroll: Boolean) {
                val fraction = (y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                val hit = if (full) {
                    val index = when {
                        y <= 1.dp.toPx() -> 0
                        y >= size.height - 1.dp.toPx() -> count - 1
                        else -> (fraction.toDouble() * count).toInt().coerceIn(0, count - 1)
                    }
                    onHold(RailHold(index, fraction))
                    index to 0
                } else {
                    val position = (page.viewportStartOffset + y.roundToInt())
                        .coerceIn(page.viewportStartOffset, (page.viewportEndOffset - 1).coerceAtLeast(page.viewportStartOffset))
                    val item = visible.lastOrNull { it.offset <= position } ?: visible.firstOrNull() ?: return
                    item.index to (position - item.offset).coerceIn(0, (item.size - 1).coerceAtLeast(0))
                }
                if (scroll && hit != target) {
                    list.requestScrollToItem(hit.first, hit.second)
                    target = hit
                }
            }
            if (full) point(down.position.y, false)
            try {
                while (true) {
                    val event = awaitPointerEvent()
                    val move = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (move.isConsumed || event.changes.count { it.pressed } > 1) break
                    val delta = move.position - down.position
                    if (!dragging && abs(delta.x) > viewConfiguration.touchSlop && abs(delta.x) > abs(delta.y)) break
                    if (abs(delta.y) > viewConfiguration.touchSlop) dragging = true
                    if (full || dragging) point(move.position.y, dragging || !move.pressed)
                    if (dragging || (full && !move.pressed)) move.consume()
                    if (!move.pressed) break
                }
            } finally {
                onHold(null)
            }
        }
    }

private data class VisibleTurn(val index: Int, val offset: Int, val size: Int)
internal data class RailHold(val index: Int, val fraction: Float)

@Composable
private fun WholeThreadRail(count: Int, at: (Int) -> TurnAxisBands, list: LazyListState, ink: Color, modifier: Modifier) {
    Box(modifier) {
        Canvas(Modifier.matchParentSize().graphicsLayer()) {
            if (count == 0 || size.height < 1f) return@Canvas
            val height = size.height
            val x = center.x
            val slot = height / count
            // Subpixel turns cannot each paint a separate row. Sample at pixel centers, using the same
            // ordinal coordinates as the gesture. Avoid replaying thousands of invisible event bands.
            if (slot < 1f) {
                for (pixel in 0 until height.toInt()) {
                    val position = (pixel + .5) * count / height
                    val index = position.toInt().coerceIn(0, count - 1)
                    val colors = at(index).colors
                    val phase = ((position - index) * colors.size).toInt().coerceIn(colors.indices)
                    drawRect(colors[phase], Offset(x - 2.dp.toPx(), pixel.toFloat()), Size(4.dp.toPx(), 1f))
                }
            } else {
                for (i in 0 until count) {
                    val top = (height * i / count).roundToInt().toFloat()
                    val end = (height * (i + 1) / count).roundToInt().toFloat()
                    val band = at(i)
                    drawTurnBands(band, x, top, end)
                    if (i < count - 1 && slot >= 2.dp.toPx()) tick(x, end - 1.dp.toPx(), band.completed, ink)
                }
            }
            tick(x, 0f, true, ink)
            tick(x, height - 1.dp.toPx(), at(count - 1).completed, ink)
        }
        Canvas(Modifier.matchParentSize()) {
            if (count == 0 || size.height < 1f) return@Canvas
            val height = size.height
            val slot = height / count
            val layout = list.layoutInfo
            val first = layout.visibleItemsInfo.firstOrNull() ?: return@Canvas
            val last = layout.visibleItemsInfo.last()
            fun fraction(px: Int, start: Int, length: Int) = ((px - start).toFloat() / length.coerceAtLeast(1)).coerceIn(0f, 1f)
            val from = slot * (first.index + fraction(layout.viewportStartOffset, first.offset, first.size))
            val to = slot * (last.index + fraction(layout.viewportEndOffset, last.offset, last.size))
            val markerX = center.x + (if (layoutDirection == LayoutDirection.Ltr) 8 else -10).dp.toPx()
            drawRect(ink, Offset(markerX, from.coerceIn(0f, (height - 1f))), Size(2.dp.toPx(), (to - from).coerceAtLeast(1f)))
        }
    }
}

@Composable
internal fun TimelineAxisLayout(threadId: String, list: LazyListState, count: Int, at: (Int) -> TurnAxisBands,
    timeAt: (Int) -> Long?, zone: ZoneId, content: @Composable (full: Boolean) -> Unit) {
    var full by rememberSaveable(threadId) { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        RailModeButton(full) { full = !full }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            content(full)
            if (count > 0) RailControls(list, count, full, at, timeAt, zone)
        }
    }
}

@Composable
private fun BoxScope.RailControls(list: LazyListState, count: Int, full: Boolean, at: (Int) -> TurnAxisBands,
    timeAt: (Int) -> Long?, zone: ZoneId) {
    var held by remember(full, count) { mutableStateOf<RailHold?>(null) }
    val strip = Modifier.align(Alignment.CenterStart).padding(start = 8.dp)
        .width(32.dp).fillMaxHeight().testTag("timeline-rail").seekRail(list, count, full) { held = it }
    if (full) {
        WholeThreadRail(count, at, list, MaterialTheme.colorScheme.onSurface, strip)
        RailDateOverlay(held, count, timeAt, zone, Modifier.matchParentSize())
    } else Spacer(strip)
}
