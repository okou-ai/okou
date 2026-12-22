package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.remotedevices.RemoteDeviceDuration
import ai.okou.android.remotedevices.RemoteDeviceHostLiveState
import ai.okou.android.withKeyboardInput
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import java.net.ConnectException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class RemoteDeviceBatchOverlayTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val threadId = "11111111-1111-4111-8111-111111111111"
    private val deviceId = "22222222-2222-4222-8222-222222222222"
    private val actionId = "33333333-3333-4333-8333-333333333333"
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

            // Before directory resolves, stay blank until 250ms then show skeleton and withhold
            // Review.
            compose.onNodeWithTag("remote_device_name_skeleton").assertDoesNotExist()
            compose.onNodeWithText("Review").assertDoesNotExist()
            compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithTag("remote_device_name_skeleton").assertIsDisplayed()
            compose.onNodeWithText("Review").assertDoesNotExist()

            compose.runOnIdle {
                directoryGate.complete(RemoteDeviceDirectorySnapshot(listOf(batchHost())))
            }
            compose.onNodeWithText("Review").assertIsDisplayed().assertIsEnabled().performClick()

            compose.onNodeWithTag("remote_device_batch_sheet").assertIsDisplayed()
            listOf(
                    "Build Mac",
                    "Run commands",
                    "Build project",
                    "Access duration",
                    "Cancel",
                    "Allow",
                )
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

            compose.runOnIdle { cards.dismissOverlays() }
            compose.onNodeWithTag("remote_device_batch_sheet").assertDoesNotExist()

            compose.onNodeWithText("Review").performClick()
            sheetText("1 hour").assertIsDisplayed()
        } finally {
            directoryGate.cancel()
        }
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

                compose
                    .onNodeWithText("Review")
                    .assertIsDisplayed()
                    .assertIsEnabled()
                    .focusAndClick()

                sheetText("Cancel").performClick()
                compose.onNodeWithTag("remote_device_batch_sheet").assertDoesNotExist()
                compose.onNodeWithText("Review").assertIsFocused().performClick()

                sheetText("1 hour").performClick()
                compose.onNodeWithText("24 hours").performClick()

                sheetText("Allow").focusAndClick()
                sheetText("Allowing access…").assertIsNotEnabled().assertIsFocused()
                sheetText("Cancel").assertIsNotEnabled()

                approveGate.complete(Unit)
                waitForText("Sending…")
                sheetText("Sending…").assertIsNotEnabled().assertIsFocused()
                sheetText("Cancel").assertIsNotEnabled()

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

        compose.onNodeWithText("Review").performClick()
        sheetText("1 hour").performClick()
        compose.onNodeWithText("24 hours").performClick()
        sheetText("Allow").assertIsEnabled()

        emitChange(changes) { status = RemoteDeviceHostLiveState.Offline }
        sheetText("Offline").assertIsDisplayed()
        sheetText("Allow").assertIsNotEnabled()
        sheetText("Cancel").assertIsEnabled()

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

        compose.onNodeWithText("Access duration").assertIsDisplayed()
        compose.onNodeWithText("1 hour").assertIsDisplayed().performClick()
        compose.onNodeWithText("24 hours").performClick()
        compose.onNodeWithText("Access duration").assertIsDisplayed()
        compose.onNodeWithText("24 hours").assertIsDisplayed()
        assertTrue(compose.onNodeWithText("Allow").getUnclippedBoundsInRoot().right <= 272.dp)
        assertTrue(compose.onNodeWithText("Cancel").getUnclippedBoundsInRoot().right <= 272.dp)

        emitChange(changes) { status = RemoteDeviceHostLiveState.Offline }
        compose.onNodeWithText("Offline").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("24 hours").assertIsDisplayed()
        emitChange(changes) { status = RemoteDeviceHostLiveState.Online }
        compose.onNodeWithText("Allow").assertIsEnabled()

        // Scrolling offscreen and remounting must preserve the chosen duration from the model.
        compose.runOnIdle { mounted = false }
        compose.onNodeWithText("24 hours").assertDoesNotExist()
        compose.runOnIdle { mounted = true }
        compose.onNodeWithText("Access duration").assertIsDisplayed()
        compose.onNodeWithText("24 hours").assertIsDisplayed()
    }

    @Test
    fun batchSheetDismissAfterFollowupFailureReturnsFocusToContinueAndSurfacesDirectoryErrors() {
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

            compose.onNodeWithText("Review").assertIsDisplayed().focusAndClick()
            compose.onNodeWithTag("remote_device_batch_sheet").assertIsDisplayed()

            // Directory refresh failure while sheet is open surfaces check-failed over Access
            // allowed.
            emitChange(changes) { execAction = RemoteDevicePolicyAction.ALLOW }
            sheetText("Access allowed").assertIsDisplayed()
            sheetText("Continue").assertIsEnabled()

            emitChange(changes) { failDirectory = true }
            val checkFailed =
                compose.activity.getString(UiR.string.conversation_action_check_failed)
            sheetText(checkFailed).assertIsDisplayed()
            sheetText("Continue").assertIsNotEnabled()

            // Recover, approve with failing follow-up, then dismiss -> focus returns to Continue.
            emitChange(changes) {
                failDirectory = false
                execAction = RemoteDevicePolicyAction.ASK
            }
            sheetText("Allow").assertIsEnabled().performClick()
            waitForText("Continue")

            sheetText("Cancel").performClick()
            compose.onNodeWithTag("remote_device_batch_sheet").assertDoesNotExist()
            compose.onNodeWithText("Continue").assertIsDisplayed().assertIsFocused()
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

            compose.onNodeWithText("Review").assertIsDisplayed().focusAndClick()
            compose.onNodeWithTag("remote_device_batch_sheet").assertIsDisplayed()

            sheetText("Allow").assertIsEnabled().performClick()
            compose.onNodeWithTag("remote_device_batch_sheet").assertDoesNotExist()
            compose.onNodeWithText("Access allowed").assertIsDisplayed()
            compose.onNodeWithText("Review").assertDoesNotExist()
            compose.onNodeWithText("Continue").assertDoesNotExist()
        }
    }

    private fun sheetText(label: String) = compose.onNode(hasText(label) and inSheet)

    private fun waitForText(label: String) {
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun emitChange(changes: MutableSharedFlow<Unit>, update: () -> Unit) {
        compose.runOnIdle {
            update()
            check(changes.tryEmit(Unit))
        }
    }

    private fun SemanticsNodeInteraction.focusAndClick() {
        performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        assertIsFocused().performClick()
    }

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

    private fun batchHost(
        execAction: RemoteDevicePolicyAction = RemoteDevicePolicyAction.ASK,
    ) =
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
        compose.setContent {
            val cards = viewModel {
                ConversationActionCards.forTesting(
                    changes.map { ChatChanges(remoteDevices = true) },
                ) { scope ->
                    ConversationActionCardStores(
                        remoteDeviceActions =
                            RemoteDeviceActionModel(
                                service,
                                ChatActionContinuation(composer),
                                scope,
                                {},
                                {},
                            ),
                    )
                }
            }
            onCards(cards)
            val providers =
                listOfNotNull(
                    LocalConversationActionCards provides cards,
                    density?.let { LocalDensity provides it },
                )
            CompositionLocalProvider(*providers.toTypedArray()) {
                OkouTheme(dark = false) {
                    if (width != null) Box(Modifier.width(width)) { content() } else content()
                    ConversationCardOverlayHost(cards)
                }
            }
        }
    }
}
