package io.hydrion.hub.model

import org.json.JSONArray
import org.json.JSONObject

/** Local text approximation, independent of the selected model's tokenizer. */
internal fun estimateTextTokens(text: String): Long {
    var tokens = 0L
    var latinRun = 0
    var spaces = 0
    var index = 0
    while (index < text.length) {
        val point = text.codePointAt(index)
        index += Character.charCount(point)
        if (point in 'a'.code..'z'.code || point in 'A'.code..'Z'.code || point in '0'.code..'9'.code) {
            if (latinRun++ % 4 == 0) tokens++
            spaces = 0
        } else if (point == ' '.code) {
            latinRun = 0
            if (++spaces % 4 == 0 || index == 1) tokens++
        } else {
            latinRun = 0
            spaces = 0
            // Count Han, kana and Hangul as individual characters. A supplementary
            // pictograph can span multiple tokens, but never count its UTF-16 halves.
            tokens += if (point in 0x1F000..0x1FAFF) 2 else 1
        }
    }
    return tokens
}

internal fun Message.visibleTextTokens(): Long {
    val tools = if (toolCalls.isEmpty()) estimateTextTokens(tool.orEmpty()) else toolCalls.sumOf { call ->
        estimateTextTokens(call.name) + estimateTextTokens(call.arguments.orEmpty()) + estimateTextTokens(call.result.orEmpty())
    }
    return estimateTextTokens(text) + estimateTextTokens(thought) + tools
}

internal data class RequestInputEstimate(val messages: Long, val system: Long, val tools: Long) {
    val total get() = messages + system + tools
}

/** Read only model input fields of the already assembled request. Never read headers, encode
 * images as text or guess a price for opaque input. Unknown is preferable to a partial total. */
internal fun estimateRequestInput(body: JSONObject, completions: Boolean): RequestInputEstimate? {
    val transcript = body.optJSONArray(if (completions) "messages" else "input") ?: return null
    val counter = WireTextCounter()
    var messages = 0L
    var system = if (body.isNull("instructions")) 0L else counter.count(body.opt("instructions")) ?: return null
    for (i in 0 until transcript.length()) {
        val item = transcript.optJSONObject(i) ?: return null
        val count = counter.count(item) ?: return null
        if ((item.opt("role") as? String) in systemRoles) system += count else messages += count
    }
    val schemas = body.optJSONArray("tools")
    if (schemas == null && !body.isNull("tools")) return null
    val tools = if (schemas == null || schemas.length() == 0) 0L else counter.count(schemas) ?: return null
    return RequestInputEstimate(messages, system, tools)
}

private val systemRoles = setOf("system", "developer")
private val mediaTypes = setOf("image_url", "input_image", "input_file", "input_audio", "compaction")

private class WireTextCounter {
    private var charsLeft = 1_000_000
    private var nodesLeft = 32_768

    fun count(value: Any?, depth: Int = 0): Long? {
        if (depth > 32 || --nodesLeft < 0) return null
        return when (value) {
            is String -> {
                if (value.length > charsLeft) return null
                charsLeft -= value.length
                estimateTextTokens(value)
            }
            is JSONArray -> {
                var tokens = 1L
                for (i in 0 until value.length()) tokens += count(value.opt(i), depth + 1) ?: return null
                tokens
            }
            is JSONObject -> {
                if ((value.opt("type") as? String) in mediaTypes || !value.isNull("encrypted_content")) return null
                var tokens = 1L
                for (name in value.keys()) {
                    tokens += count(name, depth + 1) ?: return null
                    tokens += count(value.opt(name), depth + 1) ?: return null
                }
                tokens
            }
            else -> 1L
        }
    }
}
