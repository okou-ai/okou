package ai.okou.android.capture

import ai.okou.android.CaptureNavigation
import ai.okou.android.OkouNavDisplay
import ai.okou.android.OkouTheme
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.ScreenCapture
import ai.okou.android.chat.RemoteDeviceAccessTarget
import ai.okou.android.remotedevices.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun toolbarReturn() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val nav = CaptureNavigation(instrumentation)
        val device =
            RemoteDeviceItem(
                id = "dev-1",
                displayName = "dev-1",
                accessAllowed = true,
                connections =
                    listOf(
                        RemoteDeviceConnectionInfo(
                            "host",
                            "Linux",
                            "2026-12-18T12:00:00Z",
                            supportsTerminal = true,
                        ),
                    ),
                supportsResources = true,
                supportsTunnelV3 = true,
                serviceSessions = true,
                sharing = RemoteDeviceSharingAudience.Private,
            )
        val state =
            RemoteDeviceDirectoryUiState(
                devices = listOf(device),
                presenceByHostId =
                    mapOf("host" to RemoteDeviceHostPresence(RemoteDeviceHostLiveState.Online)),
            )
        val model = RemoteDeviceDirectoryModel(OfflineFixture, { true }, onSessionFailure = {})
        val showDetail = mutableStateOf(true)
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    OkouTheme(dark = true) {
                        Surface(Modifier.fillMaxSize()) {
                            OkouNavDisplay(
                                backStack =
                                    if (showDetail.value) listOf(false, true) else listOf(false),
                                onBack = { showDetail.value = false },
                                pauseOnDrag = true,
                                modifier = Modifier.fillMaxSize().safeDrawingPadding(),
                            ) { detail ->
                                if (detail) {
                                    ComputerDetailHost(
                                        model = model,
                                        state = state,
                                        selectedId = device.id,
                                        currentUserId = "user-1",
                                        wide = false,
                                        detailAnnouncements = remember { PaneReadAnnouncements() },
                                        onBack = { showDetail.value = false },
                                        onDeleted = {},
                                        onNewChat = { _, _ -> false },
                                    )
                                } else Text("Computers")
                            }
                        }
                    }
                }
            }
            nav.await(By.text("Remote terminal")) { it.isEnabled }
            nav.await(By.text("System usage")) { it.isEnabled }
            nav.await(By.text("New chat")) { it.isEnabled }
            ScreenCapture.takeScreenshot("computer.png")
            ScreenCapture.recordVideo("back.mp4", animationDurationScale = 8f) {
                nav.await(By.desc("Back")) { it.isEnabled }.click()
                nav.await(By.text("Computers"))
            }
        }
    }
}

private object OfflineFixture : RemoteDeviceDirectoryService {
    override suspend fun listDevices() = emptyList<RemoteDeviceItem>()

    override suspend fun releases() = RemoteDeviceReleasesInfo(desktop = null)

    override suspend fun hostPresence(hostId: String) =
        RemoteDeviceHostPresence(RemoteDeviceHostLiveState.Online)

    override suspend fun orgMembers() = emptyList<WorkspaceMemberSummary>()

    override suspend fun cloudComputersUsage() =
        CloudComputersUsage(limit = 4, active = 0, available = 4)

    override suspend fun setServiceAccess(
        deviceId: String,
        target: RemoteDeviceAccessTarget,
        choice: RemoteDevicePolicyChoice,
    ) = Unit

    override suspend fun setSharing(deviceId: String, audience: RemoteDeviceSharingAudience) = Unit

    override suspend fun renameDevice(deviceId: String, displayName: String) = displayName

    override suspend fun deleteDevice(deviceId: String) = Unit

    override suspend fun updateDevice(deviceId: String, currentVersion: String) = Unit
}
