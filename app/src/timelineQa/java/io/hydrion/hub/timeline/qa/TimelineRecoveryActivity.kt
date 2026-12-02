package io.hydrion.hub.timeline.qa

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.Mode
import io.hydrion.hub.model.ResponsesTransport
import io.hydrion.hub.provider.ChatProtocol
import io.hydrion.hub.provider.Provider
import io.hydrion.hub.provider.ProviderModel
import io.hydrion.hub.provider.externalModelId
import io.hydrion.hub.timeline.PlainChatTimeline
import io.hydrion.hub.ui.HydrionApp
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.HttpURLConnection
import java.util.concurrent.CountDownLatch
import org.json.JSONArray
import org.json.JSONObject

/** Launchable only in the isolated QA package. All Responses traffic terminates in memory. */
class TimelineRecoveryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val root = File(noBackupFilesDir, "qa-threads").apply { check(isDirectory || mkdir()) }
                val recorder = PlainChatTimeline(root) { android.util.Log.w("TimelineQA", "Fixture journal write failed") }
                val model = ProviderModel("timeline-text", "Timeline fixture")
                val transport = fixtureTransport()
                return HubViewModel(application, recorder) { protocol, request, reply ->
                    check(protocol == ChatProtocol.ResponsesHttp && request.body.getString("model") == model.externalModelId)
                    transport.stream(request, reply)
                }.also {
                    it.providers.save(Provider("timeline-fixture", Mode.Chat, "Timeline fixture", ChatProtocol.ResponsesHttp.label,
                        "https://fixture.invalid/v1", listOf(model)), "synthetic", model.id)
                } as T
            }
        }
        ViewModelProvider(this, factory)[HubViewModel::class.java]
        setContent { HydrionApp() }
    }

    private fun fixtureTransport() = ResponsesTransport { url ->
        check(url.host == "fixture.invalid")
        object : HttpURLConnection(url) {
            private val request = ByteArrayOutputStream()
            private val stopped = CountDownLatch(1)
            override fun connect() = Unit
            override fun disconnect() = stopped.countDown()
            override fun usingProxy() = false
            override fun getOutputStream() = request
            override fun getResponseCode() = 200
            override fun getContentType() = "text/event-stream"
            override fun getInputStream(): InputStream {
                val inputs = JSONObject(request.toString("UTF-8")).getJSONArray("input")
                val hold = inputs.getJSONObject(inputs.length() - 1).optString("content") == "hold"
                val body = if (hold) "Saved partial text." else "Completed fixture text."
                val item = JSONObject().put("id", "text").put("type", "message").put("role", "assistant")
                fun frame(type: String, key: String, value: Any) =
                    "data: " + JSONObject().put("type", type).put(key, value).put("output_index", 0) + "\n\n"
                val data = buildString {
                    append(frame("response.created", "response", JSONObject().put("id", "fixture-response")))
                    append(frame("response.output_item.added", "item", item))
                    append(frame("response.output_text.delta", "delta", body))
                    if (!hold) {
                        val content = JSONArray().put(JSONObject().put("type", "output_text").put("text", body))
                        append(frame("response.output_item.done", "item", item.put("status", "completed").put("content", content)))
                        append(frame("response.completed", "response", JSONObject().put("id", "fixture-response").put("status", "completed")))
                    }
                }.byteInputStream()
                if (!hold) return data
                return SequenceInputStream(data, object : InputStream() {
                    override fun read(): Int { stopped.await(); return -1 }
                })
            }
        }
    }
}
