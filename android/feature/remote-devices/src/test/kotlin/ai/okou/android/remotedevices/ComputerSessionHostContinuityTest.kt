package ai.okou.android.remotedevices

import ai.okou.android.OkouTheme
import android.content.Context
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w1000dp-h1000dp")
internal class ComputerSessionHostContinuityTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun awaitMainIdle(description: String, condition: () -> Boolean) =
        compose.waitUntil(description, 5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            // The viewer connects from a LaunchedEffect in the newly mounted dialog.
            compose.waitForIdle()
            condition()
        }

    private class HoldingSessionAccess : ComputerSessionAccess() {
        val jobs = mutableListOf<Job>()
        var connects = 0
        var cancellations = 0

        override suspend fun run(
            host: String,
            mode: ComputerMode,
            checkOwner: suspend () -> Unit,
            onAuthorized: suspend () -> Unit,
            prepareTransport: suspend () -> Unit,
            interact: suspend (ComputerStream, ComputerWelcome) -> Unit,
        ) {
            connects++
            jobs += currentCoroutineContext().job
            checkOwner()
            onAuthorized()
            try {
                awaitCancellation()
            } catch (cancelled: CancellationException) {
                cancellations++
                throw cancelled
            }
        }

        override suspend fun resources(
            host: String,
            checkOwner: suspend () -> Unit,
            sample: suspend (ComputerUsage) -> Unit,
        ) = Unit

        override suspend fun chromeProfiles(
            context: Context,
            host: String,
            checkOwner: suspend () -> Unit,
        ): List<ChromeProfile> = emptyList()

        override suspend fun listDirectories(
            context: Context,
            host: String,
            path: String?,
            checkOwner: suspend () -> Unit,
        ): ComputerFolderResult = error("Unexpected directory read")

        override suspend fun searchWorkspaceFiles(
            context: Context,
            host: String,
            root: String,
            query: String,
            checkOwner: suspend () -> Unit,
        ): List<WorkspaceFileMatch> = emptyList()
    }

    @Test
    fun hoistedHostKeepsSessionAcrossDarkModeToggleAndInterruptsOnPause() {
        val access = HoldingSessionAccess()
        val device =
            RemoteDeviceItem(
                id = "dev-1",
                displayName = "Mac Studio",
                supportsTunnelV3 = true,
                serviceSessions = true,
                connections =
                    listOf(
                        RemoteDeviceConnectionInfo(
                            id = "host-desktop",
                            displayName = "Desktop Host",
                            lastSeenAt = "2026-12-25T10:00:00Z",
                            supportsRemoteDesktop = true,
                            supportsTerminal = true,
                        ),
                    ),
            )
        val service =
            RemoteDeviceDirectoryFixture.FakeService().apply {
                sessions = access
                listDevicesHandler = { listOf(device) }
            }
        val model = RemoteDeviceDirectoryModel(service, { true }, onSessionFailure = { throw it })
        val dark = mutableStateOf(false)
        try {
            compose.setContent { OkouTheme(dark = dark.value) { ComputerSessionHost(model) } }
            compose.runOnIdle { model.setOpen(open = true, catalogOpen = true) }
            awaitMainIdle("desktop host available") {
                val state = model.uiState.value
                val ready = state.deviceById(device.id)
                ready != null && state.sessionHost(ready, ComputerMode.Desktop) != null
            }
            compose.runOnIdle {
                model.openSession(device.id, ComputerMode.Desktop, ComputerSessionOrigin.Catalog)
            }
            awaitMainIdle("first desktop session active") {
                model.viewer.page.value is ComputerViewerState.Active && access.connects == 1
            }
            val initialAttempt = checkNotNull(model.viewer.page.value).attempt

            // Toggling app dark/light theme must not unmount the forced-dark viewer dialog.
            compose.runOnIdle { dark.value = true }
            compose.waitForIdle()
            compose.runOnIdle { dark.value = false }
            compose.waitForIdle()

            assertEquals(1, access.connects)
            assertEquals(0, access.cancellations)
            assertTrue(access.jobs.single().isActive)
            assertSame(
                initialAttempt,
                (model.viewer.page.value as ComputerViewerState.Active).attempt,
            )
            compose.onNode(hasText("Mac Studio") and hasAnyAncestor(isDialog())).assertIsDisplayed()
            compose.assertSessionWindowAllowsCapture()
            compose.onNodeWithText("Reconnect").assertDoesNotExist()

            // Genuine ON_PAUSE immediately disconnects active sessions to explicit Recovery.
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.runOnUiThread {
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(access.jobs.single().isCancelled)
                val recovery = model.viewer.page.value as ComputerViewerState.Recovery
                assertEquals(ViewerFailure.Disconnected, recovery.reason)
            }
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            val disconnected = hasText("Disconnected") and hasAnyAncestor(isDialog())
            val reconnect = hasText("Reconnect") and hasAnyAncestor(isDialog())
            awaitMainIdle("paused session cancelled and reconnect action displayed") {
                access.cancellations == 1 &&
                    compose.onAllNodes(reconnect).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(disconnected).assertIsDisplayed()
            compose.onNode(reconnect).performClick()
            awaitMainIdle("reconnected desktop session active") {
                model.viewer.page.value is ComputerViewerState.Active && access.connects == 2
            }
            assertEquals(1, access.cancellations)
            assertTrue(access.jobs[1].isActive)
        } finally {
            compose.runOnUiThread {
                model.closeSession()
                model.viewModelScope.cancel()
            }
        }
    }

    @Test
    fun desktopViewerPreservesZoomAndUpdatesPortraitTouchpadAcrossResize() {
        val session = DesktopSession()
        val spec = DisplaySpec(320, 180, Avc)
        val sender = DesktopInput(spec, false)
        val catalog = DisplayCatalog(1, 0, 1, 320, 180, listOf(RemoteDisplay(1, 320, 180, true)))
        session.targets.configure(catalog, sender)
        session.targets.present(sender, spec, catalog)
        val wide = mutableStateOf(false)

        compose.setOkouContent(dark = true) {
            Box(if (wide.value) Modifier.size(900.dp, 480.dp) else Modifier.size(360.dp, 640.dp)) {
                DesktopViewer(session, false, {}) { _, _ -> }
            }
        }

        val touchpad = compose.onNodeWithContentDescription("Trackpad.", substring = true)
        touchpad.assertIsDisplayed()
        compose.onNodeWithText("Zoom").assertIsDisplayed().performClick()
        compose.onNodeWithText("Fit").assertIsDisplayed()

        // Crossing 840dp into landscape hides the portrait touchpad while keeping zoom active.
        compose.runOnIdle { wide.value = true }
        touchpad.assertDoesNotExist()
        compose.onNodeWithText("Fit").assertIsDisplayed()

        // Returning to portrait restores the touchpad without resetting zoom.
        compose.runOnIdle { wide.value = false }
        touchpad.assertIsDisplayed()
        compose.onNodeWithText("Fit").assertIsDisplayed()
    }
}
