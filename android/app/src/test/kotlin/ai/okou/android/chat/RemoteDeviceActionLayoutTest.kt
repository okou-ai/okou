package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.RemoteDeviceAccessTarget as AccessTarget
import ai.okou.android.chat.RemoteDevicePolicyAction as PolicyAction
import ai.okou.android.chat.RemoteDevicePolicyService as PolicyService
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.designsystem.foundations.OkouLightColors
import ai.okou.android.feature.remotedevices.R as RemoteDevicesR
import ai.okou.android.remotedevices.RemoteDeviceDuration
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.viewmodel.compose.viewModel
import java.net.ConnectException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class RemoteDeviceActionLayoutTest : ActivityComposeFixture() {
    private val animationScale = mutableFloatStateOf(1f)
    override val composeEffectContext = TestMotionDurationScale(animationScale)
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val deviceId = "11111111-1111-4111-8111-111111111111"
    private val actionId = "22222222-2222-4222-8222-222222222222"
    private val approval =
        "/chats/$threadId?remoteConnectionApproval=$deviceId&actionId=$actionId&reason=Check+the+desktop"

    @Test
    fun existingAccessOffersContinueAndReplacesFailedFollowupOnLaterReceipt() {
        data class Case(
            val failed: Boolean,
            val sent: MutableList<SendRequestVariant1>,
            val service: RemoteDeviceActionService,
            val composer: ChatComposerService,
            val history: MutableStateFlow<ConversationUiState>,
        )
        fun makeCase(failed: Boolean): Case {
            val sent = mutableListOf<SendRequestVariant1>()
            val composer = TestChatComposerService { request ->
                sent += request
                if (failed) throw httpError(403)
                AcceptedInput(threadId)
            }
            return Case(
                failed,
                sent,
                singleDeviceService({ controlDevice(PolicyAction.ALLOW) }),
                composer,
                MutableStateFlow(ConversationUiState()),
            )
        }
        var active by mutableStateOf(makeCase(failed = false))
        compose.setOkouContent {
            key(active.failed) {
                val cards =
                    viewModel(key = "existing-${active.failed}") {
                        ConversationActionCards.forTesting(emptyFlow()) { scope ->
                            ConversationActionCardStores(
                                remoteDeviceActions =
                                    RemoteDeviceActionModel(
                                        active.service,
                                        ChatActionContinuation(active.composer, active.history),
                                        scope,
                                        {},
                                        {},
                                    ),
                            )
                        }
                    }
                CompositionLocalProvider(*conversationActionCardLocals(cards)) {
                    RemoteDeviceApprovalCard(
                        request(followup = "Continue task"),
                        LocalConversationActionCards.current?.remoteDeviceActions,
                    )
                }
            }
        }
        for (failed in listOf(false, true)) {
            if (failed) compose.runOnIdle { active = makeCase(failed = true) }
            val case = active
            openCard()
            compose.onApprovalText("Access allowed").assertIsDisplayed()
            compose.onApprovalText("Allow for 1 hour").assertDoesNotExist()
            compose.onApprovalText("Continue").performClick()
            val initial =
                if (failed) "Access allowed. Couldn’t send the follow-up." else "Follow-up sent"
            compose.onApprovalText(initial).assertIsDisplayed()
            if (failed) compose.onApprovalText("Continue").assertIsDisplayed()
            else compose.onApprovalText("Continue").assertDoesNotExist()
            onIdle {
                case.history.value = historyWithInput(threadId, deviceId, FollowupDelivery.Revoked)
            }
            compose.onApprovalText(initial).assertIsDisplayed()
            onIdle { case.history.value = historyWithInput(threadId, actionId) }
            compose.onApprovalText("Follow-up sent").assertIsDisplayed()
            compose.onApprovalText("Continue").assertDoesNotExist()
            onIdle {
                case.history.value = historyWithInput(threadId, actionId, FollowupDelivery.Rejected)
            }
            compose.onApprovalText("Follow-up rejected").assertIsDisplayed()
            assertMissing(
                compose.onApprovalText("Follow-up sent"),
                compose.onApprovalText("Continue"),
            )
            assertEquals(actionId, case.sent.single().clientEventId)
        }
    }

    @Test
    fun deniedServiceShowsUnavailableAndRecoversWhenPolicyChangesToAsk() {
        val changes = changeFlow()
        var action = PolicyAction.DENY
        val service =
            singleDeviceService({
                val services = listOf(serviceItem(PolicyService.DESKTOP, action))
                device(name = "Build Mac", services = services)
            })
        setApprovalCard(
            service,
            request = request(reason = "Inspect UI", service = RemoteDeviceService.DESKTOP),
            changes = changes,
        )
        text("Action unavailable").assertIsDisplayed()
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)
        compose.emitUnitChange(changes) { action = PolicyAction.ASK }
        openCard()
        assertDisplayed(
            compose.onApprovalText("Build Mac"),
            compose.onApprovalText("Remote desktop"),
            compose.onApprovalText("Allow"),
        )
    }

    @Test
    fun failedDirectoryRefreshAfterFollowupFailureExplainsDisabledContinue() {
        val changes = changeFlow()
        var failDirectory = false
        val composer = TestChatComposerService { throw httpError(503) }
        val service =
            singleDeviceService({
                if (failDirectory) throw ApiFailure.IncompatibleResponse()
                device(
                    services = listOf(serviceItem(PolicyService.EXEC, PolicyAction.ALLOW)),
                    unifiedAccess = true,
                )
            })
        setApprovalCard(service, request(followup = "Continue"), composer, changes)
        val checkFailed = str(CardsR.string.conversation_action_check_failed)
        val followupFailed = str(CardsR.string.conversation_action_access_followup_failed)
        val continueLabel = str(CardsR.string.conversation_action_continue)
        openCard()
        compose.onApprovalText("Control this computer").assertDoesNotExist()
        compose
            .onApprovalText(str(RemoteDevicesR.string.chat_remote_mac_access_scope))
            .assertIsDisplayed()
        compose.onApprovalText(continueLabel).assertEnabledAndClick()
        compose.onApprovalText(followupFailed).assertIsDisplayed()
        compose.onApprovalText(continueLabel).assertIsEnabled()
        compose.emitUnitChange(changes) { failDirectory = true }
        assertDisplayed(compose.onApprovalText(checkFailed), compose.onApprovalText(followupFailed))
        compose.onApprovalText(continueLabel).assertIsNotEnabled()
        compose.emitUnitChange(changes) { failDirectory = false }
        compose.onApprovalText(followupFailed).assertIsDisplayed()
        compose.onApprovalText(checkFailed).assertDoesNotExist()
        compose.onApprovalText(continueLabel).assertIsEnabled()
    }

    @Test
    fun directoryRefreshFailurePreservesApprovalFailureAndAllowedOutcome() {
        val changes = changeFlow()
        var failDirectory = false
        var failApproval = true
        var control = PolicyAction.ASK
        val service =
            singleDeviceService(
                entry = {
                    if (failDirectory) throw ApiFailure.IncompatibleResponse()
                    controlDevice(control)
                },
                approveService = { _, _, _ ->
                    if (failApproval) throw ApiFailure.Network(ConnectException("Offline"))
                    control = PolicyAction.ALLOW
                },
            )
        setApprovalCard(service, request = request(followup = null), changes = changes)
        val checkFailed = str(CardsR.string.conversation_action_check_failed)
        val approvalFailed = str(RemoteDevicesR.string.chat_remote_approval_failed)
        val allowed = str(RemoteDevicesR.string.chat_remote_allowed)
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        openCard()
        compose.onApprovalText("Control this computer").assertIsDisplayed()
        compose.onApprovalText("Allow for 1 hour").performClick()
        compose.onApprovalText(approvalFailed).assertIsDisplayed()
        compose.emitUnitChange(changes) { failDirectory = true }
        assertDisplayed(compose.onApprovalText(approvalFailed), compose.onApprovalText(checkFailed))
        compose.assertStatusColor(approvalFailed, OkouLightColors.approvalDestructive)
        compose.assertStatusColor(checkFailed, colors.onSurfaceVariant)
        compose.emitUnitChange(changes) {
            failDirectory = false
            failApproval = false
        }
        compose.onApprovalText("Allow for 1 hour").performClick()
        compose.onApprovalText(allowed).assertIsDisplayed()
        compose.emitUnitChange(changes) { failDirectory = true }
        assertDisplayed(compose.onApprovalText(allowed), compose.onApprovalText(checkFailed))
    }

    @Test
    @KeyboardInput
    fun pendingAllowAndContinueRetainKeyboardFocusWhileDisabled() {
        val confirmation = CompletableDeferred<Unit>()
        val releaseFirstSend = CompletableDeferred<Unit>()
        val releaseRetrySend = CompletableDeferred<Unit>()

        completeOnExit(confirmation, releaseFirstSend, releaseRetrySend) {
            var control = PolicyAction.ASK
            val service =
                singleDeviceService(
                    entry = {
                        if (control == PolicyAction.ALLOW) confirmation.await()
                        controlDevice(control)
                    },
                    approveService = { _, _, _ -> control = PolicyAction.ALLOW },
                )
            var failFirstSend = true
            val composer = TestChatComposerService {
                if (failFirstSend) {
                    failFirstSend = false
                    releaseFirstSend.await()
                    throw ApiFailure.Network(ConnectException("Offline"))
                }
                releaseRetrySend.await()
                AcceptedInput(threadId, "2026-11-18T00:00:00.000Z")
            }
            setApprovalCard(service, request(followup = "Continue"), composer)
            openCard()
            compose.onApprovalText("Allow for 1 hour").focusAndClick()
            compose.onApprovalText("Allowing access…").assertIsNotEnabled().assertIsFocused()
            confirmation.complete(Unit)
            waitAny(hasText("Sending…") and inApprovalSheet, 5_000)
            compose.onApprovalText("Sending…").assertIsNotEnabled().assertIsFocused()
            compose.onApprovalText("Access allowed").assertIsDisplayed()
            releaseFirstSend.complete(Unit)
            val continueButton = compose.onApprovalText("Continue")
            waitAny(hasText("Continue") and inApprovalSheet, 5_000)
            continueButton.assertIsEnabled().assertIsFocused().performClick()
            compose.onApprovalText("Sending…").assertIsNotEnabled().assertIsFocused()
            compose.onApprovalText("Access allowed").assertIsDisplayed()
            releaseRetrySend.complete(Unit)
            compose
                .onApprovalText(str(CardsR.string.conversation_action_followup_sent))
                .assertIsDisplayed()
        }
    }

    private fun changeFlow() = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    private fun str(id: Int) = compose.activity.getString(id)

    private fun snapshotOf(vararg entries: RemoteDeviceDirectoryEntry) =
        RemoteDeviceDirectorySnapshot(entries.asList())

    private fun request(
        reason: String = "Check the desktop",
        followup: String? = null,
        service: RemoteDeviceService? = null,
    ) = RemoteDeviceRequest(threadId, deviceId, actionId, reason, followup, service)

    private fun controlDevice(action: PolicyAction = PolicyAction.ASK, name: String = "Desktop") =
        testControlDevice(deviceId, name, action).copy(accessDurations = listOf("1h"))

    private fun device(
        name: String = "Desktop",
        services: List<RemoteDeviceServicePolicy>,
        resourcePolicy: RemoteDeviceResourcePolicy? = null,
        unifiedAccess: Boolean? = null,
    ) =
        RemoteDeviceDirectoryEntry(
            id = deviceId,
            displayName = name,
            unifiedAccess = unifiedAccess,
            services = services,
            resourcePolicy = resourcePolicy,
        )

    private fun serviceItem(service: PolicyService, action: PolicyAction) =
        RemoteDeviceServicePolicy(service, action)

    private fun singleDeviceService(
        entry: suspend () -> RemoteDeviceDirectoryEntry,
        approveService: (suspend (String, AccessTarget, String) -> Unit)? = null,
    ) =
        remoteDeviceService(
            directory = { snapshotOf(entry()) },
            approveService = approveService,
        )

    private fun remoteDeviceService(
        directory: suspend () -> RemoteDeviceDirectorySnapshot,
        recordDuration: (RemoteDeviceDuration) -> Unit = {},
        approveService: (suspend (String, AccessTarget, String) -> Unit)? = null,
    ): RemoteDeviceActionService =
        testRemoteDeviceService(
            directory = directory,
            approveService = { deviceId, target, threadId, duration, _ ->
                recordDuration(duration)
                val approve = approveService ?: error("Unexpected service approval")
                approve(deviceId, target, threadId)
            },
        )

    private fun setApprovalCard(
        service: RemoteDeviceActionService,
        request: RemoteDeviceRequest = request(),
        composer: ChatComposerService = TestChatComposerService(),
        changes: Flow<Unit> = emptyFlow(),
        history: StateFlow<ConversationUiState>? = null,
        dark: Boolean = false,
    ) =
        compose.setRemoteDeviceCardContent(service, composer, changes, history, dark) {
            RemoteDeviceApprovalCard(
                request,
                LocalConversationActionCards.current?.remoteDeviceActions,
            )
        }

    private fun openCard() = compose.openApproval("remote_device_approval_card")
}
