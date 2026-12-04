package io.hydrion.hub.ui.messages

import io.hydrion.hub.model.Generation
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.ReplyStep
import io.hydrion.hub.model.RequestTimeline
import io.hydrion.hub.ui.chrome.recordedWindow

internal data class UsagePartition(val total: Long?, val subset: Long?) {
    val remainder: Long? get() = if (total != null && subset != null && subset <= total) total - subset else null
    val fraction: Double? get() = if (remainder != null && total != null && total > 0) subset!!.toDouble() / total else null
}

internal data class ReplyUsageReading(
    val total: Long?, val input: UsagePartition, val output: UsagePartition,
    val window: Int?, val textOnly: Boolean, val durationMs: Long?, val firstResponseMs: Long?,
    val tokensPerSecond: Double?,
) {
    val inputShareOfTotal: Double? get() {
        val inputCount = input.total ?: return null
        val outputCount = output.total ?: return null
        return total?.takeIf { it > 0 && inputCount <= it && it - inputCount == outputCount }
            ?.let { inputCount.toDouble() / it }
    }
    val windowUsed: Double? get() = window?.let { input.total?.toDouble()?.div(it) }
}

internal fun replyUsageReading(msg: Message): ReplyUsageReading? {
    // On interruption a continuation's last snapshot may still hold its predecessor's receipt.
    val interrupted = msg.status == Generation.Stopped || msg.status == Generation.Error
    val ambiguousReceipt = interrupted && (msg.toolCalls.isNotEmpty() || msg.requestTimeline.size > 1)
    val usage = msg.reportedUsage.takeUnless { ambiguousReceipt }
    val input = UsagePartition(usage?.inputTokens.validCount(), usage?.cachedInputTokens.validCount())
    val output = UsagePartition(usage?.outputTokens.validCount(), usage?.reasoningTokens.validCount())
    val total = usage?.contextTokens ?: msg.totalTokens.takeUnless { ambiguousReceipt }.validCount()
    val latest = msg.requestTimeline.lastOrNull()
    val wireDuration = latest?.intervalTo(latest.endedMs)
    val duration = if (latest == null) msg.timing?.elapsedMs.validCount() else wireDuration
    val firstResponse = msg.firstRecordedResponse()
    val hasTiming = duration != null || firstResponse != null ||
        msg.timing?.firstTokenMs != null || msg.timing?.firstBodyMs != null
    if (total == null && input.total == null && input.subset == null && output.total == null &&
        output.subset == null && !hasTiming) return null
    // Legacy whole-generation elapsed can include a user's wait and multiple requests.
    val speedDuration = wireDuration ?: duration.takeIf { latest == null && msg.toolCalls.isEmpty() }
    val speed = if (speedDuration != null && speedDuration > 0 && output.total != null)
        output.total * 1000.0 / speedDuration else null
    val textOnly = msg.toolCalls.isEmpty() && msg.imageInvocation == null && msg.imageKeys.isEmpty()
    return ReplyUsageReading(total, input, output, msg.recordedWindow(), textOnly, duration, firstResponse, speed)
}

private fun Long?.validCount() = this?.takeIf { it >= 0 }
private fun RequestTimeline.intervalTo(end: Long?): Long? =
    end?.takeIf { startedMs >= 0 && it >= startedMs }?.minus(startedMs)

private fun Message.firstRecordedResponse(): Long? {
    // Wire.observe timestamps nonblank text and tool proposals; it does not timestamp reasoning.
    // Across requests the persisted reasoning/body/slot lists are joined at reply level.
    val request = requestTimeline.singleOrNull()?.takeIf { it.number == 1 && it.endedMs != null } ?: return null
    if (status != Generation.Completed || thought.isNotEmpty() || replySteps.any { it is ReplyStep.Thought } ||
        (reportedUsage?.reasoningTokens ?: 0) > 0 || imageInvocation != null || imageKeys.isNotEmpty()) return null
    if (text.isNotBlank() != (request.firstBodyMs != null) ||
        toolCalls.any { it.slot == null } || toolCalls.size != request.toolMs.size) return null
    val first = listOfNotNull(request.firstBodyMs, request.toolMs.minOrNull()).minOrNull()
    return request.intervalTo(first?.takeIf { it <= request.endedMs!! })
}
