package io.hydrion.hub.timeline.preview

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.content.res.Configuration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.roundToIntRect
import androidx.core.view.drawToBitmap
import io.hydrion.hub.R
import io.hydrion.hub.timeline.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneOffset
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w430dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@OptIn(ExperimentalTestApi::class)
class StoredTimelinePreviewTest {
    // Real SQLite reads finish on IO. Queue their UI continuations on the test clock's main thread.
    @get:Rule val screen = createAndroidComposeRule<SyntheticTimelinePreviewActivity>(effectContext = StandardTestDispatcher())
    private fun tag(id: String) = screen.onNodeWithTag(id, useUnmergedTree = true)
    private fun bounds(id: String) = tag(id).fetchSemanticsNode().boundsInWindow.roundToIntRect()
    private fun awaitTag(id: String) = screen.waitUntil(15_000) {
        screen.onAllNodesWithTag(id, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }
    private fun capture() = screen.runOnIdle { screen.activity.window.decorView.drawToBitmap() }
    private fun assertFieldRail(bitmap: Bitmap): Int {
        val lane = bounds("preview-rail:field")
        val card = bounds("preview-card:field")
        assertEquals(card.top, lane.top)
        assertEquals(card.bottom, lane.bottom)
        val x = lane.left + 8 // mdpi fixture
        val colors = (card.top until card.bottom).map { bitmap.getPixel(x, it) }
        val endReason = (card.height * .15).roundToInt()
        val endTool = (card.height * .75).roundToInt()
        assertEquals(List(endReason) { 0xFFBCA2EB.toInt() } + List(endTool - endReason) { 0xFFE7B66F.toInt() } +
            List(card.height - endTool) { 0xFF88C4E8.toInt() }, colors)
        assertFalse(bitmap.getPixel(x, card.top - 1) in colors)
        assertFalse(bitmap.getPixel(x, card.bottom) in colors)
        println("Measured field card: height=" + card.height + "px; reasoning=" + endReason +
            "px, tool=" + (endTool - endReason) + "px, reply=" + (card.height - endTool) + "px")
        return card.height
    }
    private fun assertTick(id: String, dashed: Boolean, bitmap: Bitmap) {
        val tick = bounds(id)
        val x = tick.left + 1
        val y = tick.top + tick.height / 2
        val line = (0 until 14).map { bitmap.getPixel(x + it, y) == Color.WHITE }
        assertEquals(if (dashed) List(14) { it != 4 && it != 9 } else List(14) { true }, line)
        assertNotEquals(Color.WHITE, bitmap.getPixel(x - 1, y))
        assertNotEquals(Color.WHITE, bitmap.getPixel(x + 14, y))
    }

    private fun assertJoin(bitmap: Bitmap, before: String, after: String) {
        val above = bounds("preview-card:$before")
        val below = bounds("preview-card:$after")
        val tick = bounds("preview-end:$before")
        val x = bounds("preview-rail:$before").left + 8
        assertEquals(x, bounds("preview-rail:$after").left + 8)
        assertEquals(above.bottom, tick.top)
        assertEquals(below.top, tick.bottom)
        val whiteY = tick.top + tick.height / 2 - 1
        for (y in above.bottom until below.top) for (railX in x - 2 until x + 2) {
            val expected = if (y == whiteY || y == whiteY + 1) Color.WHITE else 0xFF89909C.toInt()
            assertEquals("Disconnected rail at ($railX,$y)", expected, bitmap.getPixel(railX, y))
        }
    }

    private fun fieldHeader(): List<Int> {
        val header = hasAnyAncestor(hasTestTag("preview-toggle:field"))
        val date = SimpleDateFormat("yy-MM-dd HH:mm:ss", Locale.US).format(Date.from(Instant.parse("2025-11-29T19:24:47Z")))
        fun textBounds(text: String) = screen.onNode(header and hasText(text), useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode().boundsInWindow.roundToIntRect()
        val number = textBounds("Turn 2")
        val stamp = textBounds(date)
        val prompt = textBounds("Survey the tidal pools")
        val facts = textBounds("Elapsed 0h 0m 20.00s 4 steps — tokens")
        assertEquals(number.top, stamp.top)
        assertTrue(number.right <= stamp.left && number.bottom < prompt.top && prompt.bottom < facts.top)
        return listOf(stamp.left, prompt.top - number.top, facts.top - number.top)
    }

    @Test fun storedTurnsKeepTheirKeysSearchTargetsAndMeasuredRailsAcrossPages() {
        awaitTag("preview-card:field")
        tag("preview-card:atlas").assertDoesNotExist()
        tag("preview-opening:field").assertDoesNotExist()
        tag("preview-opening:sketch").assertDoesNotExist()
        tag("page-search-count").assertTextEquals("18")
        val foldedHeader = fieldHeader()
        screen.onNodeWithText("Both pools are shallow.", substring = true).assertDoesNotExist()
        screen.onNodeWithText("The western pool drains first.").assertDoesNotExist()
        tag("preview-metrics:sketch").assertTextEquals("Elapsed — — steps — tokens")
        val res = screen.activity.resources
        assertEquals("1h 2m 3.45s", res.elapsedTime(3_723_450))
        assertEquals("1h 0m 0.00s", res.elapsedTime(3_599_995))
        assertEquals("0h 0m 0.00s", res.elapsedTime(0))
        val zero = RailTime("same", 10)
        assertEquals(0L, recordedMillis(zero, zero))
        assertNull(recordedMillis(zero, null))
        assertNull(recordedMillis(zero, RailTime("restart", 10)))
        assertNull(recordedMillis(zero, RailTime("same", 9)))
        val directory = File(screen.activity.cacheDir.listFiles()!!.single { it.name.startsWith("timeline-preview-") }, "tidal-notes")
        runBlocking {
            val config = Configuration(res.configuration).apply { setLocale(Locale.SIMPLIFIED_CHINESE) }
            val zh = screen.activity.createConfigurationContext(config).resources
            StoredTurnPreview.open(directory).use { recorded ->
                val turn = recorded.windowAt("field", 1, zh, ZoneOffset.UTC).single()
                assertEquals("25-11-29 19:24:47", turn.labels.stamp)
                assertEquals("第 2 轮", turn.title(zh))
                assertEquals("用时 0时 0分 20.00秒 4 步 — 词元", turn.metrics(zh))
            }
            ThreadTimeline.open(directory).use { recorder ->
                recorder.append(listOf(
                    Observation("late-turn", TimelineFact.Turn, 900_000),
                    Observation("late-version", TimelineFact.Generation("field"), 900_000),
                    Observation("late-input", TimelineFact.Input("late-version", "After the watermark"), 900_000),
                ))
            }
        }
        val folded = capture()
        val foldedHeight = assertFieldRail(folded)
        assertTick("preview-end:field", false, folded)
        assertTick("preview-end:sketch", true, folded)
        assertJoin(folded, "field", "sketch")
        val unknown = bounds("preview-card:sketch")
        val unknownX = bounds("preview-rail:sketch").left + 8
        assertTrue((unknown.top until unknown.bottom).all { folded.getPixel(unknownX, it) == 0xFF89909C.toInt() })
        val closing = bounds("preview-end:sketch")
        assertEquals(Color.BLACK, folded.getPixel(unknownX, closing.bottom - 1))

        screen.mainClock.autoAdvance = false
        tag("preview-toggle:field").performTouchInput { click() }
        // LazyColumn subcomposes the expanded content during an Android layout pass.
        for (frame in 1..24) {
            screen.mainClock.advanceTimeByFrame()
            screen.waitForIdle()
            if (bounds("preview-card:field").height >= foldedHeight + 32) break
        }
        val halfway = capture()
        val halfwayHeight = assertFieldRail(halfway)
        assertJoin(halfway, "field", "sketch")
        halfway.recycle()
        screen.mainClock.autoAdvance = true
        screen.waitForIdle()
        val opened = capture()
        val openedHeight = assertFieldRail(opened)
        assertTrue("A native intermediate frame uses the moving card bounds", halfwayHeight in (foldedHeight + 1) until openedHeight)
        assertTick("preview-end:field", false, opened)
        assertJoin(opened, "field", "sketch")
        assertEquals(foldedHeader, fieldHeader())
        val steps = listOf("field-thought", "field-call", "field-reply", "field-v2-reply").map { bounds("preview-step:$it") }
        assertTrue(steps.zipWithNext().all { (a, b) -> a.bottom <= b.top })
        tag("preview-step:field-function").assertDoesNotExist()
        tag("preview-step:field-execution").assertDoesNotExist()
        val steer = screen.onNodeWithText("Include the north inlet.", useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
        val reconnect = screen.onNodeWithText("Connection attempt 2", useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
        assertTrue("Late-written steer is displayed at its observed time", steer.bottom <= reconnect.top)
        for (label in listOf("Selected version 1", "Version 2", "Connection attempt 2",
            "The western pool drains first.", "Include the north inlet.", "read_sample_depths")) {
            screen.onNode(hasAnyAncestor(hasTestTag("preview-card:field")) and hasText(label), useUnmergedTree = true).assertIsDisplayed()
        }
        screen.onAllNodes(hasAnyAncestor(hasTestTag("preview-card:field")) and hasText("Connection attempt 1"),
            useUnmergedTree = true).assertCountEquals(2)
        folded.recycle()
        opened.recycle()
        tag("preview-toggle:field").performClick()

        val editor = tag("page-search-editor").performClick()
        editor.performTextReplacement("#1")
        awaitTag("page-match:atlas")
        tag("page-match:atlas").assertIsDisplayed()
        tag("preview-newer").assertIsDisplayed()
        editor.performTextReplacement("Turn 3")
        awaitTag("page-match:sketch")
        tag("page-match:sketch").assertIsDisplayed()
        tag("preview-older").assertIsDisplayed()
        editor.performTextReplacement("sample_depths")
        awaitTag("page-match:field-call")
        tag("page-match:field-call").assertIsDisplayed()
        tag("page-search-count").assertTextEquals("1/1")
        tag("preview-older").performClick()
        awaitTag("preview-opening:atlas")
        tag("page-match:field-call").assertIsSelected().assertIsDisplayed()
        screen.onNode(hasAnyAncestor(hasTestTag("preview-card:field")) and hasText("Turn 2"),
            useUnmergedTree = true).assertIsDisplayed()
        tag("preview-card:late-turn").assertDoesNotExist()
        tag("preview-newer").assertDoesNotExist()
        editor.performTextReplacement("after the watermark")
        tag("page-search-count").assertTextEquals("0/0")
        editor.performTextReplacement("fixture-only")
        tag("page-search-count").assertTextEquals("0/0")

        editor.performTextReplacement("#1")
        awaitTag("page-match:atlas")
        tag("page-match:atlas").assertIsDisplayed()
        val first = capture()
        assertTick("preview-opening:atlas", false, first)
        assertTick("preview-end:atlas", true, first)
        assertJoin(first, "atlas", "field")
        val opening = bounds("preview-opening:atlas")
        assertEquals(Color.BLACK, first.getPixel(opening.left + 8, opening.top))
        assertEquals(0xFF89909C.toInt(), first.getPixel(opening.left + 8, opening.bottom - 1))
        first.recycle()
        editor.performTextReplacement("version")
        tag("page-search-count").assertTextEquals("1/4")
        screen.onNodeWithContentDescription("Next match").performClick()
        awaitTag("page-match:field-v1")
        tag("page-search-count").assertTextEquals("2/4")
        screen.onNodeWithContentDescription("Previous match").performClick()
        awaitTag("page-match:atlas-v1")
        screen.onNodeWithContentDescription("Clear search").performClick()
        tag("page-search-count").assertTextEquals("18")
        System.getenv("HYDRION_TIMELINE_PREVIEW_DIR")?.let { saveComparison(File(it)) }
    }

    private fun saveComparison(output: File) {
        for (id in listOf("atlas", "field")) {
            val toggle = tag("preview-toggle:$id").performScrollTo()
            if (toggle.fetchSemanticsNode().config[SemanticsProperties.StateDescription] == screen.activity.getString(R.string.turn_expanded))
                toggle.performClick()
        }
        tag("preview-turn-list").performScrollToIndex(0)
        val folded = capture()
        tag("preview-toggle:field").performClick()
        val opened = capture()
        val comparison = Bitmap.createBitmap(folded.width + opened.width, opened.height, Bitmap.Config.ARGB_8888)
        Canvas(comparison).apply {
            drawBitmap(folded, 0f, 0f, null)
            drawBitmap(opened, folded.width.toFloat(), 0f, null)
        }
        File(output, "hydrion-timeline-sqlite-preview.png").outputStream().use {
            check(comparison.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        folded.recycle()
        opened.recycle()
        comparison.recycle()
    }
}
