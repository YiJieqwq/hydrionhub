package io.hydrion.hub.model

import io.hydrion.hub.provider.ChatProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal data class RequestInput(val model: String, val estimate: RequestInputEstimate? = null, val reported: Long? = null)

/** One generation owns this observer. A tool continuation replaces the last wire reading.
 * Only counts survive transport, and only while this revision is still available in memory. */
internal class RequestInputMeter(reply: Message) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RequestInputMeter>

    private val replyId = reply.id
    private var row = WeakReference(reply)
    private var timing: ReplyTiming? = null

    // A translation copies the row but retains this attempt's timing object. A retry or a
    // different selected version can have both the same logical id and the same timestamp.
    fun matches(message: Message?): Boolean = message != null &&
        (row.get() === message || message.id == replyId && timing != null && message.timing === timing)

    fun finished(reply: Message) {
        row = WeakReference(reply)
        timing = reply.timing
    }

    private val mutable = MutableStateFlow<RequestInput?>(null)
    val reading = mutable.asStateFlow()

    fun record(input: RequestInput) { mutable.value = input }
}

internal fun ChatStream.withInputMeter(): ChatStream = { protocol, request, reply ->
    flow {
        val meter = currentCoroutineContext()[RequestInputMeter]
        if (meter == null) {
            emitAll(this@withInputMeter(protocol, request, reply))
        } else {
            var input = RequestInput(request.body.optString("model"))
            meter.record(input)
            val estimate = withContext(Dispatchers.Default) {
                estimateRequestInput(request.body, completions = protocol == ChatProtocol.ChatCompletionsHttp)
            }
            input = input.copy(estimate = estimate)
            meter.record(input)
            this@withInputMeter(protocol, request, reply).collect { part ->
                val reported = part.usage?.inputTokens
                if (reported != null && reported >= 0 && reported != input.reported) {
                    input = input.copy(reported = reported)
                    meter.record(input)
                }
                emit(part)
            }
        }
    }
}
