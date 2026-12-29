package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.TestChatComposerService as TestComposer
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.chat.RemoteDeviceDirectorySnapshot as DirectorySnapshot
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.remotedevices.*
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import java.net.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class RemoteDeviceBatchOverlayTest : ActivityComposeFixture() {
    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    private val threadId = "11111111-1111-4111-8111-111111111111"
    private val deviceId = "22222222-2222-4222-8222-222222222222"
    private val actionId = "33333333-3333-4333-8333-333333333333"
    private val openableCard = hasTestTag("remote_device_approval_card") and hasClickAction()
    private val inSheet = inTag("remote_device_batch_sheet")

    @Test
    @KeyboardInput
    fun batchSheetRestoresKeyboardFocusAndRetainsPendingAllowAndContinueStates() {
        val approveGate = CompletableDeferred<Unit>()
        val firstSendGate = CompletableDeferred<Unit>()
        val retrySendGate = CompletableDeferred<Unit>()
        var execAction = RemoteDevicePolicyAction.ASK
        val recordedDurations = mutableListOf<RemoteDeviceDuration>()
        var failFirstSend = true

        completeOnExit(approveGate, firstSendGate, retrySendGate) {
            val request = batchRequest(followup = "Continue")
            val service =
                remoteDeviceService(
                    directory = { DirectorySnapshot(listOf(batchHost(execAction))) },
                ) { _, _, _, duration ->
                    recordedDurations += duration
                    approveGate.await()
                    execAction = RemoteDevicePolicyAction.ALLOW
                }
            val composer = TestComposer {
                if (failFirstSend) {
                    failFirstSend = false
                    firstSendGate.await()
                    throw ApiFailure.Network(ConnectException("Offline"))
                }
                retrySendGate.await()
                AcceptedInput(threadId, "2026-11-18T00:00:00.000Z")
            }
            setHostedContent(service = service, composer = composer) {
                RemoteDeviceConversationCard(request)
            }
            compose.waitUntilAtLeastOneExists(openableCard, 5_000)
            node(openableCard).assertIsDisplayed().focusAndClick()
            closeSheet()
            node(openableCard).assertIsFocused().performClick()
            clickThrough(sheetText("1 hour"), text("24 hours"))
            sheetText("Allow").focusAndClick()
            sheetText("Allowing access…").assertIsNotEnabled().assertIsFocused()
            onClose().assertIsNotEnabled()
            approveGate.signalAndAwait { waitForText("Sending…") }
            sheetText("Sending…").assertIsNotEnabled().assertIsFocused()
            onClose().assertIsNotEnabled()
            firstSendGate.signalAndAwait { waitForText("Continue") }
            val followupFailed =
                compose.activity.getString(
                    CardsR.string.conversation_action_access_followup_failed,
                )
            sheetText(followupFailed).assertIsDisplayed()
            sheetText("Continue").assertIsEnabled().assertIsFocused().performClick()
            sheetText("Sending…").assertIsNotEnabled().assertIsFocused()
            retrySendGate.signalAndAwait { waitForText("Follow-up sent") }
            tag("remote_device_batch_sheet").assertDoesNotExist()
            assertEquals(listOf(RemoteDeviceDuration.HOURS_24), recordedDurations)
        }
    }

    @Test
    @KeyboardInput
    fun batchSheetDismissAfterFollowupFailureReturnsFocusToTheCardAndSurfacesDirectoryErrors() {
        var execAction = RemoteDevicePolicyAction.ASK
        var failDirectory = false

        val request = batchRequest(followup = "Continue")
        val service =
            remoteDeviceService(
                directory = {
                    if (failDirectory) throw ApiFailure.IncompatibleResponse()
                    DirectorySnapshot(listOf(batchHost(execAction)))
                },
                approveService = { _, _, _, _ -> execAction = RemoteDevicePolicyAction.ALLOW },
            )
        val composer = TestComposer { throw ApiFailure.Network(ConnectException("Offline")) }
        setHostedContent(service, composer, changes) { RemoteDeviceConversationCard(request) }
        compose.waitUntilAtLeastOneExists(openableCard, 5_000)
        node(openableCard).assertIsDisplayed().focusAndClick()
        tag("remote_device_batch_sheet").assertIsDisplayed()
        // Directory refresh failure while sheet is open surfaces check-failed over Access
        // allowed.
        compose.emitUnitChange(changes) { execAction = RemoteDevicePolicyAction.ALLOW }
        compose.onAllNodes(hasText("Access allowed") and inSheet).assertCountEquals(2)
        sheetText("Continue").assertIsEnabled()
        compose.emitUnitChange(changes) { failDirectory = true }
        val checkFailed = compose.activity.getString(CardsR.string.conversation_action_check_failed)
        sheetText(checkFailed).assertIsDisplayed()
        sheetText("Continue").assertIsNotEnabled()
        // Recover, approve with failing follow-up, then dismiss -> focus returns to the card.
        compose.emitUnitChange(changes) {
            failDirectory = false
            execAction = RemoteDevicePolicyAction.ASK
        }
        sheetText("Allow").assertIsEnabled().clickAndExpect { waitForText("Continue") }
        closeSheet()
        node(openableCard).assertDisplayedAndFocused()
    }

    private fun closeSheet() {
        onClose().performClick()
        compose.waitUntilDoesNotExist(hasTestTag("remote_device_batch_sheet"), 5_000)
    }

    private fun onClose() = node(hasContentDescription("Close") and inSheet)

    private fun sheetText(label: String) = node(hasText(label) and inSheet)

    private fun batchRequest(followup: String? = null): RemoteDeviceRequest {
        val item =
            RemoteBatchItem(
                deviceId,
                service = RemoteDeviceService.CONTROL,
                reason = "Build project",
                operations = listOf(RemoteDeviceService.EXEC),
            )
        return RemoteDeviceRequest(
            threadId,
            deviceId,
            actionId,
            reason = item.reason,
            callbackPrompt = followup,
            service = item.service,
            batch = RemoteBatch("[]", listOf(item)),
        )
    }

    private fun batchHost(execAction: RemoteDevicePolicyAction = RemoteDevicePolicyAction.ASK) =
        RemoteDeviceDirectoryEntry(
            id = deviceId,
            displayName = "Build Mac",
            accessAllowed = false,
            batchAccess = true,
            services =
                listOf(RemoteDeviceServicePolicy(RemoteDevicePolicyService.EXEC, execAction)),
        )

    private fun remoteDeviceService(
        directory: suspend () -> DirectorySnapshot,
        approveService:
            suspend (String, RemoteDeviceAccessTarget, String, RemoteDeviceDuration) -> Unit =
            { _, _, _, _ ->
                error("Unexpected approval")
            },
    ): RemoteDeviceActionService =
        testRemoteDeviceService(
            directory,
            approveService = { deviceId, target, threadId, duration, _ ->
                approveService(deviceId, target, threadId, duration)
            },
        )

    private fun setHostedContent(
        service: RemoteDeviceActionService,
        composer: ChatComposerService = TestComposer(),
        changes: Flow<Unit> = emptyFlow(),
        density: Density? = null,
        width: Dp? = null,
        onCards: (ConversationActionCards) -> Unit = {},
        content: @Composable () -> Unit,
    ) =
        compose.setRemoteDeviceCardContent(
            service,
            composer,
            changes,
            density = density,
            width = width,
            includeOverlayHost = true,
            onCards = onCards,
            content = content,
        )

    private fun waitForText(label: String) {
        compose.waitUntilAtLeastOneExists(hasText(label, substring = true), 5_000)
    }
}
