package io.hydrion.hub.timeline.search

import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/** One observed object or event. A UI row can represent more than one such record. */
internal data class SearchRecord(
    val thread: UUID, val turnKey: String, val target: String, val layer: String, val number: Long,
    val turn: Long, val generation: Long? = null, val attempt: Long? = null,
    val time: Instant? = null, val label: String = "", val content: String = "",
    val type: String? = null, val from: String? = null, val state: String? = null, val phase: String? = null,
    val httpCode: Int? = null, val exitCode: Int? = null, val error: RecordedError? = null,
    // Set when the observed fact is presented on another object's row.
    val sourceId: String? = null,
)

internal data class RecordedError(val source: Source, val identifier: String?) {
    enum class Source { API, INTERNAL }
}

/** The caller supplies grants from its trusted entry point. Queries cannot construct grants. */
internal class TimelineReadScope private constructor(
    val defaults: Set<UUID>, val granted: Set<UUID>, val crossThreadRequests: Boolean,
) {
    companion object {
        fun current(thread: UUID) = TimelineReadScope(setOf(thread), setOf(thread), false)
        fun granted(defaults: Set<UUID>, granted: Set<UUID>, allowAll: Boolean = true): TimelineReadScope {
            require(granted.containsAll(defaults))
            return TimelineReadScope(defaults.toSet(), granted.toSet(), allowAll)
        }
    }
}

internal fun interface TimelineSearchSource {
    /** Called separately for each permitted thread after scope resolution. Return a stable display order. */
    fun read(thread: UUID): List<SearchRecord>
}

internal data class QueryResults(val hits: List<SearchRecord> = emptyList(), val issue: QueryIssue? = null)

private fun Expression.Test.onThread(thread: UUID) = value == "all" || value == thread.toString()

private fun Expression.mayMatchThread(thread: UUID): Boolean = when (this) {
    is Expression.Test -> filter != Filter.THREAD || onThread(thread)
    is Expression.Exclude -> term.filter != Filter.THREAD || !term.onThread(thread)
    is Expression.All -> terms.all { it.mayMatchThread(thread) }
    is Expression.AnyOf -> terms.any { it.mayMatchThread(thread) }
}

private fun Expression.collectRequestedThreads(values: MutableSet<String>) {
    when (this) {
        is Expression.Test -> if (filter == Filter.THREAD) values += value
        is Expression.Exclude -> Unit
        is Expression.All -> terms.forEach { it.collectRequestedThreads(values) }
        is Expression.AnyOf -> terms.forEach { it.collectRequestedThreads(values) }
    }
}

private fun TimelineReadScope.resolve(expression: Expression): List<UUID>? {
    val requested = mutableSetOf<String>()
    expression.collectRequestedThreads(requested)
    val candidates = defaults.toMutableSet()
    for (value in requested) {
        if (value == "all") {
            if (!crossThreadRequests) return null
            candidates += granted
        } else {
            val id = UUID.fromString(value)
            if (id !in granted) return null
            candidates += id
        }
    }
    return candidates.filter(expression::mayMatchThread).sortedBy(UUID::toString)
}

private fun Expression.Test.matches(row: SearchRecord, zone: ZoneId): Boolean = when (filter) {
    Filter.OBJECT -> row.layer == value
    Filter.TYPE -> row.type == value
    Filter.FROM -> row.from == value
    Filter.STATE -> row.state == value
    Filter.PHASE -> row.phase == value
    Filter.KEYWORD -> if (value.all(Char::isDigit)) row.content.contains(value)
        else (row.label + " " + row.content).contains(value, ignoreCase = true)
    Filter.ID -> row.number == number
    Filter.TURN -> row.turn == number
    Filter.GENERATION -> row.generation == number
    Filter.ATTEMPT -> row.attempt == number
    Filter.CODE -> row.httpCode?.toLong() == number
    Filter.EXIT -> row.exitCode?.toLong() == number
    Filter.ERROR -> row.error?.let { it.source.name.equals(value, true) || it.identifier.equals(value, true) } == true
    Filter.THREAD -> onThread(row.thread)
    Filter.BEFORE, Filter.AFTER -> row.time?.let { time ->
        val comparison = if (day != null) time.atZone(zone).toLocalDate().compareTo(day) else time.compareTo(instant!!)
        if (filter == Filter.BEFORE) comparison < 0 else comparison > 0
    } == true
    Filter.SORT -> error("Sort is not a predicate")
}

private fun Expression.matches(row: SearchRecord, zone: ZoneId): Boolean = when (this) {
    is Expression.Test -> this.matches(row, zone)
    is Expression.Exclude -> !term.matches(row, zone)
    is Expression.All -> terms.all { it.matches(row, zone) }
    is Expression.AnyOf -> terms.any { it.matches(row, zone) }
}

internal class TimelineSearch(private val scope: TimelineReadScope, private val source: TimelineSearchSource, private val zone: ZoneId) {
    fun total(): Int = scope.defaults.sumOf { thread ->
        source.read(thread).asSequence().filter { it.thread == thread }.map { it.target }.distinct().count()
    }

    fun find(raw: String): QueryResults {
        if (raw.isBlank()) return QueryResults()
        val parsed = parseTimelineQuery(raw, zone)
        if (parsed is ParsedQuery.Invalid) return QueryResults(issue = parsed.issue)
        val result = facts((parsed as ParsedQuery.Valid).query)
        // Multiple observations of one step share one navigation target in the UI.
        return result.copy(hits = result.hits.distinctBy { it.thread to it.target })
    }

    /** Authorize the parsed expression before reading any partition. Preserve individual observed facts. */
    fun facts(query: TimelineQuery): QueryResults {
        val threads = scope.resolve(query.expression) ?: return QueryResults(issue = QueryIssue.SCOPE)
        val matched = threads.flatMap { thread ->
            source.read(thread).filter { it.thread == thread && query.expression.matches(it, query.zone) }
        }
        val ordered = if (query.order == null) matched else {
            val times = if (query.order == TimeOrder.ASC) naturalOrder<Instant>() else reverseOrder<Instant>()
            matched.sortedWith(compareBy<SearchRecord, Instant?>(nullsLast(times)) { it.time }
                .thenBy { it.thread.toString() }.thenBy { it.turn }.thenBy { it.target }.thenBy { it.number })
        }
        return QueryResults(ordered)
    }
}
