package io.hydrion.hub.ui.messages

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hydrion.hub.R
import io.hydrion.hub.ui.theme.HubShapes
import java.text.NumberFormat

@Composable
internal fun replyUsagePercent(value: Double): String {
    val locale = LocalConfiguration.current.locales[0]
    return remember(locale, value) {
        NumberFormat.getPercentInstance(locale).apply { maximumFractionDigits = 1 }.format(value)
    }
}

@Composable
internal fun ReplyUsagePanel(usage: ReplyUsageReading) {
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.surface.luminance() < .5f
    val inputColor = if (dark) Color(0xFFACC8F9) else Color(0xFF415E92)
    val outputColor = if (dark) Color(0xFFE2B6E8) else Color(0xFF885292)
    val secondary = scheme.onSurface.copy(alpha = .3f)
    val unrecorded = stringResource(R.string.thread_not_recorded)
    val config = LocalConfiguration.current
    Surface(modifier = Modifier.testTag("turn-usage-panel"), shape = HubShapes.Small,
        color = scheme.surface, shadowElevation = 4.dp) {
        Column(Modifier.widthIn(max = (config.screenWidthDp - 16).coerceAtLeast(1).dp).width(246.dp)
            .heightIn(max = (config.screenHeightDp - 16).coerceAtLeast(1).dp)
            .verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            UsageValue(R.string.turn_total, count(usage.total), strong = true)
            val measured = usage.windowUsed
            val context = if (usage.input.total == null && usage.window == null) unrecorded else {
                val ratio = stringResource(R.string.context_used_of,
                    usage.input.total?.let { formatBriefTokenCount(it) } ?: "—",
                    usage.window?.let { formatBriefTokenCount(it.toLong()) } ?: "—")
                if (measured == null) ratio else stringResource(R.string.context_used_share, ratio, replyUsagePercent(measured))
            }
            UsageValue(R.string.thread_context, context)

            UsageValue(R.string.turn_input, count(usage.input.total), strong = true)
            usage.input.fraction?.let { InputCacheBar(it, inputColor, secondary) }
            UsageBreakdown(usage.input, R.string.turn_cached, R.string.turn_uncached, inputColor, secondary)
            UsageValue(R.string.turn_output, count(usage.output.total), strong = true)
            UsageBreakdown(usage.output, R.string.turn_reasoning,
                if (usage.textOnly) R.string.turn_usage_reply_text else R.string.turn_usage_other_output,
                outputColor, secondary)

            HorizontalDivider(Modifier.padding(vertical = 2.dp), color = scheme.outlineVariant)
            UsageValue(R.string.turn_elapsed, usage.durationMs?.let { localizedDuration(it) } ?: unrecorded)
            UsageValue(R.string.turn_tps, usage.tokensPerSecond?.let { stringResource(R.string.turn_tps_value, it) } ?: unrecorded)
            UsageValue(R.string.turn_first_response, usage.firstResponseMs?.let { localizedDuration(it) } ?: unrecorded)
        }
    }
}

@Composable
private fun count(value: Long?) = value?.toString() ?: stringResource(R.string.context_usage_not_reported)

@Composable
private fun UsageBreakdown(partition: UsagePartition, firstLabel: Int, secondLabel: Int,
    color: Color, secondary: Color) {
    UsageValue(firstLabel, count(partition.subset), dot = color, share = partition.fraction)
    UsageValue(secondLabel, count(partition.remainder), dot = secondary, share = partition.fraction?.let { 1.0 - it })
}

@Composable
private fun InputCacheBar(hitFraction: Double, hitColor: Color, missColor: Color) {
    val label = stringResource(R.string.turn_cached)
    Canvas(Modifier.fillMaxWidth().height(8.dp).testTag("usage-input-bar")
        .progressSemantics(hitFraction.toFloat()).semantics { contentDescription = label }) {
        // Reserve the gap from the whole track so the two painted lengths keep their ratio.
        val gap = minOf(2.dp.toPx(), (size.width * minOf(hitFraction, 1.0 - hitFraction)).toFloat())
        val available = size.width - gap
        fun segment(fraction: Double, color: Color, atStart: Boolean) {
            val width = (available * fraction).toFloat()
            if (width <= 0f) return
            val left = if (atStart == (layoutDirection == LayoutDirection.Ltr)) 0f else size.width - width
            drawRoundRect(color, topLeft = Offset(left, 0f), size = Size(width, size.height),
                cornerRadius = CornerRadius(minOf(width, size.height) / 2f))
        }
        segment(hitFraction, hitColor, atStart = true)
        segment(1.0 - hitFraction, missColor, atStart = false)
    }
}

@Composable
private fun UsageValue(label: Int, value: String, strong: Boolean = false, dot: Color? = null, share: Double? = null) {
    val ink = MaterialTheme.colorScheme.onSurface
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (dot != null) Box(Modifier.size(6.dp).background(dot, CircleShape))
        Text(stringResource(label), Modifier.weight(1f), color = ink.copy(alpha = if (strong) 1f else .78f),
            fontSize = 12.sp, lineHeight = 15.sp, letterSpacing = 0.sp,
            fontWeight = if (strong) FontWeight.Medium else FontWeight.Normal)
        share?.let { Text(replyUsagePercent(it), color = ink.copy(alpha = .65f), fontSize = 11.sp,
            lineHeight = 15.sp, letterSpacing = 0.sp) }
        Text(value, color = ink, fontSize = 12.sp, lineHeight = 15.sp, letterSpacing = 0.sp)
    }
}
