package io.hydrion.hub.model

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.lifecycle.viewmodel.compose.viewModel
import io.hydrion.hub.R
import io.hydrion.hub.timeline.PlainChatFixture
import io.hydrion.hub.ui.openConversationTimeline
import io.hydrion.hub.ui.settings.BackupSettings
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@Config(sdk = [35], qualifiers = "en-rUS-w393dp-h851dp-night-mdpi")
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ThreadDocumentFlowTest : PlainChatFixture() {
    private var settings by mutableStateOf(false)
    private val uri = Uri.parse("content://document-fixture/single.zip")
    @Composable override fun AppContent() {
        if (settings) BackupSettings(viewModel(), {}) else super.AppContent()
    }

    @After fun close() = screen.runOnIdle { owner.viewModelStore.clear() }

    private fun waitFor(label: Int) {
        val text = screen.activity.getString(label)
        screen.waitUntil(20_000) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun importDocument(bytes: ByteArray) {
        screen.onNodeWithText("Import thread").performScrollTo().performClick()
        val host = shadowOf(screen.activity)
        val intent = requireNotNull(host.nextStartedActivityForResult).intent
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
        screen.runOnIdle {
            shadowOf(screen.activity.contentResolver).registerInputStream(uri, bytes.inputStream())
            host.receiveResult(intent, Activity.RESULT_OK, Intent().setData(uri))
        }
    }

    @Test fun timelineDiskAndSettingsTransferOneThreadWhilePreservingTheCurrentDraft() {
        val source = isolatedApp()
        val selected = Conversation(title = "Local simulation", messages = listOf(Message(role = Role.User, text = "Hello")))
        val unrelated = Conversation(title = "Other history", messages = listOf(Message(role = Role.User, text = "Other")))
        val history = ThreadChatStore(AppRestoreStore.current(source).threads(source.filesDir))
        assertTrue(history.write(HistoryChanges().full(SavedWorkspace(history = listOf(selected, unrelated)))))
        val vm = attach(source, null, ResponsesTransport { error("Navigation must be offline") })
        screen.runOnIdle { vm.openConversation(selected.id); vm.setDraft("Saved draft") }
        screen.openConversationTimeline()
        fun exportTo(output: OutputStream) {
            screen.onNodeWithContentDescription("Thread data management").performClick()
            screen.onNodeWithText("Export current thread").performClick()
            val host = shadowOf(screen.activity)
            val create = requireNotNull(host.nextStartedActivityForResult).intent
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, create.action)
            screen.runOnIdle {
                shadowOf(screen.activity.contentResolver).registerOutputStream(uri, output)
                host.receiveResult(create, Activity.RESULT_OK, Intent().setData(uri))
            }
        }
        // A document provider can stop accepting bytes after creation; this prefix is not a backup.
        val partial = ByteArrayOutputStream()
        exportTo(object : OutputStream() {
            override fun write(value: Int) {
                if (partial.size() >= 16) throw IOException("Synthetic provider interrupted")
                partial.write(value)
            }
        })
        waitFor(R.string.thread_export_failed)
        assertEquals(16, partial.size())
        screen.onNodeWithText("OK").performClick()
        val output = ByteArrayOutputStream()
        exportTo(output)
        waitFor(R.string.thread_export_done)
        assertTrue(output.size() > 0)

        val target = isolatedApp()
        screen.runOnIdle { owner.viewModelStore.clear() }
        val targetVm = attach(target, null, ResponsesTransport { error("Import must be offline") })
        val parked = screen.runOnIdle {
            targetVm.setDraft("Keep typing")
            settings = true
            targetVm.state.value.current.id
        }
        importDocument(partial.toByteArray())
        waitFor(R.string.thread_import_failed)
        assertTrue(targetVm.state.value.history.isEmpty())
        screen.onNodeWithText("OK").performClick()
        importDocument(output.toByteArray())
        waitFor(R.string.thread_import_done)
        screen.runOnIdle {
            assertEquals(parked, targetVm.state.value.current.id)
            assertEquals("Keep typing", targetVm.state.value.draft.text)
            assertEquals(listOf(selected.id), targetVm.state.value.history.map { it.id })
            assertEquals("Saved draft", targetVm.backupSnapshot().drafts[selected.id]?.text)
        }
        screen.onNodeWithText("OK").performClick()
        importDocument(output.toByteArray())
        waitFor(R.string.thread_import_conflict)
        assertEquals(listOf(selected.id), targetVm.state.value.history.map { it.id })
    }

    @Test fun settingsRejectsAnUnknownAssistantBeforePublishingTheThread() {
        val source = isolatedApp()
        val assistant = LocalAssistant(newId(), "Only in source")
        val chat = Conversation(assistantId = assistant.id, title = "Private history",
            messages = listOf(Message(role = Role.User, text = "Fixture")))
        val store = ThreadChatStore(AppRestoreStore.current(source).threads(source.filesDir))
        assertTrue(store.write(HistoryChanges().full(SavedWorkspace(history = listOf(chat),
            assistants = listOf(assistant), selectedAssistant = assistant.id))))
        val directory = Files.createTempDirectory(source.cacheDir.toPath(), "test-export").toFile()
        val bytes = try {
            val file = File(directory, "complete.zip")
            runBlocking { ThreadTransfer(source, store).export(chat.id, file) }
            file.readBytes()
        } finally { directory.deleteRecursively() }
        val target = isolatedApp()
        settings = true
        val vm = attach(target, null, ResponsesTransport { error("Unexpected IO") })
        importDocument(bytes)
        waitFor(R.string.thread_import_missing_agent)
        assertTrue(vm.state.value.history.isEmpty())
        assertTrue(requireNotNull(vm.threadStore).load().history.isEmpty())
    }
}
