package io.hydrion.hub.timeline

import io.hydrion.hub.model.CHAT_PROTOCOL_PARAMETER
import io.hydrion.hub.model.Generation
import io.hydrion.hub.model.Conversation
import io.hydrion.hub.model.Message
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.Role
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.responsesHistory
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject
import io.hydrion.hub.timeline.TimelineFact as F

private val threadName = Regex("[A-Za-z0-9_-]{1,128}")

private fun resolveThread(root: File, thread: String): File {
    require(threadName.matches(thread))
    val folder = File(root, thread)
    require(folder.canonicalFile == File(root.canonicalFile, thread))
    return folder
}

/** Internal opt-in. The normal app supplies no recorder or storage location. */
internal class PlainChatTimeline(
    private val root: File,
    val process: PlainChatProcess = PlainChatProcess.current,
    private val onWriteFailure: () -> Unit,
) {

    /** Resolve only within the explicitly injected isolation root. Call on the IO dispatcher. */
    fun threadDirectory(thread: String): File = resolveThread(root, thread)

    fun turn(chat: Conversation, reply: Message, history: List<Message>): PlainChatTurn? {
        val user = history.lastOrNull() ?: return null
        val route = reply.remoteModel ?: return null
        if (chat.mode != Mode.Chat || user.role != Role.User || user.id != reply.replyTo ||
            reply.imageInvocation != null || reply.parameters[CHAT_PROTOCOL_PARAMETER] != ChatProtocol.ResponsesHttp.name ||
            history.any { it.id in chat.versions || it.attachments.isNotEmpty() || it.toolCalls.isNotEmpty() || it.imageKeys.isNotEmpty() } ||
            !threadName.matches(chat.id)) return null
        val model = reply.parameters["model"] ?: return null
        return PlainChatTurn(root, chat.id, TimelineSettings(chat.assistantId, route.providerId, model),
            history, reply, process, onWriteFailure)
    }
}

internal class PlainChatTurn(
    private val root: File, private val thread: String, private val settings: TimelineSettings,
    private val history: List<Message>, reply: Message, private val process: PlainChatProcess,
    private val onWriteFailure: () -> Unit,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PlainChatTurn> {
        private val terminalTypes = setOf("response.completed", "response.failed", "response.incomplete")
        private val responseTypes = terminalTypes + setOf("response.created", "response.in_progress")
    }

    private val clockRun = process.incarnation
    private val journal = Mutex()
    private val checkpointText = mutableMapOf<String, String>()
    private var finalized = false
    private val user = history.last()
    private val acceptedElapsed = android.os.SystemClock.elapsedRealtime()
    private val createdAt = reply.createdAt
    private val turn = "turn:" + user.id
    private val generation = "generation:" + reply.id
    private val request = "request:" + reply.id
    private val attempt = "attempt:" + reply.id
    private val dispatch = "dispatch:" + reply.id
    private val response = "response:" + reply.id
    private val boundary = "input:" + user.id
    private var db: ThreadTimeline? = null
    private var disabled = false
    private var attempted = false
    private var sent = false
    private var providerId: String? = null
    private val openItems = mutableSetOf<String>()
    private val endedItems = mutableSetOf<String>()
    private var visibleText: ((String) -> String?)? = null
    private var providerEnd: Outcome? = null

    private fun observation(id: String, fact: F, origin: Origin = Origin.CLIENT) =
        Observation(id, fact, System.currentTimeMillis(), origin, clockRun = clockRun,
            elapsedMs = android.os.SystemClock.elapsedRealtime())

    /** Observation failures must never fail, retry or otherwise change a chat request. */
    private suspend fun record(block: suspend () -> Unit) {
        try { withContext(NonCancellable) { journal.withLock { if (!disabled && !finalized) block() } } } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { disabled = true; onWriteFailure() }
    }

    suspend fun begin() = record {
        withContext(Dispatchers.IO) {
            val folder = resolveThread(root, thread)
            db = if (folder.exists()) ThreadTimeline.open(folder, thread) else ThreadTimeline.create(root, thread, settings)
            val store = requireNotNull(db)
            check(store.threadId == thread)
            store.beginCapture(turn, process, listOf(
                Observation(turn, F.Turn, user.createdAt, clockRun = clockRun, elapsedMs = acceptedElapsed),
                Observation(generation, F.Generation(turn), createdAt),
                Observation(boundary, F.Input(generation, user.text), user.createdAt),
                Observation(request, F.Request(generation), createdAt),
            ))
        }
    }

    /** Sample normalized, identified text on the same cadence as the ordinary chat checkpoint. */
    suspend fun checkpoint() = withContext(Dispatchers.IO) {
        journal.withLock {
            val store = db ?: return@withLock
            if (disabled || finalized) return@withLock
            val changed = openItems.mapNotNull { id ->
                visibleText?.invoke(id)?.takeIf { it != checkpointText[id] }?.let { id to it }
            }.toMap()
            if (changed.isEmpty()) return@withLock
            try {
                store.checkpoint(turn, checkpointText, changed)
                checkpointText.putAll(changed)
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { onWriteFailure() }
        }
    }

    suspend fun connecting() = record {
        requireNotNull(db).append(listOf(observation(attempt, F.Attempt(generation))))
        attempted = true
    }

    /** Called after the HTTP output stream accepted the body. Only retain exact plain-text input slices. */
    suspend fun dispatched(body: JSONObject) = record {
        val store = requireNotNull(db)
        if (sent || body.optString("model") != settings.model || body.has("tools") || body.has("instructions")) return@record
        val input = body.optJSONArray("input") ?: return@record
        val sentAt = System.currentTimeMillis()
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val transcript = history.responsesHistory()
        val slices = mutableListOf<InputSlice>()
        if (input.length() != transcript.size) return@record
        for ((index, row) in transcript.withIndex()) {
            val actual = input.optJSONObject(index) ?: return@record
            val isUser = row.role == Role.User
            if (actual.optString("role") != (if (isUser) "user" else "assistant") || actual.opt("content") != row.text) return@record
            val owner = (if (isUser) "input:" else "generation:") + row.id
            val reference = store.sentTextReference(owner, isUser, row.text, row.status == Generation.Stopped) ?: return@record
            slices += InputSlice(reference, row.text)
        }
        val revision = store.registerSettings(settings)
        store.append(listOf(Observation(dispatch, F.Dispatch(request, attempt, revision, slices), sentAt,
            clockRun = clockRun, elapsedMs = elapsed)))
        sent = true
    }

    /** Consume the already parsed frame. No raw frame, headers or tool data is retained. */
    suspend fun frame(type: String, event: JSONObject, visibleText: (String) -> String?) {
        if (!sent || disabled || providerEnd != null) return
        if (type !in responseTypes && type != "response.output_item.added" && type != "response.output_item.done") return
        val payload = if (type in responseTypes) event.optJSONObject("response") else null
        val item = if (payload == null) event.optJSONObject("item") else null
        if (payload == null && item == null) return
        record {
            this.visibleText = visibleText
            val facts = mutableListOf<Observation>()
            val remote = payload?.opt("id") as? String
            if (remote != null) {
                if (providerId != null && providerId != remote) { disabled = true; return@record }
                if (providerId == null) {
                    facts += observation(response, F.Response(dispatch, remote), Origin.PROVIDER)
                    providerId = remote
                }
            }
            if (providerId == null) return@record
            fun itemFact(value: JSONObject, added: Boolean) {
                if (value.optString("type") != "message" || value.optString("role") != "assistant") return
                val id = value.opt("id") as? String ?: return
                val key = digest(id.toByteArray())
                if (added) {
                    facts += observation("begin:$generation:$key", F.ItemBegin(response, id, boundary, ItemType.TEXT), Origin.PROVIDER)
                    if (id !in endedItems) openItems.add(id)
                } else {
                    val outcome = when (value.optString("status")) {
                        "completed" -> Outcome.COMPLETED
                        "incomplete" -> Outcome.INTERRUPTED
                        "failed" -> Outcome.FAILED
                        else -> return
                    }
                    facts += observation("end:$generation:$key", F.ItemEnd(response, id, outcome,
                        visibleText = visibleText(id)), Origin.PROVIDER)
                    openItems.remove(id)
                    endedItems.add(id)
                }
            }
            if (item != null && type in setOf("response.output_item.added", "response.output_item.done")) {
                itemFact(item, type == "response.output_item.added")
            }
            if (payload != null && type in terminalTypes) {
                val outcome = when (if (type == "response.completed") payload.optString("status", "completed") else type.substringAfter('.')) {
                    "completed" -> Outcome.COMPLETED
                    "failed" -> Outcome.FAILED
                    "incomplete" -> Outcome.INTERRUPTED
                    else -> null
                }
                val output = payload.optJSONArray("output")
                if (output != null) for (i in 0 until output.length()) output.optJSONObject(i)?.let { itemFact(it, false) }
                if (outcome != null) {
                    val seconds = (payload.opt("completed_at") as? Number)?.takeIf { outcome == Outcome.COMPLETED }
                    val endedAt = seconds?.toString()?.toLongOrNull()?.takeIf { it in 0..Long.MAX_VALUE / 1000 }?.times(1000)
                    facts += observation("end:$response", F.EntityEnd(response, outcome, endedAt), Origin.PROVIDER)
                    providerEnd = outcome
                }
            }
            val terminal = providerEnd
            if (terminal != null) complete(requireNotNull(db), terminal, facts)
            else if (facts.isNotEmpty()) requireNotNull(db).append(facts)
        }
    }

    private suspend fun complete(store: ThreadTimeline, outcome: Outcome, facts: MutableList<Observation>) {
        // A completed response can omit individual item statuses. Leave those items open.
        if (outcome != Outcome.COMPLETED) for (id in openItems) {
            val partial = if (outcome == Outcome.CANCELLED) Outcome.CANCELLED else Outcome.INTERRUPTED
            facts += observation("local-end:$generation:" + digest(id.toByteArray()),
                F.ItemEnd(response, id, partial, visibleText = visibleText?.invoke(id)))
        }
        if (providerId != null && providerEnd == null) {
            facts += observation("local-end:$response", F.EntityEnd(response, outcome))
        }
        if (attempted) facts += observation("end:$attempt", F.EntityEnd(attempt, outcome))
        facts += observation("end:$generation", F.EntityEnd(generation, outcome))
        facts += observation("end:$turn", F.EntityEnd(turn, outcome))
        store.finishCapture(turn, facts)
        finalized = true
    }

    suspend fun finish(localOutcome: Outcome?) = withContext(NonCancellable + Dispatchers.IO) {
        try {
            record {
                val store = db ?: return@record
                val outcome = providerEnd ?: localOutcome ?: return@record
                complete(store, outcome, mutableListOf())
            }
        } finally {
            journal.withLock {
                try { db?.close() } catch (_: Exception) { onWriteFailure() }
                db = null
            }
        }
    }
}
