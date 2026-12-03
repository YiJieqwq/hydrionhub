package io.hydrion.hub.ui.messages

import android.animation.ValueAnimator
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.EaseInCubic
import androidx.compose.animation.core.EaseOutCubic
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.ui.MotionDurationScale
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.Role as UiRole
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextMotion
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.ui.LocalThreadPageSearch
import io.hydrion.hub.ui.pageSearchTarget
import android.content.res.Resources
import io.hydrion.hub.model.*
import io.hydrion.hub.provider.chatProtocol
import io.hydrion.hub.provider.route
import io.hydrion.hub.ui.theme.ChatMessageWeight
import io.hydrion.hub.ui.theme.HubShapes
import kotlinx.coroutines.flow.filterNot
import java.math.BigDecimal
import java.text.SimpleDateFormat
import java.util.Date

@Composable
internal fun TurnByline(name: String, time: Long, modifier: Modifier = Modifier, align: Alignment.Horizontal = Alignment.Start) {
    val locale = LocalConfiguration.current.locales[0]
    val stamp = remember(time, locale) { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", locale).format(Date(time)) }
    val type = MaterialTheme.typography.bodyMedium.copy(
        fontWeight = FontWeight.Normal,
        lineHeight = 1.43.em,
        letterSpacing = .25.sp,
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
        textMotion = TextMotion.Animated
    )
    Column(modifier, horizontalAlignment = align, verticalArrangement = Arrangement.spacedBy(if (align == Alignment.End) 2.dp else 0.dp)) {
        Text(name, style = type, fontSize = 13.sp, fontWeight = MaterialTheme.typography.labelLarge.fontWeight,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = .7f),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(stamp, style = type, fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = .5f))
    }
}

@Composable
internal fun ReplyUsageButton(msg: Message, modifier: Modifier = Modifier) {
    val usage = msg.reportedUsage
    val timing = msg.timing
    val total = usage?.contextTokens ?: msg.totalTokens?.takeIf { it >= 0 }
    val hasDetails = usage?.inputTokens != null || usage?.cachedInputTokens != null ||
        usage?.outputTokens != null || usage?.reasoningTokens != null ||
        timing?.firstTokenMs != null || timing?.firstBodyMs != null || timing?.elapsedMs != null
    if (total == null && !hasDetails) return

    val visible = remember(msg.id, hasDetails) { MutableTransitionState(false) }
    val action = if (hasDetails) Modifier.clickable(role = UiRole.Button) { visible.targetState = true } else Modifier
    val colors = MaterialTheme.colorScheme
    val gap = with(LocalDensity.current) { 8.dp.roundToPx() }
    Box(modifier) {
        Box(action.heightIn(min = 28.dp), contentAlignment = Alignment.Center) {
            val label = if (total != null) stringResource(R.string.turn_tokens, formatBriefTokenCount(total))
                else stringResource(R.string.turn_usage)
            Text(label, fontWeight = if (hasDetails) MaterialTheme.typography.labelLarge.fontWeight else null,
                fontSize = 11.sp, lineHeight = 14.sp, letterSpacing = 0.sp, color = colors.onSurface.copy(alpha = .5f))
        }
        if (visible.targetState || !visible.isIdle || visible.currentState) Popup(remember(gap) { UsagePosition(gap) }, onDismissRequest = { visible.targetState = false },
            properties = PopupProperties(focusable = true)) {
            val duration = if (chatMotionEnabled()) 180 else 0
            AnimatedVisibility(visibleState = visible, enter = fadeIn(tween(duration, easing = EaseOutCubic)),
                exit = fadeOut(tween(duration, easing = EaseInCubic))) {
                Surface(modifier = Modifier.testTag("turn-usage-panel"), shape = HubShapes.Large, color = colors.surface, shadowElevation = 4.dp) {
                    Column(Modifier.widthIn(max = 280.dp).width(IntrinsicSize.Max)
                        .heightIn(max = (LocalConfiguration.current.screenHeightDp.dp - 16.dp).coerceAtLeast(1.dp))
                        .verticalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        // The footer can sum input and output even when no separate total was reported.
                        UsageCountRow(R.drawable.lucide_boxes, R.string.turn_total, usage?.totalTokens)
                        UsageCountRow(R.drawable.lucide_arrow_up, R.string.turn_input, usage?.inputTokens)
                        UsageCountRow(R.drawable.lucide_database, R.string.turn_cached, usage?.cachedInputTokens)
                        UsageCountRow(R.drawable.lucide_arrow_down, R.string.turn_output, usage?.outputTokens)
                        UsageCountRow(R.drawable.lucide_brain, R.string.turn_reasoning, usage?.reasoningTokens)
                        timing?.tokensPerSecond(usage?.outputTokens)?.let {
                            UsageRow(R.drawable.lucide_zap, R.string.turn_tps, stringResource(R.string.turn_tps_value, it))
                        }
                        UsageDurationRow(R.drawable.lucide_activity, R.string.turn_ttft, timing?.firstTokenMs)
                        UsageDurationRow(R.drawable.lucide_timer, R.string.turn_first_body, timing?.firstBodyMs)
                        UsageDurationRow(R.drawable.lucide_clock, R.string.turn_elapsed, timing?.elapsedMs)
                    }
                }
            }
        }
    }
}

@Composable
private fun formatBriefTokenCount(tokens: Long): String {
    if (tokens < 100_000L) return tokens.toString()
    return stringResource(R.string.turn_count_thousands, BigDecimal.valueOf(tokens, 3))
}

@Composable
private fun UsageCountRow(@DrawableRes icon: Int, label: Int, tokens: Long?) {
    if (tokens != null) UsageRow(icon, label, formatBriefTokenCount(tokens))
}

@Composable
private fun UsageDurationRow(@DrawableRes icon: Int, label: Int, millis: Long?) {
    if (millis == null) return
    UsageRow(icon, label, localizedDuration(millis))
}

@Composable
private fun localizedDuration(millis: Long) = if (millis < 1000L) stringResource(R.string.turn_millis, millis)
    else stringResource(R.string.turn_seconds, BigDecimal.valueOf(millis, 3))

private class UsagePosition(val gap: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection,
        popupContentSize: IntSize): IntOffset {
        val x = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.right - popupContentSize.width else anchorBounds.left
        val above = anchorBounds.top - gap - popupContentSize.height
        val y = if (above >= gap) above else anchorBounds.bottom + gap
        return IntOffset(x.coerceIn(gap, (windowSize.width - popupContentSize.width - gap).coerceAtLeast(gap)),
            y.coerceIn(gap, (windowSize.height - popupContentSize.height - gap).coerceAtLeast(gap)))
    }
}

@Composable
private fun UsageRow(@DrawableRes icon: Int, label: Int, value: String) {
    val ink = MaterialTheme.colorScheme.onSurface
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(icon), null, Modifier.size(12.dp), tint = ink.copy(alpha = .5f))
        Spacer(Modifier.width(6.dp))
        Text(stringResource(label), Modifier.weight(1f, fill = false), fontSize = 12.sp, lineHeight = 16.sp,
            letterSpacing = 0.sp, color = ink.copy(alpha = .8f))
        Text(value, Modifier.padding(start = 4.dp), fontSize = 12.sp, lineHeight = 16.sp,
            letterSpacing = 0.sp, color = ink.copy(alpha = .8f))
    }
}

@Composable
internal fun ReplyTimeline(msg: Message, query: String, chatId: String? = null, inbox: AskUserInbox? = null,
    separateUnordered: Boolean = false, proseWeight: FontWeight = ChatMessageWeight) {
    var selected by rememberSaveable(msg.id) { mutableStateOf<Int?>(null) }
    var expansions by rememberSaveable(msg.id, query) { mutableStateOf(mapOf<Int, Boolean>()) }
    val calls = remember(msg.toolCalls) { msg.toolSlots() }
    val blocks = remember(msg.replySteps, msg.text, msg.thought, calls, msg.status.isActive, separateUnordered) {
        msg.displayBlocks(calls, separateUnordered)
    }
    val forms = if (inbox != null && msg.status.isActive && calls.values.any { it.name == ASK_USER }) {
        val pending by inbox.pending.collectAsStateWithLifecycle()
        remember(pending, chatId, msg.id) {
            pending.values.filter { it.ticket.turn.chatId == chatId && it.ticket.turn.replyId == msg.id }
                .associateBy { it.ticket.slot }
        }
    } else emptyMap()
    val liveThought = if (msg.remoteModel != null && msg.status.isActive)
        (blocks.lastOrNull() as? ReplyBlock.Chain)?.steps?.lastOrNull() as? ReplyStep.Thought else null
    if (separateUnordered) {
        if (msg.text.isNotBlank()) AssistantBody(msg.text, query, Mode.Chat, pageItem = "${msg.id}:body:0", proseWeight = proseWeight)
        Text(stringResource(R.string.timeline_unordered), style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    msg.tool?.let { name ->
        Row(Modifier.pageSearchTarget("${msg.id}:local"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(painterResource(replyToolIcon(name)), null, Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(R.string.turn_local_tool), style = MaterialTheme.typography.labelSmall)
            Text(highlighted(name, query), style = MaterialTheme.typography.labelMedium)
        }
    }
    val plan = remember(blocks, msg.status.isActive) { if (msg.status.isActive) null else richMessagePlan(blocks) }
    val graphics = remember(plan) { plan?.let { RichImages() } }
    for ((index, block) in blocks.withIndex()) when (block) {
        is ReplyBlock.Body -> {
            val fragments = plan?.bodies?.get(index)
            val target = "${msg.id}:body:${block.start}"
            if (plan == null || graphics == null || fragments == null) AssistantBody(block.text, query, Mode.Chat, pageItem = target, proseWeight = proseWeight)
            else if (plan.items.isNotEmpty() && index == plan.bodies.keys.first()) BoxWithConstraints {
                AssistantBody(block.text, query, Mode.Chat, fragments, graphics.entries, target, proseWeight)
                RichRenderHost(plan, (maxWidth.value / LocalDensity.current.fontScale).toInt(), graphics)
            } else AssistantBody(block.text, query, Mode.Chat, fragments, graphics.entries, target, proseWeight)
        }
        is ReplyBlock.Chain -> key(msg.id, block.steps.first().slot, block.steps.first() is ReplyStep.Thought) {
            ReplyToolChain(msg.id, block, calls, query, msg.thought, forms.keys, answerCard = { call ->
                if (inbox != null) AskUserCard(call, forms[call.slot], inbox)
            }, openRecord = { selected = it }) { step, index, count ->
                val detail = remember(msg.thought, step.start, step.end) { msg.thought.substring(step.start, step.end) }
                val open = expansions[step.slot] ?: (step == liveThought || (query.isNotEmpty() && detail.contains(query, ignoreCase = true)))
                TimelineStep(R.drawable.thinking_idea, stringResource(R.string.turn_thinking), query, index, count,
                    modifier = Modifier.pageSearchTarget(step.pageItemId(msg.id)),
                    observedMs = step.observedMs, detail = detail, open = open, toggle = { expansions = expansions + (step.slot to !open) })
            }
        }
    }
    // A streaming update can move a step to a different text block while its sheet is open.
    selected?.let { id ->
        val call = calls[id] ?: return@let
        val offset = call.bodyOffset?.takeIf { it in 0..msg.text.length }
        val position = when (offset) {
            null -> null
            0 -> stringResource(R.string.turn_tool_before_body)
            else -> stringResource(R.string.turn_tool_position, msg.text.codePointCount(0, offset))
        }
        RecordedToolSheet(call.name.ifBlank { stringResource(R.string.turn_unnamed_tool) },
            stringResource(toolStatus(call.state)), position, call) { selected = null }
    }
}

private fun toolStatus(state: ToolCallState): Int = when (state) {
    ToolCallState.Requested -> R.string.turn_tool_requested
    ToolCallState.Running -> R.string.turn_tool_running
    ToolCallState.Completed -> R.string.turn_tool_done
    ToolCallState.Failed -> R.string.turn_tool_failed
    ToolCallState.Incomplete -> R.string.turn_tool_incomplete
}

private val stepIconColumn = 24.dp
private val stepNodeSize = 20.dp
private val stepColumnGap = 8.dp
internal val stepBodyPadding = PaddingValues(start = stepIconColumn + stepColumnGap, top = 4.dp, bottom = 8.dp)

// The card uses the text column's left inset while its right edge stays aligned with the reply.
private val replyCardWidth = Modifier.fillMaxWidth().layout { measurable, constraints ->
    val inset = assistantTextInset.roundToPx()
    val card = measurable.measure(constraints.offset(horizontal = inset))
    layout(card.width - inset, card.height) { card.place(-inset, 0) }
}

@Composable
private fun ReplyToolChain(replyId: String, block: ReplyBlock.Chain, calls: Map<Int, ReplyToolCall>, query: String, thought: String, pendingSlots: Set<Int>,
    answerCard: @Composable (ReplyToolCall) -> Unit, openRecord: (Int) -> Unit,
    thoughtRow: @Composable (ReplyStep.Thought, Int, Int) -> Unit) {
    val hasThought = block.steps.any { it is ReplyStep.Thought }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val hidden = remember(block.steps, pendingSlots, calls, query, thought) {
        val tail = (block.steps.size - 2).coerceAtLeast(0)
        if (pendingSlots.isEmpty() && query.isBlank()) return@remember tail
        // Keep the first actionable form or highlighted search hit and everything following it.
        (0 until tail).firstOrNull { i ->
            when (val step = block.steps[i]) {
                is ReplyStep.Tool -> step.slot in pendingSlots ||
                    (query.isNotBlank() && calls[step.slot]?.name?.contains(query, ignoreCase = true) == true)
                is ReplyStep.Thought -> query.isNotBlank() && thought.substring(step.start, step.end).contains(query, ignoreCase = true)
            }
        } ?: tail
    }
    val search = LocalThreadPageSearch.current
    val target = search?.current?.id
    if (target != null) LaunchedEffect(target, search.visit) {
        if (block.steps.take(hidden).any { it.pageItemId(replyId) == target }) expanded = true
    }
    val start = if (expanded) 0 else hidden
    val count = block.steps.size - start
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (block.unplaced) Text(stringResource(R.string.turn_tool_position_unknown), fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        ChatTintedSurface(ChatSurface.ThoughtAndTools,
            replyCardWidth.testTag(if (hasThought) "message-thought" else "message-tool-chain")) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                if (hidden > 0) ChainFoldControl(expanded, hidden) { expanded = !expanded }
                for (index in 0 until count) {
                    val step = block.steps[start + index]
                    key(step.slot, step is ReplyStep.Thought) {
                        when (step) {
                            is ReplyStep.Thought -> thoughtRow(step, index, count)
                            is ReplyStep.Tool -> RecordedToolStep(calls.getValue(step.slot), step.observedMs, query, index, count,
                                modifier = Modifier.pageSearchTarget(step.pageItemId(replyId)),
                                answerCard = answerCard, openRecord = { openRecord(step.slot) })
                        }
                    }
                }
            }
        }
    }
}

internal fun ReplyToolCall.stepTitle(resources: Resources): String {
    val argument = titleArgument()
    return when {
        name == ASK_USER -> resources.getString(R.string.panel_ask_user)
        argument != null -> resources.getString(if (name in shellToolNames) R.string.turn_shell_title else R.string.turn_search_title, argument)
        else -> name.ifBlank { resources.getString(R.string.turn_unnamed_tool) }
    }
}

@Composable
private fun RecordedToolStep(call: ReplyToolCall, observedMs: Long?, query: String, index: Int, count: Int,
    modifier: Modifier, answerCard: @Composable (ReplyToolCall) -> Unit, openRecord: () -> Unit) {
    val asking = call.name == ASK_USER
    val resources = androidx.compose.ui.platform.LocalContext.current.resources
    val label = remember(call.name, call.arguments, LocalConfiguration.current) { call.stepTitle(resources) }
    val icon = remember(call.name, call.arguments) { replyToolIcon(call.name, call.arguments) }
    val shell = remember(call.name, call.result) { call.shellPreview() }
    TimelineStep(icon, label, query, index, count, modifier = modifier, status = stringResource(toolStatus(call.state)), observedMs = observedMs,
        showStatusWithTime = call.state != ToolCallState.Completed, detail = call.result.takeUnless { asking }, shell = shell,
        open = !asking && call.result != null, toggle = openRecord)
    if (asking) Box(Modifier.stepContinuation(index + 1 < count)) { answerCard(call) }
}

@Composable
private fun ChainFoldControl(expanded: Boolean, hidden: Int, toggle: () -> Unit) {
    val ink = if (LocalMessageStyle.current.tone == MessageTone.Dark) Color(0xFF91D0EE) else MaterialTheme.colorScheme.primary
    val state = stringResource(if (expanded) R.string.turn_expanded else R.string.turn_collapsed)
    val label = if (expanded) stringResource(R.string.turn_collapse_steps)
        else pluralStringResource(R.plurals.turn_show_steps, hidden, hidden)
    Row(Modifier.fillMaxWidth().clickable(interactionSource = null, indication = StepIndication, role = UiRole.Button, onClick = toggle)
        .semantics { stateDescription = state }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(stepColumnGap)) {
        Box(Modifier.width(stepIconColumn), contentAlignment = Alignment.Center) {
            Icon(painterResource(if (expanded) R.drawable.lucide_chevron_up else R.drawable.lucide_chevron_down),
                null, Modifier.size(16.dp), tint = ink)
        }
        Text(label, color = ink, style = MaterialTheme.typography.labelMedium)
    }
}

private fun DrawScope.stepAxisX(): Float {
    val inset = stepIconColumn.toPx() / 2
    return if (layoutDirection == LayoutDirection.Ltr) inset else size.width - inset
}

@Composable
private fun Modifier.stepContinuation(continues: Boolean): Modifier {
    if (!continues) return this
    val line = LocalContentColor.current.copy(alpha = .16f)
    return drawBehind {
        val x = stepAxisX()
        drawLine(line, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
    }
}

// Keep the Material focus and hover feedback on these rows while dropping only the press ripple.
private data object StepIndication : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource) = ripple().create(object : InteractionSource {
        override val interactions = interactionSource.interactions.filterNot { it is PressInteraction }
    })
}

@Composable
private fun chatMotionEnabled(): Boolean {
    val scale = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    return (scale?.scaleFactor ?: 1f) > 0f && ValueAnimator.areAnimatorsEnabled()
}

private val cardEasing = CubicBezierEasing(.2f, .8f, .2f, 1f)

@Composable
private fun ExpandingCardBody(visible: Boolean, content: @Composable () -> Unit) {
    if (chatMotionEnabled()) {
        AnimatedVisibility(visible, enter = expandVertically(tween(300, easing = cardEasing), expandFrom = Alignment.Top),
            exit = shrinkVertically(tween(300, easing = cardEasing), shrinkTowards = Alignment.Top)) { content() }
    } else if (visible) content()
}

@Composable
private fun TimelineStep(@DrawableRes icon: Int, label: String, query: String, index: Int, count: Int,
    status: String? = null, observedMs: Long? = null, showStatusWithTime: Boolean = false, detail: String? = null, shell: ShellPreview? = null,
    modifier: Modifier = Modifier, open: Boolean = false, toggle: (() -> Unit)? = null) {
    val ink = LocalContentColor.current
    val dark = LocalMessageStyle.current.tone == MessageTone.Dark
    val line = ink.copy(alpha = .16f)
    val state = stringResource(if (open) R.string.turn_expanded else R.string.turn_collapsed)
    val duration = observedMs?.let { stringResource(R.string.turn_step_seconds, BigDecimal.valueOf(it, 3)) }
    val rowState = when {
        status == null -> state
        duration != null -> stringResource(R.string.turn_step_duration, status, duration)
        else -> null
    }
    val interaction = if (toggle == null) Modifier else Modifier.clickable(
        interactionSource = null, indication = StepIndication, role = UiRole.Button,
        onClickLabel = if (status != null) stringResource(R.string.turn_tool_details) else null, onClick = toggle
    ).then(if (rowState != null) Modifier.semantics { stateDescription = rowState } else Modifier)
    Row(modifier.fillMaxWidth().drawBehind {
        val x = stepAxisX()
        val middle = size.height / 2
        val cut = stepNodeSize.toPx() / 2
        if (index > 0) drawLine(line, Offset(x, 0f), Offset(x, (middle - cut).coerceAtLeast(0f)), 1.dp.toPx())
        if (index + 1 < count) drawLine(line, Offset(x, (middle + cut).coerceAtMost(size.height)), Offset(x, size.height), 1.dp.toPx())
    }.then(interaction).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(stepColumnGap)) {
        Box(Modifier.size(width = stepIconColumn, height = stepNodeSize), contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), null, Modifier.size(14.dp), tint = ink.copy(alpha = .78f))
        }
        Text(highlighted(label, query), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
            color = ink, overflow = TextOverflow.Ellipsis, maxLines = 2)
        if (duration != null) {
            Column(horizontalAlignment = Alignment.End) {
                if (showStatusWithTime && status != null) Text(status, style = MaterialTheme.typography.labelSmall, color = ink)
                Text(duration, softWrap = false, style = MaterialTheme.typography.labelSmall, color = ink)
            }
        } else if (status != null) Text(status, style = MaterialTheme.typography.labelSmall,
            color = if (dark) ink else ink.copy(alpha = .65f))
        if (toggle != null) Icon(painterResource(if (status != null) R.drawable.lucide_chevron_right
            else if (open) R.drawable.lucide_chevron_up else R.drawable.lucide_chevron_down),
            null, Modifier.size(16.dp), tint = ink.copy(alpha = .55f))
    }
    ExpandingCardBody(open && detail != null) {
        if (detail == null) return@ExpandingCardBody
        Box(Modifier.fillMaxWidth().stepContinuation(index + 1 < count).padding(stepBodyPadding)) {
            val bodyInk = if (dark) Color(0xFFDCE2E5) else ink.copy(alpha = .8f)
            val previewAction = Modifier.fillMaxWidth().clickable(interactionSource = null, indication = StepIndication,
                role = UiRole.Button, onClickLabel = stringResource(R.string.turn_tool_details), onClick = { toggle?.invoke() })
            if (status == null) SelectionContainer {
                Text(highlighted(detail, query), Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall, color = bodyInk)
            } else if (shell != null) {
                Column(previewAction, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    shell.exitCode?.let { ShellExitLabel(it) }
                    shell.stdout?.let { stdout ->
                        val desc = stringResource(R.string.turn_shell_stdout)
                        Box(Modifier.fillMaxWidth().background(Color(0xFF1B2023), HubShapes.Small)
                            .semantics { stateDescription = desc }.padding(horizontal = 8.dp, vertical = 6.dp)) {
                            Text(highlighted(stdout, query), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp, lineHeight = 14.sp, color = Color(0xFFDCE2E5), maxLines = 8, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            } else {
                Text(highlighted(detail, query), previewAction, fontSize = 12.sp, lineHeight = 16.8.sp, letterSpacing = 0.sp,
                    color = if (dark) Color(0xFFBFE5F6) else bodyInk, maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun ReplyTranslationBody(chatId: String, msg: Message, query: String, translations: ReplyTranslations) {
    val runs = translations.progress.collectAsState()
    val run = remember(chatId, msg, runs) {
        derivedStateOf { runs.value[msg.id]?.takeIf { it.chatId == chatId && it.source === msg } }
    }.value
    val saved = msg.translation
    if (run == null && saved == null) return
    val language = run?.language ?: saved?.language.orEmpty()
    val value = run?.text ?: saved?.text.orEmpty()
    var expanded by rememberSaveable(msg.id, language, query) { mutableStateOf(true) }
    ChatTintedSurface(ChatSurface.Translation, Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }, verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(painterResource(R.drawable.lucide_languages), null, Modifier.size(18.dp))
                Text(stringResource(R.string.turn_translation_in, language), Modifier.weight(1f),
                    fontSize = 13.sp, fontWeight = MaterialTheme.typography.labelLarge.fontWeight)
                Icon(painterResource(if (expanded) R.drawable.lucide_chevron_up else R.drawable.lucide_chevron_down),
                    null, Modifier.size(14.dp))
            }
            if (run != null) TextButton(onClick = { translations.cancel(msg.id) }) {
                Text(stringResource(if (run.failed) android.R.string.ok else R.string.settings_cancel))
            }
            ExpandingCardBody(expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (run?.failed == true) Text(stringResource(R.string.turn_translation_failed), color = MaterialTheme.colorScheme.error)
                    else if (run != null && value.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (value.isNotBlank()) MarkdownBody(value, query, Modifier.fillMaxWidth(),
                        MaterialTheme.typography.bodyMedium.copy(fontSize = 15.5.sp, lineHeight = 21.7.sp, letterSpacing = 0.sp), chat = true)
                }
            }
        }
    }
}

@Composable
internal fun TranslationDialog(chatId: String, msg: Message, vm: HubViewModel, close: () -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    var language by rememberSaveable(chatId, msg.id) { mutableStateOf(msg.translation?.language ?: locale.displayLanguage) }
    val catalog by vm.providers.catalog.collectAsState()
    val entry = catalog.selectedEntry(Mode.Chat)?.takeIf { (_, provider) -> provider.chatProtocol() != null }
    val route = entry?.route
    val keyIssue = entry?.let { (model, provider) -> provider.chatKeyIssue(model, vm.providers.sessionKey(provider)) }
    val runs by vm.translations.progress.collectAsState()
    AlertDialog(onDismissRequest = close, title = { Text(stringResource(R.string.turn_translate)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(language, { if (it.length <= 80 && it.none(Char::isISOControl)) language = it }, singleLine = true,
                label = { Text(stringResource(R.string.turn_target_language)) })
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (choice in listOf("中文", "English", "日本語"))
                    AssistChip(onClick = { language = choice }, label = { Text(choice) })
            }
            if (route == null) Text(stringResource(R.string.turn_translation_model_needed), color = MaterialTheme.colorScheme.error)
            else Text(stringResource(R.string.turn_translation_model, entry.second.name, entry.first.name),
                style = MaterialTheme.typography.bodySmall)
            if (keyIssue != null) Text(keyIssue, color = MaterialTheme.colorScheme.error)
            if (msg.translation != null || runs[msg.id] != null) TextButton(onClick = { vm.translations.clear(chatId, msg); close() }) {
                Text(stringResource(R.string.turn_translation_clear))
            }
        } }, confirmButton = { TextButton(enabled = route != null && keyIssue == null && language.isNotBlank(), onClick = {
            if (route != null && vm.providers.catalog.value.selectedEntry(Mode.Chat)?.route == route)
                vm.translations.start(chatId, msg, language, route)
            close()
        }) { Text(stringResource(R.string.turn_translate)) } },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.settings_cancel)) } })
}
