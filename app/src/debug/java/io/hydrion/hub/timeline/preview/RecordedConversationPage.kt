package io.hydrion.hub.timeline.preview

import android.content.res.Resources
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.hydrion.hub.R
import io.hydrion.hub.timeline.OutputOwner
import io.hydrion.hub.timeline.PlainChatTimeline
import io.hydrion.hub.timeline.ThreadTimeline
import io.hydrion.hub.ui.LocalThreadPageSearch
import io.hydrion.hub.ui.PageSearchItem
import java.nio.file.Files
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class RecordedPage(val at: Long, val first: String?, val last: String?, val cards: List<StoredTurnCard>)

/** Only a fresh visit may reconcile an abandoned capture before pinning its read horizon. */
internal suspend fun PlainChatTimeline.readPage(thread: String, at: Long?, before: Long, resources: Resources,
    zone: ZoneId, limit: Int = 16): RecordedPage = withContext(Dispatchers.IO) {
    val directory = threadDirectory(thread)
    if (at == null && Files.notExists(directory.toPath())) return@withContext RecordedPage(0, null, null, emptyList())
    StoredTurnPreview.open(directory, expectedThread = thread, readAt = at).use { snapshot ->
        if (at != null || !snapshot.needsRecovery(process)) return@withContext snapshot.readPage(before, limit, resources, zone)
    }
    ThreadTimeline.open(directory, thread).use { it.recoverCaptures(process) }
    StoredTurnPreview.open(directory, expectedThread = thread).use { it.readPage(before, limit, resources, zone) }
}

private suspend fun StoredTurnPreview.readPage(before: Long, limit: Int, resources: Resources, zone: ZoneId) =
    RecordedPage(at, firstId, lastId, page(before, true, limit, resources, zone))

@Composable
internal fun RecordedConversationPage(source: PlainChatTimeline, thread: String) = key(source, thread, LocalConfiguration.current) {
    val resources = LocalContext.current.resources
    val zone = remember { ZoneId.systemDefault() }
    val list = rememberLazyListState()
    var window by remember { mutableStateOf<RecordedPage?>(null) }
    var before by remember { mutableLongStateOf(Long.MAX_VALUE) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(before, retry) {
        loading = true
        failed = false
        val previous = window
        try {
            val page = source.readPage(thread, previous?.at, before, resources, zone)
            window = page.copy(cards = page.cards + previous?.cards.orEmpty())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            loading = false
        }
    }

    val cards = window?.cards.orEmpty()
    val hasEarlier = cards.isNotEmpty() && cards.first().turn.id != window?.first
    val search = LocalThreadPageSearch.current
    val index = remember(cards) {
        buildList {
            for (card in cards) {
                val turn = card.turn.id
                add(PageSearchItem(turn, "${card.title(resources)} ${card.labels.heading} ${card.labels.stamp}", turn))
                for (line in card.labels.lines) {
                    if (line.id !in card.generations) add(PageSearchItem(line.id, "${line.label} ${line.body}", turn))
                }
            }
        }
    }
    SideEffect { search?.publish(0, index) }
    val match = search?.current
    LaunchedEffect(match?.id, search?.visit, cards) {
        val target = match?.turn ?: return@LaunchedEffect
        val position = cards.indexOfFirst { it.turn.id == target }
        if (position >= 0 && list.layoutInfo.visibleItemsInfo.none { it.key == target }) list.scrollToItem(position)
    }
    Column(Modifier.fillMaxSize()) {
        if (hasEarlier && !failed) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { before = cards.first().turn.seq }, enabled = !loading) {
                    Text(stringResource(R.string.timeline_preview_older))
                }
                Text(stringResource(R.string.recorded_search_scope), style = MaterialTheme.typography.bodySmall)
            }
        }
        if (failed) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.recorded_unavailable))
                TextButton(onClick = { retry++ }) { Text(stringResource(R.string.env_retry)) }
            }
        } else if (cards.isEmpty()) {
            Text(stringResource(if (loading) R.string.panel_loading else R.string.recorded_empty), Modifier.padding(16.dp))
        }
        LazyColumn(Modifier.fillMaxSize().testTag("thread-timeline-list"), state = list,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 20.dp)) {
            items(cards, key = { it.turn.id }) { card ->
                val id = card.turn.id
                var expanded by rememberSaveable(id) { mutableStateOf(false) }
                var version by rememberSaveable(id) { mutableStateOf(card.recordedGeneration) }
                val hit = match?.takeIf { it.turn == id && it.id != id }
                if (hit != null) LaunchedEffect(hit.id, search.visit) {
                    version = card.generationForMatch(hit.id, version)
                    expanded = true
                }
                val current = liveOutputCard(source, thread, card, expanded, zone)
                RecordedTurnRow(current, expanded, version, first = id == window?.first, last = id == window?.last,
                    showRecordedStatus = true, onSelect = { version = card.generations[it] }, toggle = { expanded = !expanded })
            }
        }
    }
}

/** Only the expanded synthetic execution follows new batches. Pagination keeps its original horizon. */
@Composable
private fun liveOutputCard(source: PlainChatTimeline, thread: String, card: StoredTurnCard, expanded: Boolean,
    zone: ZoneId): StoredTurnCard {
    if (!expanded || card.outcome != null || source.observedOutputTool != OUTPUT_FIXTURE_TOOL ||
        card.labels.heading !in outputFixturePrompts) return card
    val resources = LocalContext.current.resources
    val id = card.turn.id
    val owner = OutputOwner(thread, id)
    var live by remember(card) { mutableStateOf(card) }
    var readFailed by remember(card) { mutableStateOf(false) }
    LaunchedEffect(source, card) {
        try {
            var durable = card
            var lastRead: Long? = null
            source.liveOutput.map { it[owner] }
                .distinctUntilChanged().collect { active ->
                    if (active == null || lastRead != active.at) {
                        durable = withContext(Dispatchers.IO) {
                            StoredTurnPreview.open(source.threadDirectory(thread), expectedThread = thread,
                                readAt = active?.at).use { it.windowAt(id, 1, resources, zone).single() }
                        }
                        lastRead = active?.at
                    }
                    live = if (active == null || active.pending.isEmpty()) durable else {
                        val lines = durable.labels.lines.map { line ->
                            val call = line.call
                            if (line.id == active.proposal && call != null)
                                line.copy(call = call.copy(output = call.output + active.pending, pending = true)) else line
                        }
                        durable.copy(labels = durable.labels.copy(lines = lines))
                    }
                }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            readFailed = true
        }
    }
    if (readFailed) Text(stringResource(R.string.recorded_unavailable))
    return live
}
