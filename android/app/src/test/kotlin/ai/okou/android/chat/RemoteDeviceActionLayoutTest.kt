package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.RemoteDevice
import ai.okou.android.api.generated.RemoteDeviceDirectory
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItem
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import java.net.ConnectException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class RemoteDeviceActionLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val deviceId = "11111111-1111-4111-8111-111111111111"
    private val actionId = "22222222-2222-4222-8222-222222222222"
    private val approval =
        "/chats/$threadId?remoteDeviceApproval=$deviceId&actionId=$actionId&reason=Check+the+desktop"

    @Test
    fun sameChatApprovalWrapsAndKeepsBothControlsReachableAtLargeFontScale() {
        val deviceName = "Desktop in the North Conference Room"
        val granted = mutableListOf<Pair<String, String>>()
        val service =
            object : RemoteDeviceActionService {
                override suspend fun remoteDeviceDirectory() =
                    RemoteDeviceDirectory(
                        listOf(
                            RemoteDeviceDirectoryDevicesItem(
                                deviceId,
                                deviceName,
                                false,
                                null,
                                emptyList(),
                            ),
                        ),
                    )

                override suspend fun approveRemoteDevice(
                    threadId: String,
                    deviceId: String,
                ): RemoteDevice {
                    granted += threadId to deviceId
                    return RemoteDevice(deviceId, deviceName, true, null)
                }
            }
        compose.setContent {
            val model = viewModel {
                RemoteDeviceActionModel(service, TestChatComposerService(), emptyFlow(), {}, {})
            }
            CompositionLocalProvider(
                LocalRemoteDeviceActions provides model,
                LocalDensity provides Density(1f, 2f),
            ) {
                OkouTheme(dark = true) {
                    Box(Modifier.width(320.dp)) {
                        HistoryMarkdown(
                            source = "Before. $approval After.",
                            style = MaterialTheme.typography.bodyLarge,
                            artifacts = null,
                            messageId = "remote-device",
                            artifactTurnKey = "remote-device",
                            actionContext = ConversationActionContext(threadId),
                        )
                    }
                }
            }
        }
        compose.onNodeWithText("Before.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("After.", substring = true).assertIsDisplayed()
        compose.onNodeWithText(deviceName).assertIsDisplayed()
        compose.onNodeWithText("Check the desktop").assertIsDisplayed()
        val allow = compose.onNodeWithText("Allow for 1 hour").assertIsDisplayed()
        val cancel = compose.onNodeWithText("Cancel").assertIsDisplayed()
        val allowBounds = allow.getUnclippedBoundsInRoot()
        val cancelBounds = cancel.getUnclippedBoundsInRoot()
        assertTrue(allowBounds.bottom - allowBounds.top >= 48.dp)
        assertTrue(cancelBounds.bottom - cancelBounds.top >= 48.dp)
        assertTrue(allowBounds.right <= 320.dp && cancelBounds.right <= 320.dp)
        allow.performClick()
        compose.onNodeWithText("Access allowed").assertIsDisplayed()
        cancel.assertDoesNotExist()
        assertEquals(listOf(threadId to deviceId), granted)
    }

    @Test
    fun removalAfterAConnectionFailureMakesTheApprovalUnavailable() {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var devices =
            listOf(RemoteDeviceDirectoryDevicesItem(deviceId, "Desktop", false, null, emptyList()))
        val service =
            object : RemoteDeviceActionService {
                override suspend fun remoteDeviceDirectory() = RemoteDeviceDirectory(devices)

                override suspend fun approveRemoteDevice(
                    threadId: String,
                    deviceId: String,
                ): RemoteDevice {
                    throw ApiFailure.Network(ConnectException("connection refused"))
                }
            }
        compose.setContent {
            val model = viewModel {
                RemoteDeviceActionModel(service, TestChatComposerService(), changes, {}, {})
            }
            CompositionLocalProvider(LocalRemoteDeviceActions provides model) {
                OkouTheme(dark = false) {
                    RemoteDeviceApprovalCard(
                        RemoteDeviceRequest(
                            threadId,
                            deviceId,
                            actionId,
                            "Check the desktop",
                            null,
                        ),
                    )
                }
            }
        }
        val allow = compose.onNodeWithText("Allow for 1 hour")
        allow.performClick()
        compose.onNodeWithText("Couldn’t reach Okou.").assertIsDisplayed()

        compose.runOnIdle {
            devices = emptyList()
            check(changes.tryEmit(Unit))
        }
        compose.onNodeWithText("Action unavailable").assertIsDisplayed()
        allow.assertDoesNotExist()
    }

    @Test
    fun removingDeviceAfterReceiptCheckFailsMakesTheApprovalUnavailable() {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var devices =
            listOf(RemoteDeviceDirectoryDevicesItem(deviceId, "Desktop", false, null, emptyList()))
        val service =
            object : RemoteDeviceActionService {
                override suspend fun remoteDeviceDirectory() = RemoteDeviceDirectory(devices)

                override suspend fun approveRemoteDevice(
                    threadId: String,
                    deviceId: String,
                ): RemoteDevice = error("The grant must stay disabled")
            }
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun observeInput(
                    threadId: String,
                    eventId: String,
                ): InputObservation {
                    throw ApiFailure.IncompatibleResponse()
                }
            }
        compose.setContent {
            val model = viewModel { RemoteDeviceActionModel(service, composer, changes, {}, {}) }
            CompositionLocalProvider(LocalRemoteDeviceActions provides model) {
                OkouTheme(dark = false) {
                    RemoteDeviceApprovalCard(
                        RemoteDeviceRequest(
                            threadId,
                            deviceId,
                            actionId,
                            "Check the desktop",
                            "Continue",
                        ),
                    )
                }
            }
        }
        val retry = compose.onNodeWithText("Try again")
        retry.assertIsDisplayed()

        compose.runOnIdle {
            devices = emptyList()
            check(changes.tryEmit(Unit))
        }
        compose.onNodeWithText("Action unavailable").assertIsDisplayed()
        retry.assertDoesNotExist()
    }

    @Test
    fun legacyHandoffAndRemoteApprovalInATableOpenExactBrowserTargets() {
        val legacy =
            "https://app.okou.ai/ssh/authorize/$actionId?threadId=$threadId&callbackPrompt=Use+SSH+%2B+VNC"
        val opened = mutableListOf<ConversationLink>()
        compose.setContent {
            OkouTheme(dark = false) {
                HistoryMarkdown(
                    source = "$legacy\n\n| Request |\n| --- |\n| [Table approval]($approval) |",
                    style = MaterialTheme.typography.bodyLarge,
                    artifacts = null,
                    messageId = "remote-handoff",
                    artifactTurnKey = "remote-handoff",
                    links = ConversationLinkActions({ link, _ -> opened += link }, null, {}),
                    actionContext = ConversationActionContext(threadId),
                )
            }
        }
        compose.onAllNodesWithTag("remote_authorization_card").assertCountEquals(1)
        compose.onAllNodesWithTag("remote_device_approval_card").assertCountEquals(0)
        compose.onAllNodesWithTag("conversation_unavailable_action_card").assertCountEquals(0)
        compose.onNodeWithText("Authorize SSH in your browser.").assertIsDisplayed()
        compose.onNodeWithText("Continue authorization").performClick()
        compose.onNodeWithText("Table approval").performFirstLinkClick()
        assertEquals(conversationLink(legacy), opened[0])
        assertEquals(conversationLink(approval), opened[1])
        assertEquals(legacy, (opened[0] as ConversationLink.Web).url.toString())
    }
}
