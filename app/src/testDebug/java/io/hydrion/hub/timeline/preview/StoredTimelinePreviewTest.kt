package io.hydrion.hub.timeline.preview

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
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

    @Test fun storedTurnsKeepTheirKeysSearchTargetsAndMeasuredRailsAcrossPages() {
        awaitTag("preview-card:field")
        tag("preview-card:atlas").assertDoesNotExist()
        tag("preview-opening:field").assertDoesNotExist()
        tag("preview-opening:sketch").assertDoesNotExist()
        tag("page-search-count").assertTextEquals("18")
        screen.onNodeWithText("Both pools are shallow.", substring = true).assertIsDisplayed()
        screen.onNodeWithText("The western pool drains first.").assertDoesNotExist()
        val directory = File(screen.activity.cacheDir.listFiles()!!.single { it.name.startsWith("timeline-preview-") }, "tidal-notes")
        runBlocking {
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
        val unknown = bounds("preview-card:sketch")
        val unknownX = bounds("preview-rail:sketch").left + 8
        assertTrue((unknown.top until unknown.bottom).all { folded.getPixel(unknownX, it) == 0xFF89909C.toInt() })
        screen.onNodeWithText("Phase timing unavailable").assertIsDisplayed()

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
        halfway.recycle()
        screen.mainClock.autoAdvance = true
        screen.waitForIdle()
        val opened = capture()
        val openedHeight = assertFieldRail(opened)
        assertTrue("A native intermediate frame uses the moving card bounds", halfwayHeight in (foldedHeight + 1) until openedHeight)
        assertTick("preview-end:field", false, opened)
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
        editor.performTextReplacement("#3")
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
        screen.onNode(hasAnyAncestor(hasTestTag("preview-card:field")) and hasText("#2,", substring = true),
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
        assertTick("preview-end:atlas", false, first)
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
