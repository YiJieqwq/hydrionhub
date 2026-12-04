package io.hydrion.hub.model

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ThreadStorePublicationTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun preparationsStayPrivateAndACommittedDecisionIsRolledForwardOnColdOpen() {
        val root = files.newFolder("threads")
        val source = ThreadChatStore(root)
        val a = Conversation(messages = listOf(Message(role = Role.User, text = "first")))
        val b = Conversation(messages = listOf(Message(role = Role.User, text = "second")))
        val saved = SavedWorkspace(history = listOf(a,b))
        val next = saved.copy(history = listOf(b.copy(pinned=true),a.copy(pinned=true)), drafts = mapOf(a.id to Draft("draft")))
        val changes = HistoryChanges()
        assertTrue(source.write(changes.full(saved)))
        source.prepareReplacement(next).use {
            assertEquals(saved,ThreadChatStore(root).load())
        }
        assertFalse(root.walk().any { it.isFile && it.name.startsWith("next-") })
        source.prepareReplacement(next).use { it.commit() }
        assertTrue(File(root,"$sharedStoreFolder/replacement.json").exists())
        assertEquals(next,ThreadChatStore(root).load())
        assertFalse(root.walk().any { it.isFile && (it.name.startsWith("next-") || it.name == "replacement.json") })
        assertEquals(next,ThreadChatStore(root).load())
    }
}
