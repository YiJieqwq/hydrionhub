package io.hydrion.hub.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity

internal data class PageSearchItem(val id: String, val text: String, val turn: String? = null)
internal data class PageSearchResults(val items: List<PageSearchItem>, val issue: String? = null)

/** Contains labels from the page the user can browse. Never stored in conversation history. */
@Stable
internal class ThreadPageSearch(value: TextFieldValue = TextFieldValue(), preferred: String? = null,
    private val resolve: ((String) -> PageSearchResults)? = null) {
    var input by mutableStateOf(value)
        private set
    var focused by mutableStateOf(false)
    private var preferred by mutableStateOf(preferred)
    var visit by mutableIntStateOf(0)
        private set
    private val sections = mutableStateMapOf<Int, List<PageSearchItem>>()
    val items by derivedStateOf { sections.keys.sorted().flatMap { sections[it].orEmpty() } }
    val needle by derivedStateOf { input.text.trim() }
    private val resolved by derivedStateOf { if (needle.isEmpty()) null else resolve?.invoke(needle) }
    val issue get() = resolved?.issue
    val matches by derivedStateOf {
        resolved?.items ?: if (needle.isEmpty()) emptyList() else items.filter { it.text.contains(needle, ignoreCase = true) }
    }
    val position by derivedStateOf { if (matches.isEmpty()) -1 else matches.indexOfFirst { it.id == this.preferred }.coerceAtLeast(0) }
    val current by derivedStateOf { matches.getOrNull(position) }

    fun publish(section: Int, updated: List<PageSearchItem>) {
        if (sections[section] == updated) return
        val selected = current?.id
        sections[section] = updated
        if (selected != null) preferred = selected
    }
    fun edit(value: TextFieldValue) {
        if (input.text != value.text) preferred = null
        input = value
    }
    fun step(delta: Int) {
        if (matches.isNotEmpty()) {
            preferred = matches[Math.floorMod(position + delta, matches.size)].id
            visit++
        }
    }

    companion object {
        fun saver(resolve: ((String) -> PageSearchResults)?) = listSaver<ThreadPageSearch, Any>(
            save = { listOf(it.input.text, it.input.selection.start, it.input.selection.end, it.preferred.orEmpty()) },
            restore = { ThreadPageSearch(TextFieldValue(it[0] as String, TextRange(it[1] as Int, it[2] as Int)),
                (it[3] as String).ifEmpty { null }, resolve) },
        )
    }
}

@Composable
internal fun rememberThreadPageSearch(resolve: ((String) -> PageSearchResults)? = null) =
    rememberSaveable(resolve, saver = remember(resolve) { ThreadPageSearch.saver(resolve) }) { ThreadPageSearch(resolve = resolve) }

internal val LocalThreadPageSearch = compositionLocalOf<ThreadPageSearch?> { null }
internal val LocalFollowPageSearch = compositionLocalOf { true }
internal val LocalSearchHitBounds = compositionLocalOf<((Int) -> Rect)?> { null }

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Modifier.pageSearchTarget(id: String): Modifier {
    val search = LocalThreadPageSearch.current ?: return this
    if (search.current?.id != id) return this
    val requester = remember(id) { BringIntoViewRequester() }
    var height by remember(id) { mutableIntStateOf(0) }
    val topBand = with(LocalDensity.current) { 40.dp.toPx() }
    val follow = LocalFollowPageSearch.current
    val hitBounds = LocalSearchHitBounds.current
    LaunchedEffect(requester, height, follow, search.needle, search.visit, hitBounds) {
        if (height > 0 && follow) requester.bringIntoView(hitBounds?.invoke(height) ?: Rect(0f, 0f, 1f, topBand))
    }
    return this.bringIntoViewRequester(requester).onPlaced { height = if (hitBounds == null) 1 else it.size.height }
        .testTag("page-match:$id")
        .semantics { selected = true }.background(MaterialTheme.colorScheme.primary.copy(alpha = .16f))
}
