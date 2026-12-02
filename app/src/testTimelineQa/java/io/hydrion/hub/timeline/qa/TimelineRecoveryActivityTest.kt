package io.hydrion.hub.timeline.qa

import android.Manifest
import android.content.pm.PackageManager
import android.os.Looper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import io.hydrion.hub.R
import io.hydrion.hub.model.Generation
import io.hydrion.hub.model.HubViewModel
import io.hydrion.hub.model.WorkspaceLoad
import io.hydrion.hub.model.isActive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS")
class TimelineRecoveryActivityTest {
    @get:Rule val screen = createAndroidComposeRule<TimelineRecoveryActivity>()

    @Test fun isolatedLauncherSendsOnlyFixtureResponsesAndShowsItsTimeline() {
        val activity = screen.activity
        assertTrue(activity.packageName.endsWith(".timelineqa"))
        assertEquals(PackageManager.PERMISSION_DENIED, activity.checkSelfPermission(Manifest.permission.INTERNET))
        val vm = screen.runOnIdle { ViewModelProvider(activity)[HubViewModel::class.java] }
        screen.waitUntil(15_000) { shadowOf(Looper.getMainLooper()).idle(); vm.workspaceLoad.value == WorkspaceLoad.Ready }
        fun send(prompt: String) {
            screen.onNodeWithContentDescription("消息输入框").performClick().performTextReplacement(prompt)
            screen.onNodeWithContentDescription("发送消息").assertIsEnabled().performClick()
        }
        send("complete")
        screen.waitUntil(15_000) {
            shadowOf(Looper.getMainLooper()).idle()
            vm.state.value.current.messages.lastOrNull()?.let { it.prompt == "complete" && !it.status.isActive } == true
        }
        val completed = vm.state.value.current.messages.last()
        assertEquals(completed.error, Generation.Completed, completed.status)
        assertEquals("Completed fixture text.", completed.text)
        screen.onNodeWithContentDescription(activity.getString(R.string.thread_information)).performClick()
        screen.onNodeWithTag("header-next-page", useUnmergedTree = true).performClick()
        screen.waitUntil(15_000) {
            screen.onAllNodes(hasText("Completed") and hasAnyAncestor(hasTestTag("thread-timeline")),
                useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        repeat(2) { screen.onNodeWithTag("header-previous-page", useUnmergedTree = true).performClick() }
        send("hold")
        try {
            screen.waitUntil(15_000) {
                shadowOf(Looper.getMainLooper()).idle()
                vm.state.value.current.messages.lastOrNull()?.let { it.status.isActive && it.text == "Saved partial text." } == true
            }
        } finally {
            screen.onNodeWithContentDescription("停止生成").performClick()
        }
    }
}
