package ai.okou.android.chat

import ai.okou.android.ComposeRuleFixture
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.node
import ai.okou.android.remotedevices.RemoteDeviceDuration
import ai.okou.android.remotedevices.RemoteDeviceHostLiveState
import ai.okou.android.tag
import ai.okou.android.text
import ai.okou.android.withKeyboardInput
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.waitUntilAtLeastOneExists
import androidx.compose.ui.test.waitUntilDoesNotExist
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.net.ConnectException
import java.net.URLEncoder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
internal class RemoteDeviceBatchOverlayTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()
    private val threadId = "11111111-1111-4111-8111-111111111111"
    private val otherThreadId = "44444444-4444-4444-8444-444444444444"
    private val deviceId = "22222222-2222-4222-8222-222222222222"
    private val actionId = "33333333-3333-4333-8333-333333333333"
    private val openableCard = hasTestTag("remote_device_approval_card") and hasClickAction()
    private val inSheet = hasAnyAncestor(hasTestTag("remote_device_batch_sheet"))

    @Test
    fun batchCardWaitsForLoadOpensThroughSharedOverlayHostAndDismissesOnChatSwitch() {
        val directoryGate = CompletableDeferred<RemoteDeviceDirectorySnapshot>()
        val request = batchRequest()
        lateinit var cards: ConversationActionCards
        try {
            setHostedContent(
                service = remoteDeviceService(directory = { directoryGate.await() }),
                onCards = { cards = it },
            ) {
                RemoteDeviceConversationCard(request)
            }
            // Until the directory resolves there is nothing to review.
            onCard("Loading request…").assertIsDisplayed()
            compose.onAllNodes(hasClickAction()).assertCountEquals(0)
            compose.runOnIdle {
                cards.onConversationChanged(threadId)
                directoryGate.complete(RemoteDeviceDirectorySnapshot(listOf(batchHost())))
            }
            openCard()
            compose.onNodeWithTag("remote_device_batch_sheet").assertIsDisplayed()
            listOf("Build Mac", "Run commands", "Build project", "Access duration", "Allow")
                .forEach { sheetText(it).assertIsDisplayed() }
            // Single-overlay mutual exclusion prevents opening a second review overlay.
            compose.runOnIdle {
                assertFalse(cards.showOverlay(ConversationCardOverlay.RemoteBatch(request)))
            }
            // Selecting a duration and dismissing overlays on chat switch closes the sheet and
            // resets choice.
            sheetText("1 hour").performClick()
            compose.onNodeWithText("24 hours").performClick()
            sheetText("24 hours").assertIsDisplayed()
            compose.runOnIdle { cards.onConversationChanged(otherThreadId) }
            compose.onNodeWithTag("remote_device_batch_sheet").assertDoesNotExist()
            compose.runOnIdle { cards.onConversationChanged(threadId) }
            openCard()
            sheetText("1 hour").assertIsDisplayed()
        } finally {
            directoryGate.cancel()
        }
    }

    @Test
    fun markdownRejectsCrossChatRequestsAndReleasesTheReviewWhenTheDeviceDisappears() {
        val items =
            """[{"deviceId":"$deviceId","service":"control","reason":"Build","operations":["exec"]}]"""
        fun link(thread: String) =
            "$RemoteBatchPath?threadId=$thread&actionId=$actionId&callbackPrompt=Continue" +
                "&items=${URLEncoder.encode(items, "UTF-8")}"
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var devices = listOf(batchHost())
        setHostedContent(
            service = remoteDeviceService(directory = { RemoteDeviceDirectorySnapshot(devices) }),
            changes = changes,
        ) {
            HistoryMarkdown(
                source = "[Other chat](${link(otherThreadId)})\n\n[This chat](${link(threadId)})",
                style = MaterialTheme.typography.bodyLarge,
                artifacts = null,
                messageId = "reply",
                artifactTurnKey = "reply",
                actionContext = ConversationActionContext(threadId),
            )
        }
        text("Action unavailable").assertIsDisplayed()
        text("Review").performClick()
        sheetText("Build Mac").assertIsDisplayed()
        sheetText("1 hour").performClick()
        text("24 hours").performClick()
        sheetText("24 hours").assertIsDisplayed()
        compose.emitUnitChange(changes) { devices = emptyList() }
        tag("remote_device_batch_sheet").assertDoesNotExist()
        compose.onAllNodesWithText("Action unavailable").assertCountEquals(2)
        compose.emitUnitChange(changes) { devices = listOf(batchHost()) }
        text("Review").performClick()
        sheetText("1 hour").assertIsDisplayed()
    }

    @Test
    fun batchSheetRestoresKeyboardFocusAndRetainsPendingAllowAndContinueStates() {
        val approveGate = CompletableDeferred<Unit>()
        val firstSendGate = CompletableDeferred<Unit>()
        val retrySendGate = CompletableDeferred<Unit>()
        var execAction = RemoteDevicePolicyAction.ASK
        val recordedDurations = mutableListOf<RemoteDeviceDuration>()
        var failFirstSend = true
        compose.withKeyboardInput {
            try {
                val request = batchRequest(followup = "Continue")
                val service =
                    remoteDeviceService(
                        directory = {
                            RemoteDeviceDirectorySnapshot(listOf(batchHost(execAction)))
                        },
                        approveService = { _, _, _, duration ->
                            recordedDurations += duration
                            approveGate.await()
                            execAction = RemoteDevicePolicyAction.ALLOW
                        },
                    )
                val composer = TestChatComposerService {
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
                compose.onNode(openableCard).assertIsDisplayed().focusAndClick()
                closeSheet()
                compose.onNode(openableCard).assertIsFocused().performClick()
                sheetText("1 hour").performClick()
                compose.onNodeWithText("24 hours").performClick()
                sheetText("Allow").focusAndClick()
                sheetText("Allowing access…").assertIsNotEnabled().assertIsFocused()
                onClose().assertIsNotEnabled()
                approveGate.complete(Unit)
                waitForText("Sending…")
                sheetText("Sending…").assertIsNotEnabled().assertIsFocused()
                onClose().assertIsNotEnabled()
                firstSendGate.complete(Unit)
                waitForText("Continue")
                val followupFailed =
                    compose.activity.getString(
                        UiR.string.conversation_action_access_followup_failed,
                    )
                sheetText(followupFailed).assertIsDisplayed()
                sheetText("Continue").assertIsEnabled().assertIsFocused().performClick()
                sheetText("Sending…").assertIsNotEnabled().assertIsFocused()
                retrySendGate.complete(Unit)
                waitForText("Follow-up sent")
                compose.onNodeWithTag("remote_device_batch_sheet").assertDoesNotExist()
                assertEquals(listOf(RemoteDeviceDuration.HOURS_24), recordedDurations)
            } finally {
                approveGate.complete(Unit)
                firstSendGate.complete(Unit)
                retrySendGate.complete(Unit)
            }
        }
    }

    @Test
    fun openReviewKeepsItsDurationWhileAComputerDisconnectsAndReconnects() {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var status = RemoteDeviceHostLiveState.Online
        val request = batchRequest(followup = "Continue")
        val host = batchHost().copy(ownedDesktopHostIds = listOf("host"))
        setHostedContent(
            service =
                testRemoteDeviceService(
                    directory = { RemoteDeviceDirectorySnapshot(listOf(host)) },
                    presence = { status },
                ),
            changes = changes,
        ) {
            RemoteDeviceConversationCard(request)
        }
        openCard()
        sheetText("1 hour").performClick()
        compose.onNodeWithText("24 hours").performClick()
        sheetText("Allow").assertIsEnabled()
        emitChange(changes) { status = RemoteDeviceHostLiveState.Offline }
        sheetText("Offline").assertIsDisplayed()
        sheetText("Allow").assertIsNotEnabled()
        onClose().assertIsEnabled()
        emitChange(changes) { status = RemoteDeviceHostLiveState.Online }
        sheetText("24 hours").assertIsDisplayed()
        sheetText("Allow").assertIsEnabled()
        sheetText("Offline").assertDoesNotExist()
    }

    @Test
    fun singleRemoteCardKeepsAccessDurationLabelVisibleAtNarrowScaleAndRetainsSelectionOffscreen() {
        var mounted by mutableStateOf(true)
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var status = RemoteDeviceHostLiveState.Online
        val host = batchHost().copy(ownedDesktopHostIds = listOf("host"))
        val request =
            RemoteDeviceRequest(
                threadId = threadId,
                deviceId = deviceId,
                actionId = actionId,
                reason = "Run the build",
                callbackPrompt = null,
                service = RemoteDeviceService.EXEC,
            )
        setHostedContent(
            service =
                testRemoteDeviceService(
                    directory = { RemoteDeviceDirectorySnapshot(listOf(host)) },
                    presence = { status },
                ),
            changes = changes,
            density = Density(1f, 2f),
            width = 272.dp,
        ) {
            if (mounted) RemoteDeviceConversationCard(request)
        }
        compose.openApproval("remote_device_approval_card")
        compose.onApprovalText("Access duration").performScrollTo().assertIsDisplayed()
        compose.onApprovalText("1 hour").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("24 hours").performClick()
        compose.onApprovalText("Access duration").performScrollTo().assertIsDisplayed()
        compose.onApprovalText("24 hours").performScrollTo().assertIsDisplayed()
        compose.onApprovalText("Allow").assertIsDisplayed()
        compose.onApprovalText("Cancel request").assertIsDisplayed()
        emitChange(changes) { status = RemoteDeviceHostLiveState.Offline }
        compose.onApprovalText("Offline").assertIsDisplayed().assertIsNotEnabled()
        compose.onApprovalText("24 hours").performScrollTo().assertIsDisplayed()
        emitChange(changes) { status = RemoteDeviceHostLiveState.Online }
        compose.onApprovalText("Allow").assertIsEnabled()
        // Scrolling offscreen and remounting must preserve the chosen duration from the model.
        compose.runOnIdle { mounted = false }
        compose.onApprovalText("24 hours").assertDoesNotExist()
        compose.runOnIdle { mounted = true }
        compose.openApproval("remote_device_approval_card")
        compose.onApprovalText("Access duration").performScrollTo().assertIsDisplayed()
        compose.onApprovalText("24 hours").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun batchSheetDismissAfterFollowupFailureReturnsFocusToTheCardAndSurfacesDirectoryErrors() {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var execAction = RemoteDevicePolicyAction.ASK
        var failDirectory = false
        compose.withKeyboardInput {
            val request = batchRequest(followup = "Continue")
            val service =
                remoteDeviceService(
                    directory = {
                        if (failDirectory) throw ApiFailure.IncompatibleResponse()
                        RemoteDeviceDirectorySnapshot(listOf(batchHost(execAction)))
                    },
                    approveService = { _, _, _, _ -> execAction = RemoteDevicePolicyAction.ALLOW },
                )
            val composer = TestChatComposerService {
                throw ApiFailure.Network(ConnectException("Offline"))
            }
            setHostedContent(service = service, composer = composer, changes = changes) {
                RemoteDeviceConversationCard(request)
            }
            compose.waitUntilAtLeastOneExists(openableCard, 5_000)
            compose.onNode(openableCard).assertIsDisplayed().focusAndClick()
            compose.onNodeWithTag("remote_device_batch_sheet").assertIsDisplayed()
            // Directory refresh failure while sheet is open surfaces check-failed over Access
            // allowed.
            emitChange(changes) { execAction = RemoteDevicePolicyAction.ALLOW }
            compose.onAllNodes(hasText("Access allowed") and inSheet).assertCountEquals(2)
            sheetText("Continue").assertIsEnabled()
            emitChange(changes) { failDirectory = true }
            val checkFailed =
                compose.activity.getString(UiR.string.conversation_action_check_failed)
            sheetText(checkFailed).assertIsDisplayed()
            sheetText("Continue").assertIsNotEnabled()
            // Recover, approve with failing follow-up, then dismiss -> focus returns to the card.
            emitChange(changes) {
                failDirectory = false
                execAction = RemoteDevicePolicyAction.ASK
            }
            sheetText("Allow").assertIsEnabled().performClick()
            waitForText("Continue")
            closeSheet()
            compose.onNode(openableCard).assertIsDisplayed().assertIsFocused()
        }
    }

    @Test
    fun keyboardApprovalOfFollowupFreeBatchClosesOverlayWithoutUnattachedFocusCrash() {
        var execAction = RemoteDevicePolicyAction.ASK
        compose.withKeyboardInput {
            val request = batchRequest(followup = null)
            val service =
                remoteDeviceService(
                    directory = { RemoteDeviceDirectorySnapshot(listOf(batchHost(execAction))) },
                    approveService = { _, _, _, _ -> execAction = RemoteDevicePolicyAction.ALLOW },
                )
            setHostedContent(service = service) { RemoteDeviceConversationCard(request) }
            compose.waitUntilAtLeastOneExists(openableCard, 5_000)
            compose.onNode(openableCard).assertIsDisplayed().focusAndClick()
            compose.onNodeWithTag("remote_device_batch_sheet").assertIsDisplayed()
            sheetText("Allow").assertIsEnabled().performClick()
            compose.onNodeWithTag("remote_device_batch_sheet").assertDoesNotExist()
            onCard("Access allowed").assertIsDisplayed()
        }
    }

    private fun openCard() {
        compose.waitUntilAtLeastOneExists(openableCard, 5_000)
        compose.onNode(openableCard).performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("remote_device_batch_sheet"), 5_000)
    }

    private fun closeSheet() {
        onClose().performClick()
        compose.waitUntilDoesNotExist(hasTestTag("remote_device_batch_sheet"), 5_000)
    }

    private fun onCard(text: String) =
        compose.onNode(
            hasTestTag("remote_device_approval_card") and hasText(text, substring = true),
        )

    private fun onClose() = compose.onNode(hasContentDescription("Close") and inSheet)

    private fun sheetText(label: String) = node(hasText(label) and inSheet)

    private fun batchRequest(followup: String? = null): RemoteDeviceRequest {
        val item =
            RemoteBatchItem(
                deviceId = deviceId,
                service = RemoteDeviceService.CONTROL,
                reason = "Build project",
                operations = listOf(RemoteDeviceService.EXEC),
            )
        return RemoteDeviceRequest(
            threadId = threadId,
            deviceId = deviceId,
            actionId = actionId,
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
                listOf(RemoteDeviceServicePolicy(RemoteDevicePolicyService.EXEC, execAction, null)),
        )

    private fun remoteDeviceService(
        directory: suspend () -> RemoteDeviceDirectorySnapshot,
        approveService:
            suspend (String, RemoteDeviceAccessTarget, String, RemoteDeviceDuration) -> Unit =
            { _, _, _, _ ->
                error("Unexpected approval")
            },
    ): RemoteDeviceActionService =
        testRemoteDeviceService(
            directory = directory,
            approveService = { deviceId, target, threadId, duration, _ ->
                approveService(deviceId, target, threadId, duration)
            },
        )

    private fun setHostedContent(
        service: RemoteDeviceActionService,
        composer: ChatComposerService = TestChatComposerService(),
        changes: Flow<Unit> = emptyFlow(),
        density: Density? = null,
        width: Dp? = null,
        onCards: (ConversationActionCards) -> Unit = {},
        content: @Composable () -> Unit,
    ) {
        compose.setRemoteDeviceCardContent(
            service = service,
            composer = composer,
            changes = changes,
            density = density,
            width = width,
            includeOverlayHost = true,
            onCards = onCards,
            content = content,
        )
    }

    private fun emitChange(changes: MutableSharedFlow<Unit>, update: () -> Unit) {
        compose.runOnIdle {
            update()
            check(changes.tryEmit(Unit))
        }
    }

    private fun waitForText(label: String) {
        compose.waitUntilAtLeastOneExists(hasText(label, substring = true), 5_000)
    }
}
