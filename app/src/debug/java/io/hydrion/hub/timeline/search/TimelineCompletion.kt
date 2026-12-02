package io.hydrion.hub.timeline.search

import java.time.ZoneOffset

internal data class QueryCompletion(val start: Int, val end: Int, val text: String) {
    fun applyTo(input: String) = input.replaceRange(start, end, text)
}

/** Only an explicit choice edits the token underneath the caret. Quotes and surrounding syntax are preserved. */
internal fun timelineCompletions(input: String, caret: Int, scope: TimelineReadScope): List<QueryCompletion> {
    if (input.length > maxQueryLength || caret !in 0..input.length) return emptyList()
    var start = caret
    var end = caret
    var pos = 0
    while (pos < input.length) {
        if (input[pos].isWhitespace() || input[pos] in "()") { pos++; continue }
        val tokenStart = pos
        var quoted = false
        while (pos < input.length) {
            val c = input[pos]
            if (!quoted && (c.isWhitespace() || c in "()")) break
            pos++
            if (quoted && c == '\\' && pos < input.length) pos++
            else if (c == '"') quoted = !quoted
        }
        if (caret in tokenStart..pos) {
            start = if (input[tokenStart] == '-') tokenStart + 1 else tokenStart
            end = pos
            break
        }
    }
    if (caret < start || '"' in input.substring(start, end)) return emptyList()
    val prefix = input.substring(start, caret)
    val colon = prefix.indexOf(':')
    val candidates = if (colon < 0) {
        val named = Filter.named(prefix)
        val keys = Filter.entries.filter { it.key.startsWith(prefix, true) || it == named }.map { it.key + ":" }
        if (start > 0 && input[start - 1].isWhitespace()) keys + listOf("AND", "OR").filter { it.startsWith(prefix, true) }
        else keys
    } else {
        val spelling = prefix.substring(0, colon)
        val field = Filter.named(spelling) ?: return emptyList()
        val fragment = prefix.substring(colon + 1)
        val values = when (field) {
            Filter.ERROR -> listOf("api", "internal")
            Filter.THREAD -> scope.defaults.map { it.toString() }.sorted() + if (scope.crossThreadRequests) listOf("all") else emptyList()
            else -> field.values
        }
        if (values.isEmpty() && !spelling.equals(field.key, true)) {
            listOf(field.key + input.substring(start + colon, end))
        } else {
            val aliases = field.aliases.filterKeys { it.startsWith(fragment, true) }.values
            values.filter { it.startsWith(fragment, true) || it in aliases }.map { field.key + ":" + it }
        }
    }
    val current = input.substring(start, end)
    val sortAllowed by lazy {
        val example = input.replaceRange(start, end, "sort:time-asc")
        (parseTimelineQuery(example, ZoneOffset.UTC) as? ParsedQuery.Invalid)?.issue != QueryIssue.SORT
    }
    val fieldAllowed by lazy {
        // The next keyword may still be unwritten. Check the placement of the qualifier itself.
        val example = input.replaceRange(start, end, "in:text keyword:sample")
        (parseTimelineQuery(example, ZoneOffset.UTC) as? ParsedQuery.Invalid)?.issue != QueryIssue.FIELD
    }
    return candidates.filter { it != current && (!it.startsWith("sort:") || sortAllowed) && (!it.startsWith("in:") || fieldAllowed) }
        .map { QueryCompletion(start, end, it) }
}
