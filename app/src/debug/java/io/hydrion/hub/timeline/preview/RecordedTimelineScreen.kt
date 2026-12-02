package io.hydrion.hub.timeline.preview

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cable
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.timeline.*
import io.hydrion.hub.timeline.search.*
import io.hydrion.hub.ui.LocalThreadPageSearch
import io.hydrion.hub.ui.PageSearchItem
import io.hydrion.hub.ui.PageSearchResults
import io.hydrion.hub.ui.ThreadPageSearch
import io.hydrion.hub.ui.composer.PageSearchComposer
import io.hydrion.hub.ui.pageSearchTarget
import io.hydrion.hub.ui.rememberThreadPageSearch
import io.hydrion.hub.ui.messages.ReplyVersionSwitcher
import io.hydrion.hub.ui.messages.replyToolIcon
import io.hydrion.hub.ui.theme.HubShapes
import kotlinx.coroutines.CancellationException
import java.util.Locale
import java.math.BigDecimal
import java.time.ZoneId
import kotlin.math.roundToInt

private sealed interface WindowRequest {
    data object Latest : WindowRequest
    data object Idle : WindowRequest
    data class Page(val edge: Long, val older: Boolean) : WindowRequest
    data class Match(val item: PageSearchItem, val visit: Int, val needle: String) : WindowRequest
}

@Composable
internal fun RecordedTimelineScreen(snapshot: StoredTurnPreview, observations: List<Observation>) = key(snapshot, LocalConfiguration.current) {
    val resources = LocalContext.current.resources
    val zone = remember { ZoneId.systemDefault() }
    val scope = remember { TimelineReadScope.current(fieldNotesThread) }
    val engine = remember(snapshot, resources, zone, scope) {
        TimelineSearch(scope, FieldNotesSearchSource(observations, resources, zone), zone)
    }
    val resolve: (String) -> PageSearchResults = remember(engine, resources) {
        { raw ->
            val result = engine.find(raw)
            PageSearchResults(result.hits.map { PageSearchItem(it.target, it.content, it.turnKey) },
                result.issue?.let { resources.getString(it.messageResource()) })
        }
    }
    val search = rememberThreadPageSearch(resolve)
    val list = rememberLazyListState()
    var cards by remember { mutableStateOf(emptyList<StoredTurnCard>()) }
    // Keep browsing choices outside lazy items and replacement page windows. The snapshot stays read-only.
    val versionByTurn = remember { mutableStateMapOf<String, String>() }
    var request by remember { mutableStateOf<WindowRequest>(WindowRequest.Latest) }
    var failed by remember { mutableStateOf(false) }
    val match = search.current
    LaunchedEffect(match?.id, search.visit, search.needle) {
        if (match != null) request = WindowRequest.Match(match, search.visit, search.needle)
        else if (request is WindowRequest.Match)
            request = if (cards.isEmpty()) WindowRequest.Latest else WindowRequest.Idle
    }
    LaunchedEffect(request) {
        val pageSize = 2
        try {
            when (val action = request) {
                WindowRequest.Idle -> Unit
                WindowRequest.Latest -> cards = snapshot.page(Long.MAX_VALUE, true, pageSize, resources, zone)
                is WindowRequest.Page -> {
                    val added = snapshot.page(action.edge, action.older, pageSize, resources, zone)
                    cards = if (action.older) added + cards else cards + added
                }
                is WindowRequest.Match -> {
                    val id = action.item.turn ?: return@LaunchedEffect
                    if (cards.none { it.turn.id == id }) cards = snapshot.windowAt(id, pageSize, resources, zone)
                    val index = cards.indexOfFirst { it.turn.id == id }
                    val card = cards.getOrNull(index) ?: return@LaunchedEffect
                    val current = versionByTurn[id] ?: card.recordedGeneration
                    card.generationForMatch(action.item.id, current)?.let { versionByTurn[id] = it }
                    // Position on the layout that consumes the new keys, even when replacing the whole window.
                    if (list.layoutInfo.visibleItemsInfo.none { it.key == id }) list.requestScrollToItem(index)
                }
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) { failed = true }
    }

    val colors = MaterialTheme.colorScheme
    CompositionLocalProvider(LocalThreadPageSearch provides search) {
        Column(Modifier.fillMaxSize().background(colors.background).systemBarsPadding()) {
            Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.timeline_preview_title), Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
                val first = cards.firstOrNull()?.turn
                val last = cards.lastOrNull()?.turn
                if (first != null && first.id != snapshot.firstId) {
                    TextButton({ request = WindowRequest.Page(first.seq, true) }, Modifier.testTag("preview-older")) {
                        Text(stringResource(R.string.timeline_preview_older), color = colors.onSurfaceVariant)
                    }
                }
                if (last != null && last.id != snapshot.lastId) {
                    TextButton({ request = WindowRequest.Page(last.seq, false) }, Modifier.testTag("preview-newer")) {
                        Text(stringResource(R.string.timeline_preview_newer), color = colors.onSurfaceVariant)
                    }
                }
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("preview-turn-list"), state = list,
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 20.dp)) {
                if (failed || snapshot.firstId == null) item {
                    Text(stringResource(if (failed) R.string.timeline_preview_failed else R.string.thread_timeline_empty),
                        color = colors.onSurfaceVariant)
                }
                items(cards, key = { it.turn.id }) { card ->
                    val id = card.turn.id
                    var expanded by rememberSaveable(id) { mutableStateOf(false) }
                    val version = versionByTurn[id] ?: card.recordedGeneration
                    val target = match?.takeIf { it.turn == id && it.id != id && it.id !in card.generations }
                    if (target != null) LaunchedEffect(target.id, search.visit, search.needle) { expanded = true }
                    RecordedTurnRow(card, expanded, version, first = id == snapshot.firstId, last = id == snapshot.lastId,
                        onSelect = { versionByTurn[id] = card.generations[it] }, toggle = { expanded = !expanded })
                }
            }
            QueryHints(search, scope)
            PageSearchComposer(search, R.string.timeline_search_hint,
                totalItems = if (search.needle.isEmpty()) remember(engine) { engine.total() } else 0)
        }
    }
}

private fun QueryIssue.messageResource() = when (this) {
    QueryIssue.INCOMPLETE -> R.string.timeline_query_incomplete
    QueryIssue.SYNTAX -> R.string.timeline_query_syntax
    QueryIssue.FILTER -> R.string.timeline_query_filter
    QueryIssue.VALUE -> R.string.timeline_query_value
    QueryIssue.FIELD -> R.string.timeline_query_field
    QueryIssue.SORT -> R.string.timeline_query_sort
    QueryIssue.LIMIT -> R.string.timeline_query_limit
    QueryIssue.SCOPE -> R.string.timeline_query_scope
}

@Composable
private fun QueryHints(search: ThreadPageSearch, scope: TimelineReadScope) {
    search.issue?.let { message ->
        Text(message, Modifier.fillMaxWidth().testTag("timeline-query-issue").padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    val input = search.input
    if (!search.focused || !input.selection.collapsed || input.text.isEmpty()) return
    val options = remember(input.text, input.selection, scope) { timelineCompletions(input.text, input.selection.start, scope) }
    options.firstNotNullOfOrNull { it.rangeHint }?.let { kind ->
        val hint = when (kind) {
            RangeKind.ORDINAL -> R.string.timeline_query_ordinal_range_hint
            RangeKind.DATE -> R.string.timeline_query_date_range_hint
        }
        Text(stringResource(hint), Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
    if (options.isNotEmpty()) LazyRow(Modifier.fillMaxWidth().testTag("timeline-completions"),
        contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        items(options, key = { it.text }) { option ->
            TextButton(onClick = {
                search.edit(TextFieldValue(option.applyTo(input.text), TextRange(option.start + option.text.length)))
            }, modifier = Modifier.testTag("timeline-complete:" + option.text)) { Text(option.text) }
        }
    }
}

private val neutralInk = Color(0xFF89909C)
private val markerBand = 12.dp
private val railWidth = 4.dp

private fun DrawScope.railCenter() = if (layoutDirection == LayoutDirection.Ltr) 8.dp.toPx() else size.width - 8.dp.toPx()

// Lazy items share one visual spine. Only the two outer markers cap it.
private fun Modifier.railSpine(first: Boolean, last: Boolean) = drawBehind {
    val halfMarker = markerBand.roundToPx() / 2f
    val top = if (first) halfMarker else 0f
    val bottom = if (last) size.height - halfMarker else size.height
    val width = railWidth.toPx()
    drawRect(neutralInk, Offset(railCenter() - width / 2, top), Size(width, bottom - top))
}

private fun PhaseInk?.color(): Color = when (this) {
    PhaseInk.CONNECTION -> Color(0xFF74D6C5)
    PhaseInk.REASONING -> Color(0xFFBCA2EB)
    PhaseInk.TOOL -> Color(0xFFE7B66F)
    PhaseInk.TEXT -> Color(0xFF88C4E8)
    PhaseInk.OTHER, null -> neutralInk
}

private fun Modifier.cardRail(card: StoredTurnCard) = drawWithCache {
    val width = railWidth.toPx()
    val x = if (layoutDirection == LayoutDirection.Ltr) 8.dp.toPx() - width / 2 else size.width - 8.dp.toPx() - width / 2
    onDrawBehind {
        if (card.railBands.isNotEmpty()) {
            for (band in card.railBands) {
                val top = (band.from * size.height).roundToInt().toFloat()
                val bottom = (band.to * size.height).roundToInt().toFloat()
                drawRect(band.ink.color(), Offset(x, top), Size(width, bottom - top))
            }
        } else drawRect(neutralInk, Offset(x, 0f), Size(width, size.height))
    }
}

@Composable
private fun DividerTick(stroke: DividerStroke, tag: String) {
    Canvas(Modifier.fillMaxWidth().height(markerBand).testTag(tag)) {
        val center = railCenter()
        val left = center - 7.dp.toPx()
        val top = (size.height - 2.dp.toPx()) / 2
        if (stroke == DividerStroke.SOLID) drawRect(Color.White, Offset(left, top), Size(14.dp.toPx(), 2.dp.toPx()))
        else for (start in listOf(0, 5, 10)) {
            drawRect(Color.White, Offset(left + start.dp.toPx(), top), Size(4.dp.toPx(), 2.dp.toPx()))
        }
    }
}

@Composable
internal fun RecordedTurnRow(card: StoredTurnCard, expanded: Boolean, version: String?, first: Boolean, last: Boolean,
    showRecordedStatus: Boolean = false, onSelect: (Int) -> Unit, toggle: () -> Unit) {
    val id = card.turn.id
    val dividers = turnDividers(first, card.outcome)
    Column(Modifier.fillMaxWidth().railSpine(first, last)) {
        dividers.opening?.let { DividerTick(it, "preview-opening:$id") }
        PreviewTurnCard(card, expanded, version, showRecordedStatus, onSelect, toggle)
        DividerTick(dividers.closing, "preview-end:$id")
    }
}

private fun Outcome?.label() = when (this) {
    Outcome.COMPLETED -> R.string.recorded_completed
    Outcome.INTERRUPTED -> R.string.recorded_interrupted
    Outcome.CANCELLED -> R.string.recorded_cancelled
    Outcome.FAILED -> R.string.recorded_failed
    null -> R.string.recorded_unknown
}

@Composable
private fun PreviewTurnCard(card: StoredTurnCard, expanded: Boolean, version: String?, showRecordedStatus: Boolean, onSelect: (Int) -> Unit, toggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography
    val id = card.turn.id
    val status = stringResource(if (expanded) R.string.turn_expanded else R.string.turn_collapsed)
    val resources = LocalContext.current.resources
    val multipleVersions = card.generations.size > 1
    val versionTarget = if (version != null) Modifier.pageSearchTarget(version) else Modifier
    val missingTokens = stringResource(R.string.timeline_preview_unreported_tokens)
    val timeStatus = card.timing as? TurnRail.Unavailable
    val timingDescription = if (timeStatus != null) stringResource(if (timeStatus == TurnRail.Unavailable.OVERLAP)
        R.string.timeline_preview_overlap else R.string.timeline_preview_no_time) else null
    Box(Modifier.fillMaxWidth().testTag("preview-rail:$id").cardRail(card).padding(start = 24.dp)) {
        Column(Modifier.fillMaxWidth().testTag("preview-card:$id")
            .background(colors.surfaceContainerHigh, HubShapes.Small).animateContentSize()) {
            Box(Modifier.fillMaxWidth().testTag("preview-toggle:$id").clickable(role = Role.Button, onClick = toggle)
                .semantics { stateDescription = status }.padding(horizontal = 14.dp, vertical = 12.dp)) {
                Column(Modifier.fillMaxWidth().pageSearchTarget(id), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(Modifier.fillMaxWidth().then(if (multipleVersions) Modifier else versionTarget), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(card.title(resources), Modifier.weight(1f).semantics { heading() },
                            color = colors.onSurfaceVariant, style = style.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(card.labels.stamp, color = colors.onSurfaceVariant, style = style.labelMedium, maxLines = 1)
                        Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null,
                            Modifier.size(16.dp), tint = colors.onSurfaceVariant)
                    }
                    Text(card.labels.heading, color = colors.onSurface, style = style.bodyLarge, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                    val metrics = card.metrics(resources)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(metrics, Modifier.weight(1f).testTag("preview-metrics:$id").semantics {
                            contentDescription = listOfNotNull(metrics, missingTokens, timingDescription).joinToString(". ")
                        }, color = colors.onSurfaceVariant, style = style.bodySmall.copy(fontFeatureSettings = "tnum"))
                        if (showRecordedStatus) {
                            val statusLabel = stringResource(card.outcome.label())
                            Text(if (card.terminalOrigin == Origin.RECOVERY) stringResource(R.string.recorded_locally, statusLabel)
                                else statusLabel, style = style.labelSmall, color = colors.onSurfaceVariant)
                        }
                        if (multipleVersions && version != null) {
                            ReplyVersionSwitcher(card.generations.indexOf(version), card.generations.size, versionTarget, onSelect = onSelect)
                        }
                    }
                }
            }
            if (expanded) Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                HorizontalDivider(color = colors.outlineVariant)
                for (line in card.labels.lines) {
                    // Generation records are represented by the summary's version control.
                    if (line.id != version && line.visibleIn(version)) key(line.id) { StepLine(card, line, showRecordedStatus) }
                }
            }
        }
    }
}

@Composable
private fun StepLine(card: StoredTurnCard, line: CardLine, showRecordedStatus: Boolean) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography
    val ink = line.stepInk
    val target = Modifier.fillMaxWidth().pageSearchTarget(line.id)
    if (ink == null) {
        Row(target.padding(start = 32.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(line.label, color = colors.onSurfaceVariant, style = style.labelSmall)
            if (line.body.isNotEmpty()) Text(line.body, color = colors.onSurfaceVariant, style = style.bodySmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        return
    }
    val color = ink.color()
    val phase = line.phase
    val elapsed = recordedMillis(phase?.start, phase?.end)
    val span = remember(card, phase) {
        if (phase == null) null else (turnRail(card.start, card.end, listOf(phase), 1.0) as? TurnRail.Measured)
            ?.spans?.firstOrNull { it.event == line.id }
    }
    Row(target.testTag("preview-step:" + line.id).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(24.dp).background(color.copy(alpha = .14f), HubShapes.Small), contentAlignment = Alignment.Center) {
            if (ink == PhaseInk.CONNECTION) Icon(Icons.Outlined.Cable, null,
                Modifier.size(16.dp).testTag("preview-connection-icon:" + line.id), tint = color)
            else if (ink == PhaseInk.TEXT) Icon(Icons.Outlined.ChatBubbleOutline, null, Modifier.size(16.dp), tint = color)
            else {
                val glyph = when (ink) {
                    PhaseInk.REASONING -> R.drawable.lucide_lightbulb
                    PhaseInk.TOOL -> replyToolIcon(line.body)
                    else -> R.drawable.lucide_file_text
                }
                Icon(painterResource(glyph), null, Modifier.size(16.dp), tint = color)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 24.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                if (ink == PhaseInk.CONNECTION) {
                    Text(line.label, Modifier.weight(1f), color = colors.onSurface, style = style.labelLarge)
                } else {
                    Text(line.label, color = colors.onSurface, style = style.labelLarge)
                    Text(line.body, Modifier.weight(1f), color = colors.onSurfaceVariant, style = style.bodySmall,
                        fontFamily = if (ink == PhaseInk.TOOL) FontFamily.Monospace else null,
                        maxLines = if (showRecordedStatus && ink == PhaseInk.TEXT) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
                }
                if (elapsed != null) Text(stringResource(R.string.turn_step_seconds, BigDecimal.valueOf(elapsed, 3)),
                    color = colors.onSurfaceVariant, style = style.labelSmall.copy(fontFeatureSettings = "tnum"))
                else if (ink == PhaseInk.CONNECTION || showRecordedStatus) Text(stringResource(R.string.thread_not_recorded),
                    color = colors.onSurfaceVariant, style = style.labelSmall)
            }
            line.call?.let { call ->
                Text(call.state, style = style.labelSmall, color = colors.onSurfaceVariant)
                if (call.partial && call.output.isNotEmpty()) Text(stringResource(R.string.recorded_partial_output),
                    style = style.labelSmall, color = colors.onSurfaceVariant)
                for (chunk in call.output) {
                    val text = when (chunk.display) {
                        OutputDisplay.TEXT -> chunk.text
                        OutputDisplay.REDACTED -> stringResource(R.string.recorded_output_redacted)
                        OutputDisplay.TRUNCATED -> stringResource(R.string.recorded_output_truncated)
                        null -> continue
                    }
                    Text("${chunk.channel.name.lowercase(Locale.ROOT)} · $text", style = style.bodySmall, fontFamily = FontFamily.Monospace)
                }
                if (call.pending) Text(stringResource(R.string.recorded_output_pending),
                    style = style.labelSmall, color = colors.onSurfaceVariant)
                call.displayJson?.let { Text(it, style = style.bodySmall, fontFamily = FontFamily.Monospace) }
                Text(stringResource(if (call.delivered) R.string.recorded_tool_written else R.string.recorded_tool_no_delivery),
                    style = style.labelSmall, color = colors.onSurfaceVariant)
            }
            if (showRecordedStatus && ink == PhaseInk.TEXT) {
                val status = stringResource(line.outcome.label())
                val source = when (line.terminalOrigin) {
                    Origin.CLIENT, Origin.RECOVERY -> R.string.recorded_locally
                    Origin.PROVIDER -> R.string.recorded_by_provider
                    else -> null
                }
                Text(if (source == null) status else stringResource(source, status),
                    style = style.labelSmall, color = colors.onSurfaceVariant)
            }
            if (span != null) Canvas(Modifier.fillMaxWidth().height(3.dp).testTag("preview-duration:" + line.id)) {
                val radius = CornerRadius(size.height / 2)
                drawRoundRect(colors.outlineVariant, cornerRadius = radius)
                val left = (if (layoutDirection == LayoutDirection.Ltr) span.topPx else 1 - span.bottomPx).toFloat() * size.width
                drawRoundRect(color, Offset(left, 0f), Size((span.bottomPx - span.topPx).toFloat() * size.width, size.height), radius)
            }
        }
    }
}
