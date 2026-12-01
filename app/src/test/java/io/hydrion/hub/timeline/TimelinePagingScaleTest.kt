package io.hydrion.hub.timeline

import android.database.sqlite.SQLiteDatabase
import io.hydrion.hub.timeline.TimelineFact as F
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class TimelinePagingScaleTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun coldPageAndEarlierAnchorOnFiftyThousandMessages() = runBlocking<Unit> {
        assumeTrue("Opt-in native SQLite scale fixture", System.getenv("HYDRION_TIMELINE_SCALE") == "true")
        val root = temp.root
        val config = TimelineSettings("assistant", "fixture", "model")
        var early = 0L
        ThreadTimeline.create(root, "scale", config).use { store ->
            for (batch in 0 until 100) {
                val rows = buildList {
                    for (i in batch * 250 + 1..(batch + 1) * 250) {
                        fun fact(id: String, f: F) = Observation(id, f, i.toLong())
                        add(fact("t$i", F.Turn))
                        add(fact("g$i", F.Generation("t$i")))
                        add(fact("u$i", F.Input("g$i", "Question $i")))
                        add(fact("a$i", F.Attempt("g$i")))
                        add(fact("q$i", F.Request("g$i")))
                        add(fact("s$i", F.Dispatch("q$i", "a$i", store.initialSettings,
                            listOf(InputSlice("u$i", "Question $i")))))
                        add(fact("r$i", F.Response("s$i", "reply-$i")))
                        add(fact("b$i", F.ItemBegin("r$i", "text", "u$i", ItemType.TEXT)))
                        add(fact("e$i", F.ItemEnd("r$i", "text", Outcome.COMPLETED, i.toLong(), "Answer $i")))
                    }
                }
                store.append(rows)
                if (batch == 0) early = store.watermark()
            }
        }
        val dir = File(root, "scale")
        ThreadTimeline.open(dir).use { reopened ->
            val end = reopened.watermark()
            assertEquals(225_000L, end)
            val first = reopened.turns(end, limit = 23)
            assertEquals((25_000L downTo 24_978L).toList(), first.map { it.number })
            val anchor = first.last().seq
            reopened.append(listOf(Observation("new-version", F.Generation("t24978"), end),
                Observation("extra", F.Turn, end)))
            val older = reopened.turns(end, beforeSeq = anchor, limit = 23)
            assertEquals((24_977L downTo 24_955L).toList(), older.map { it.number })
            assertEquals(first, reopened.turns(end, limit = 23))
            assertEquals("t250", reopened.turns(early, limit = 1).single().id)
            assertEquals(listOf("Question 24978", "Answer 24978"), reopened.chat("g24978", end).map { it.text })
            assertEquals("g24978", reopened.selectedGeneration("t24978", end))
            assertEquals("new-version", reopened.selectedGeneration("t24978", reopened.watermark()))
        }
        SQLiteDatabase.openDatabase(File(dir, "timeline.db").path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            fun plan(sql: String, vararg args: Any) = db.query("EXPLAIN QUERY PLAN $sql", *args).use { rows ->
                buildString { while (rows.moveToNext()) appendLine(rows.getString(3)) }
            }
            for (detail in listOf(plan(TURN_PAGE_SQL, Long.MAX_VALUE, early, 23),
                plan(CHAT_PAGE_SQL, "g24978", 0, 225_000, 23))) {
                assertTrue(detail, detail.contains("SEARCH") && detail.contains("INDEX"))
                assertFalse(detail, detail.contains("SCAN evt") || detail.contains("TEMP B-TREE"))
            }
        }
    }
}
