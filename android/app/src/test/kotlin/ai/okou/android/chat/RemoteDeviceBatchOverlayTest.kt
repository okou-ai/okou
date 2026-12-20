package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.remotedevices.RemoteDeviceDuration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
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
import androidx.test.platform.app.InstrumentationRegistry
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
        setHostedContent(
            service = remoteDeviceService(directory = { directoryGate.await() }),
            onCards = { cards = it },
        ) {
            RemoteDeviceConversationCard(request)
        }

        // Before directory resolves, stay blank until 250ms then show skeleton and withhold Review.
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
        compose.onNode(hasText("Build Mac") and inSheet).assertIsDisplayed()
        compose.onNode(hasText("Run commands") and inSheet).assertIsDisplayed()
        compose.onNode(hasText("Build project") and inSheet).assertIsDisplayed()
        compose.onNode(hasText("Access duration") and inSheet).assertIsDisplayed()
        compose.onNode(hasText("Cancel") and inSheet).assertIsDisplayed()
        compose.onNode(hasText("Allow") and inSheet).assertIsDisplayed()

        // Single-overlay mutual exclusion prevents opening a second review overlay.
        compose.runOnIdle {
            assertFalse(cards.showOverlay(ConversationCardOverlay.RemoteBatch(request)))
        }

        // Selecting a duration and dismissing overlays on chat switch closes the sheet and resets
        // choice.
        compose.onNode(hasText("1 hour") and inSheet).performClick()
        compose.onNodeWithText("24 hours").performClick()
        compose.onNode(hasText("24 hours") and inSheet).assertIsDisplayed()

        compose.runOnIdle { cards.dismissOverlays() }
        compose.onNodeWithTag("remote_device_batch_sheet").assertDoesNotExist()

        compose.onNodeWithText("Review").performClick()
        compose.onNode(hasText("1 hour") and inSheet).assertIsDisplayed()
    }

    @Test
    fun batchSheetRestoresKeyboardFocusAndRetainsPendingAllowAndContinueStates() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val approveGate = CompletableDeferred<Unit>()
        val firstSendGate = CompletableDeferred<Unit>()
        val retrySendGate = CompletableDeferred<Unit>()
        var execAction = RemoteDevicePolicyAction.ASK
        val recordedDurations = mutableListOf<RemoteDeviceDuration>()
        var failFirstSend = true
        try {
            compose.activityRule.scenario.recreate()
            val request = batchRequest(followup = "Continue")
            val service =
                remoteDeviceService(
                    directory = { RemoteDeviceDirectorySnapshot(listOf(batchHost(execAction))) },
                    approveService = { _, _, _, duration ->
                        recordedDurations += duration
                        approveGate.await()
                        execAction = RemoteDevicePolicyAction.ALLOW
                    },
                )
            val composer =
                object : ChatComposerService by TestChatComposerService() {
                    override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                        if (failFirstSend) {
                            failFirstSend = false
                            firstSendGate.await()
                            throw ApiFailure.Network(ConnectException("Offline"))
                        }
                        retrySendGate.await()
                        return AcceptedInput(threadId, "2026-11-18T00:00:00.000Z")
                    }
                }
            setHostedContent(service = service, composer = composer) {
                RemoteDeviceConversationCard(request)
            }

            val review = compose.onNodeWithText("Review").assertIsDisplayed().assertIsEnabled()
            review.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            review.assertIsFocused().performClick()

            compose.onNode(hasText("Cancel") and inSheet).performClick()
            compose.onNodeWithTag("remote_device_batch_sheet").assertDoesNotExist()
            compose.onNodeWithText("Review").assertIsFocused().performClick()

            compose.onNode(hasText("1 hour") and inSheet).performClick()
            compose.onNodeWithText("24 hours").performClick()

            val allow = compose.onNode(hasText("Allow") and inSheet)
            allow.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            allow.assertIsFocused().performClick()
            compose
                .onNode(hasText("Allowing access…") and inSheet)
                .assertIsNotEnabled()
                .assertIsFocused()
            compose.onNode(hasText("Cancel") and inSheet).assertIsNotEnabled()

            approveGate.complete(Unit)
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("Sending…").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(hasText("Sending…") and inSheet).assertIsNotEnabled().assertIsFocused()
            compose.onNode(hasText("Cancel") and inSheet).assertIsNotEnabled()

            firstSendGate.complete(Unit)
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("Continue").fetchSemanticsNodes().isNotEmpty()
            }
            val followupFailed =
                compose.activity.getString(UiR.string.conversation_action_access_followup_failed)
            compose.onNode(hasText(followupFailed) and inSheet).assertIsDisplayed()
            val continueButton = compose.onNode(hasText("Continue") and inSheet)
            continueButton.assertIsEnabled().assertIsFocused().performClick()
            compose.onNode(hasText("Sending…") and inSheet).assertIsNotEnabled().assertIsFocused()

            retrySendGate.complete(Unit)
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("Follow-up sent").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("remote_device_batch_sheet").assertDoesNotExist()
            assertEquals(listOf(RemoteDeviceDuration.HOURS_24), recordedDurations)
        } finally {
            approveGate.complete(Unit)
            firstSendGate.complete(Unit)
            retrySendGate.complete(Unit)
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun batchSheetAutoClosesWhenBatchCapabilityBecomesDisabled() {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var batchesEnabled = true
        val request = batchRequest()
        setHostedContent(
            service =
                remoteDeviceService(
                    directory = { RemoteDeviceDirectorySnapshot(listOf(batchHost())) },
                ),
            changes = changes,
            batchEnabled = { batchesEnabled },
        ) {
            RemoteDeviceConversationCard(request)
        }

        compose.onNodeWithText("Review").performClick()
        compose.onNodeWithTag("remote_device_batch_sheet").assertIsDisplayed()

        compose.runOnIdle {
            batchesEnabled = false
            check(changes.tryEmit(Unit))
        }
        compose.onNodeWithTag("remote_device_batch_sheet").assertDoesNotExist()
        compose.onNodeWithText("Action unavailable").assertIsDisplayed()
    }

    @Test
    fun singleRemoteCardKeepsAccessDurationLabelVisibleAtNarrowScaleAndRetainsSelectionOffscreen() {
        var mounted by mutableStateOf(true)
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
                remoteDeviceService(
                    directory = { RemoteDeviceDirectorySnapshot(listOf(batchHost())) },
                ),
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

        // Scrolling offscreen and remounting must preserve the chosen duration from the model.
        compose.runOnIdle { mounted = false }
        compose.onNodeWithText("24 hours").assertDoesNotExist()
        compose.runOnIdle { mounted = true }
        compose.onNodeWithText("Access duration").assertIsDisplayed()
        compose.onNodeWithText("24 hours").assertIsDisplayed()
    }

    @Test
    fun batchSheetDismissAfterFollowupFailureReturnsFocusToContinueAndSurfacesDirectoryErrors() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var execAction = RemoteDevicePolicyAction.ASK
        var failDirectory = false
        try {
            compose.activityRule.scenario.recreate()
            val request = batchRequest(followup = "Continue")
            val service =
                remoteDeviceService(
                    directory = {
                        if (failDirectory) throw ApiFailure.IncompatibleResponse()
                        RemoteDeviceDirectorySnapshot(listOf(batchHost(execAction)))
                    },
                    approveService = { _, _, _, _ -> execAction = RemoteDevicePolicyAction.ALLOW },
                )
            val composer =
                object : ChatComposerService by TestChatComposerService() {
                    override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                        throw ApiFailure.Network(ConnectException("Offline"))
                    }
                }
            setHostedContent(service = service, composer = composer, changes = changes) {
                RemoteDeviceConversationCard(request)
            }

            val review = compose.onNodeWithText("Review").assertIsDisplayed()
            review.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            review.assertIsFocused().performClick()
            compose.onNodeWithTag("remote_device_batch_sheet").assertIsDisplayed()

            // Directory refresh failure while sheet is open surfaces check-failed over Access
            // allowed.
            execAction = RemoteDevicePolicyAction.ALLOW
            compose.runOnIdle { check(changes.tryEmit(Unit)) }
            compose.onNode(hasText("Access allowed") and inSheet).assertIsDisplayed()
            compose.onNode(hasText("Continue") and inSheet).assertIsEnabled()

            failDirectory = true
            compose.runOnIdle { check(changes.tryEmit(Unit)) }
            val checkFailed =
                compose.activity.getString(UiR.string.conversation_action_check_failed)
            compose.onNode(hasText(checkFailed) and inSheet).assertIsDisplayed()
            compose.onNode(hasText("Continue") and inSheet).assertIsNotEnabled()

            // Recover, approve with failing follow-up, then dismiss -> focus returns to Continue.
            failDirectory = false
            execAction = RemoteDevicePolicyAction.ASK
            compose.runOnIdle { check(changes.tryEmit(Unit)) }
            compose.onNode(hasText("Allow") and inSheet).assertIsEnabled().performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("Continue").fetchSemanticsNodes().isNotEmpty()
            }

            compose.onNode(hasText("Cancel") and inSheet).performClick()
            compose.onNodeWithTag("remote_device_batch_sheet").assertDoesNotExist()
            compose.onNodeWithText("Continue").assertIsDisplayed().assertIsFocused()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun keyboardApprovalOfFollowupFreeBatchClosesOverlayWithoutUnattachedFocusCrash() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        var execAction = RemoteDevicePolicyAction.ASK
        try {
            compose.activityRule.scenario.recreate()
            val request = batchRequest(followup = null)
            val service =
                remoteDeviceService(
                    directory = { RemoteDeviceDirectorySnapshot(listOf(batchHost(execAction))) },
                    approveService = { _, _, _, _ -> execAction = RemoteDevicePolicyAction.ALLOW },
                )
            setHostedContent(service = service) { RemoteDeviceConversationCard(request) }

            val review = compose.onNodeWithText("Review").assertIsDisplayed()
            review.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            review.assertIsFocused().performClick()
            compose.onNodeWithTag("remote_device_batch_sheet").assertIsDisplayed()

            compose.onNode(hasText("Allow") and inSheet).assertIsEnabled().performClick()
            compose.onNodeWithTag("remote_device_batch_sheet").assertDoesNotExist()
            compose.onNodeWithText("Access allowed").assertIsDisplayed()
            compose.onNodeWithText("Review").assertDoesNotExist()
            compose.onNodeWithText("Continue").assertDoesNotExist()
        } finally {
            instrumentation.resetInTouchMode()
        }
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
        object : RemoteDeviceActionService {
            override suspend fun remoteDeviceDirectory() = directory()

            override suspend fun approveRemoteConnection(threadId: String, deviceId: String) =
                error("Unexpected connection approval")

            override suspend fun approveRemoteDeviceService(
                deviceId: String,
                target: RemoteDeviceAccessTarget,
                threadId: String,
                duration: RemoteDeviceDuration,
                batch: RemoteDeviceRequest?,
            ) {
                approveService(deviceId, target, threadId, duration)
            }
        }

    private fun setHostedContent(
        service: RemoteDeviceActionService,
        composer: ChatComposerService = TestChatComposerService(),
        changes: Flow<Unit> = emptyFlow(),
        batchEnabled: suspend () -> Boolean = { true },
        density: Density? = null,
        width: Dp? = null,
        onCards: (ConversationActionCards) -> Unit = {},
        content: @androidx.compose.runtime.Composable () -> Unit,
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
                                batchEnabled = batchEnabled,
                            ),
                    )
                }
            }
            onCards(cards)
            val body: @androidx.compose.runtime.Composable () -> Unit = {
                OkouTheme(dark = false) {
                    if (width != null) Box(Modifier.width(width)) { content() } else content()
                    ConversationCardOverlayHost(cards)
                }
            }
            if (density != null) {
                CompositionLocalProvider(
                    LocalConversationActionCards provides cards,
                    LocalDensity provides density,
                    content = body,
                )
            } else {
                CompositionLocalProvider(
                    LocalConversationActionCards provides cards,
                    content = body,
                )
            }
        }
    }
}
