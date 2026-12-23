package ai.okou.android.chat

import ai.okou.android.ComposeRuleFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestMotionDurationScale
import ai.okou.android.TestOkouApplication
import ai.okou.android.advance
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.assertDisplayed
import ai.okou.android.assertMissing
import ai.okou.android.bounds
import ai.okou.android.chat.RemoteDeviceAccessTarget as AccessTarget
import ai.okou.android.chat.RemoteDevicePolicyAction as PolicyAction
import ai.okou.android.chat.RemoteDevicePolicyService as PolicyService
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.remotedevices.R as RemoteDevicesR
import ai.okou.android.remotedevices.RemoteDeviceDuration
import ai.okou.android.resolvePalette
import ai.okou.android.runWithManualClock
import ai.okou.android.setOkouContent
import ai.okou.android.tag
import ai.okou.android.text
import ai.okou.android.waitAny
import ai.okou.android.withKeyboardInput
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import java.net.ConnectException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class RemoteDeviceActionLayoutTest : ComposeRuleFixture {
    private val animationScale = mutableFloatStateOf(1f)
    @get:Rule
    override val compose =
        createAndroidComposeRule<ComponentActivity>(
            ComposeUiTestConfig(TestMotionDurationScale(animationScale)),
        )

    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val deviceId = "11111111-1111-4111-8111-111111111111"
    private val actionId = "22222222-2222-4222-8222-222222222222"
    private val approval =
        "/chats/$threadId?remoteConnectionApproval=$deviceId&actionId=$actionId&reason=Check+the+desktop"

    @Test
    fun externalGrantAndReceiptReplaceTheApprovalControlsWithoutATap() {
        val changes = changeFlow()
        val history = MutableStateFlow(ConversationUiState())
        var granted = false
        val composer = TestChatComposerService { error("Passive refresh must not send") }
        val service = singleDeviceService({ device(accessAllowed = granted) })
        setApprovalCard(
            service,
            request = request(followup = "Continue"),
            composer = composer,
            changes = changes,
            history = history,
            dark = true,
        )
        text("Allow for 1 hour").assertIsDisplayed()
        compose.emitUnitChange(changes) { granted = true }
        text("Continue").assertIsDisplayed()
        compose.runOnIdle { history.value = historyWithInput(threadId, actionId) }
        text("Follow-up sent").assertIsDisplayed()
        text("Continue").assertDoesNotExist()
    }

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
                if (failed) throw ApiFailure.Http(403, null, null, null)
                AcceptedInput(threadId)
            }
            return Case(
                failed,
                sent,
                singleDeviceService({ device(accessAllowed = true) }),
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
                CompositionLocalProvider(LocalConversationActionCards provides cards) {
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
            text("Access allowed").assertIsDisplayed()
            text("Allow for 1 hour").assertDoesNotExist()
            text("Continue").performClick()
            val initial =
                if (failed) "Access allowed. Couldn’t send the follow-up." else "Follow-up sent"
            text(initial).assertIsDisplayed()
            if (failed) text("Continue").assertIsDisplayed()
            else text("Continue").assertDoesNotExist()
            compose.runOnIdle {
                case.history.value = historyWithInput(threadId, deviceId, FollowupDelivery.Revoked)
            }
            text(initial).assertIsDisplayed()
            compose.runOnIdle {
                case.history.value = historyWithInput(threadId, actionId, FollowupDelivery.Sent)
            }
            text("Follow-up sent").assertIsDisplayed()
            text("Continue").assertDoesNotExist()
            compose.runOnIdle {
                case.history.value = historyWithInput(threadId, actionId, FollowupDelivery.Rejected)
            }
            text("Follow-up rejected").assertIsDisplayed()
            assertMissing(text("Follow-up sent"), text("Continue"))
            assertEquals(actionId, case.sent.single().clientEventId)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun sameChatApprovalWrapsAndKeepsBothControlsReachableAtLargeFontScale() {
        val deviceName = "Desktop in the North Conference Room"
        val granted = mutableListOf<Pair<String, String>>()
        val service =
            singleDeviceService(
                entry = { device(name = deviceName) },
                approveConnection = { thread, id ->
                    granted += thread to id
                    ApprovedRemoteDevice(id, deviceName, true, null)
                },
            )
        setNarrowDarkMarkdown(
            service,
            source = "Before. $approval After.",
            messageId = "remote-device",
        )
        text("Before.", substring = true).assertIsDisplayed()
        scrollToText(deviceName)
        scrollToText("Check the desktop")
        val allow = scrollToText("Allow for 1 hour")
        val cancel = scrollToText("Cancel")
        val allowBounds = allow.bounds()
        val cancelBounds = cancel.bounds()
        scrollToText("After.", substring = true)
        assertTrue(allowBounds.bottom - allowBounds.top >= 48.dp)
        assertTrue(cancelBounds.bottom - cancelBounds.top >= 48.dp)
        assertTrue(allowBounds.right <= 272.dp && cancelBounds.right <= 272.dp)
        assertTrue(
            "Expected wrapped controls to leave an 8dp vertical gap: $allowBounds to $cancelBounds",
            cancelBounds.top - allowBounds.bottom in 7.dp..9.dp,
        )
        allow.performScrollTo().performClick()
        scrollToText("Access allowed")
        cancel.assertDoesNotExist()
        assertEquals(listOf(threadId to deviceId), granted)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstReadShowsAnAccessibleStaticSkeletonWithAndWithoutMotion() {
        val reading = CompletableDeferred<RemoteDeviceDirectorySnapshot>()
        val service = remoteDeviceService(directory = { reading.await() })
        val skeleton = tag("remote_device_name_skeleton")
        val fill = resolvePalette(OkouColorPalette.DEFAULT, dark = false).surfaceContainerHigh
        fun sampleFill() =
            skeleton.captureToImage().toPixelMap().let { it[it.width / 2, it.height / 2] }

        try {
            compose.runWithManualClock {
                setApprovalCard(service)
                advance(224)
                skeleton.assertDoesNotExist()
                advance(64)
                skeleton.assertContentDescriptionEquals("Checking request…")
                assertEquals(fill, sampleFill())
                advance(800)
                assertEquals(fill, sampleFill())

                compose.runOnIdle { animationScale.floatValue = 0f }
                advance(800)
                assertEquals(fill, sampleFill())
            }
        } finally {
            reading.cancel()
        }
    }

    @Test
    fun removalAfterAConnectionFailureMakesTheApprovalUnavailable() {
        val changes = changeFlow()
        var devices = listOf(device())
        val service =
            remoteDeviceService(
                directory = { RemoteDeviceDirectorySnapshot(devices) },
                approveConnection = { _, _ ->
                    throw ApiFailure.Network(ConnectException("connection refused"))
                },
            )
        setApprovalCard(service, changes = changes)
        val allow = text("Allow for 1 hour")
        allow.performClick()
        text("Couldn’t allow access.", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextColor(resolvePalette(OkouColorPalette.DEFAULT, dark = false).error)

        compose.emitUnitChange(changes) { devices = emptyList() }
        text("Action unavailable").assertIsDisplayed()
        allow.assertDoesNotExist()
    }

    @Test
    fun removingDeviceAfterDirectoryCheckFailsMakesTheApprovalUnavailable() {
        val changes = changeFlow()
        var failDirectory = true
        var devices = listOf(device())
        val service =
            remoteDeviceService(
                directory = {
                    if (failDirectory) throw ApiFailure.IncompatibleResponse()
                    RemoteDeviceDirectorySnapshot(devices)
                },
            )
        setApprovalCard(service, request = request(followup = "Continue"), changes = changes)
        val failure = text("Couldn’t check this request.", useUnmergedTree = true)
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        failure.assertIsDisplayed().assertTextColor(colors.onSurfaceVariant)
        text("Try again").assertDoesNotExist()

        compose.emitUnitChange(changes) {
            failDirectory = false
            devices = emptyList()
        }
        text("Action unavailable").assertIsDisplayed()
        failure.assertDoesNotExist()
    }

    @Test
    fun historicalRemoteLinksStayInertWhileTableApprovalOpensExactBrowserTarget() {
        val shellPath = "/computer-use/shell/authorize/$actionId"
        val shellUrl = "https://app.okou.ai$shellPath?threadId=$threadId&callbackPrompt=Continue"
        val computerUsePath =
            "/computer-use/authorize/vm0_computer_use_authorization_request_${"A".repeat(43)}"
        val computerUseUrl =
            "https://app.okou.ai$computerUsePath?threadId=$threadId&callbackPrompt=Use+build+%2B+logs"
        val legacyUrl =
            "/chats/$threadId?remoteDeviceApproval=$deviceId&actionId=$actionId&reason=Check+the+desktop"
        val retiredMessage =
            "This remote access link is no longer valid. Ask Okou to request remote device access."
        val historicalSource =
            """
            $shellPath

            Previous request: [Old approval]($computerUseUrl)

            | Shell | Computer Use |
            | --- | --- |
            | [Table shell]($shellUrl) | [Table computer use]($computerUseUrl) |

            `$computerUsePath`
            """
                .trimIndent()
        val opened = mutableListOf<ConversationLink>()
        var markdown by mutableStateOf("remote-auth-history" to historicalSource)
        compose.setOkouContent {
            ApprovalMarkdown(
                source = markdown.second,
                messageId = markdown.first,
                links = ConversationLinkActions({ link, _ -> opened += link }, null, {}),
            )
        }
        fun assertCards(approvalCount: Int, unavailableCount: Int) {
            compose
                .onAllNodesWithTag("remote_device_approval_card")
                .assertCountEquals(approvalCount)
            compose
                .onAllNodesWithTag("conversation_unavailable_action_card")
                .assertCountEquals(unavailableCount)
        }
        assertCards(0, 2)
        compose.onAllNodesWithText("Action unavailable").assertCountEquals(2)
        compose.onAllNodesWithText(retiredMessage).assertCountEquals(2)
        text("Continue authorization").assertDoesNotExist()
        assertDisplayed(
            text("Previous request: Old approval"),
            text("Table shell"),
            text("Table computer use"),
            text(computerUsePath),
        )
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)
        assertTrue(opened.isEmpty())

        compose.runOnIdle { markdown = "legacy-remote" to legacyUrl }
        assertCards(0, 1)
        text("Action unavailable").assertIsDisplayed()
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)

        compose.runOnIdle {
            markdown =
                "remote-handoff" to
                    "$computerUsePath\n\n$computerUseUrl\n\n| Request |\n| --- |\n| [Table approval]($approval) |"
        }
        assertCards(0, 2)
        compose.onAllNodesWithText(retiredMessage).assertCountEquals(2)
        text("Continue authorization").assertDoesNotExist()
        text("Table approval").performFirstLinkClick()
        assertEquals(listOf(conversationLink(approval)), opened)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun serviceScopedApprovalShowsServiceLabelDuringLoadAndApprovesService() {
        val durations = mutableListOf<RemoteDeviceDuration>()
        val reading = CompletableDeferred<RemoteDeviceDirectorySnapshot>()
        val serviceGrants = mutableListOf<Triple<String, AccessTarget, String>>()
        var execAction = PolicyAction.ASK
        fun directory(exec: PolicyAction) =
            snapshotOf(
                device(
                    name = "Build Mac in the North Room",
                    accessAllowed = true,
                    services =
                        listOf(
                            serviceItem(PolicyService.FS, PolicyAction.ALLOW),
                            serviceItem(PolicyService.EXEC, exec),
                        ),
                ),
            )
        val service =
            remoteDeviceService(
                recordDuration = { durations += it },
                directory = {
                    if (!reading.isCompleted) reading.await() else directory(execAction)
                },
                approveService = { id, target, thread ->
                    serviceGrants += Triple(id, target, thread)
                    execAction = PolicyAction.ALLOW
                },
            )
        val scopedUrl =
            "/chats/$threadId?remoteConnectionApproval=$deviceId&remoteService=exec&actionId=$actionId&reason=Run+the+build"
        setNarrowDarkMarkdown(service, source = scopedUrl, messageId = "remote-service")
        // Service scope is visible immediately while the directory is still loading.
        assertDisplayed(text("Run commands"), text("Run the build"))

        compose.runOnIdle { reading.complete(directory(PolicyAction.ASK)) }
        assertDisplayed(text("Build Mac in the North Room"), text("Run commands"))
        scrollToText("Access duration")
        scrollToText("1 hour").performClick()
        text("24 hours").performClick()
        scrollToText("24 hours")
        val allow = scrollToText("Allow")
        val cancel = scrollToText("Cancel")
        assertTrue(allow.bounds().right <= 272.dp)
        assertTrue(cancel.bounds().right <= 272.dp)

        allow.performClick()
        scrollToText("Access allowed")
        scrollToText("Run commands")
        cancel.assertDoesNotExist()
        assertEquals(listOf(RemoteDeviceDuration.HOURS_24), durations)
        assertEquals(listOf(Triple(deviceId, AccessTarget.EXEC, threadId)), serviceGrants)
    }

    @Test
    fun aTighterLimitLetsTheUserReplaceAnInvalidSelectionBeforeApproving() {
        val changes = changeFlow()
        var limits = listOf("1h", "24h")
        val desktop = serviceItem(PolicyService.DESKTOP, PolicyAction.ASK)
        val service =
            singleDeviceService({
                device(services = listOf(desktop)).copy(accessDurations = limits)
            })
        setApprovalCard(service, request(service = RemoteDeviceService.DESKTOP), changes = changes)
        text("1 hour").performClick()
        text("24 hours").performClick()
        compose.emitUnitChange(changes) { limits = listOf("1h") }
        text("Allow").assertIsNotEnabled()
        text("Access duration").performClick()
        text("1 hour").performClick()
        text("Allow for 1 hour").assertIsEnabled()
    }

    @Test
    fun deniedServiceShowsUnavailableAndRecoversWhenPolicyChangesToAsk() {
        val changes = changeFlow()
        var action = PolicyAction.DENY
        val service =
            singleDeviceService({
                device(
                    name = "Build Mac",
                    accessAllowed = true,
                    services = listOf(serviceItem(PolicyService.DESKTOP, action)),
                )
            })
        setApprovalCard(
            service,
            request = request(reason = "Inspect UI", service = RemoteDeviceService.DESKTOP),
            changes = changes,
        )
        text("Action unavailable").assertIsDisplayed()
        text("Allow").assertDoesNotExist()

        compose.emitUnitChange(changes) { action = PolicyAction.ASK }
        assertDisplayed(text("Build Mac"), text("Remote desktop"), text("Allow"))
    }

    @Test
    fun resourcesScopedApprovalShowsResourcesLabelAndApprovesResourcePolicy() {
        val serviceGrants = mutableListOf<Triple<String, AccessTarget, String>>()
        var resourceAction = PolicyAction.ASK
        val service =
            singleDeviceService(
                entry = {
                    device(
                        name = "Build Mac",
                        services = emptyList(),
                        resourcePolicy = RemoteDeviceResourcePolicy(resourceAction, null),
                    )
                },
                approveService = { id, target, thread ->
                    serviceGrants += Triple(id, target, thread)
                    resourceAction = PolicyAction.ALLOW
                },
            )
        val resourcesUrl =
            "/chats/$threadId?remoteConnectionApproval=$deviceId&remoteService=resources&actionId=$actionId&reason=Read+CPU+and+memory"
        setApprovalMarkdown(service, source = resourcesUrl, messageId = "remote-resources")
        assertDisplayed(text("Build Mac"), text("Resources"), text("Read CPU and memory"))
        text("Allow").performClick()
        text("Access allowed").assertIsDisplayed()
        assertEquals(listOf(Triple(deviceId, AccessTarget.RESOURCES, threadId)), serviceGrants)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun unifiedMacApprovalShowsScopeAboveReasonAndApprovesMac() {
        val serviceGrants = mutableListOf<Triple<String, AccessTarget, String>>()
        var serviceAction = PolicyAction.ASK
        var resourceAction = PolicyAction.ASK
        val service =
            singleDeviceService(
                entry = {
                    device(
                        name = "Build Mac",
                        services =
                            listOf(
                                serviceItem(PolicyService.EXEC, serviceAction),
                                serviceItem(PolicyService.FS, serviceAction),
                            ),
                        resourcePolicy = RemoteDeviceResourcePolicy(resourceAction, null),
                        unifiedAccess = true,
                    )
                },
                approveService = { id, target, thread ->
                    serviceGrants += Triple(id, target, thread)
                    serviceAction = PolicyAction.ALLOW
                    resourceAction = PolicyAction.ALLOW
                },
            )
        setNarrowDarkMarkdown(service, source = approval, messageId = "remote-unified-mac")
        text("Build Mac").assertIsDisplayed()
        val scope =
            text(
                    "Across all your chats, the agent can run commands, access files and the network, control this Mac and view resource usage.",
                )
                .assertIsDisplayed()
        val reason = text("Check the desktop").assertIsDisplayed()
        assertTrue(scope.bounds().bottom <= reason.bounds().top)
        val allow = scrollToText("Allow")
        val cancel = scrollToText("Cancel")
        assertTrue(allow.bounds().right <= 272.dp)
        assertTrue(cancel.bounds().right <= 272.dp)

        allow.performScrollTo().performClick()
        scrollToText("Access allowed")
        cancel.assertDoesNotExist()
        assertEquals(listOf(Triple(deviceId, AccessTarget.MAC, threadId)), serviceGrants)
    }

    @Test
    fun failedDirectoryRefreshAfterFollowupFailureExplainsDisabledContinue() {
        val changes = changeFlow()
        var failDirectory = false
        val composer = TestChatComposerService { throw ApiFailure.Http(503, null, null, null) }
        val service =
            singleDeviceService({
                if (failDirectory) throw ApiFailure.IncompatibleResponse()
                device(accessAllowed = true)
            })
        setApprovalCard(
            service,
            request = request(followup = "Continue"),
            composer = composer,
            changes = changes,
        )
        val checkFailed = str(UiR.string.conversation_action_check_failed)
        val followupFailed = str(UiR.string.conversation_action_access_followup_failed)
        val continueLabel = str(UiR.string.conversation_action_continue)

        text(continueLabel).assertIsEnabled().performClick()
        text(followupFailed).assertIsDisplayed()
        text(continueLabel).assertIsEnabled()

        compose.emitUnitChange(changes) { failDirectory = true }
        assertDisplayed(text(checkFailed), text(followupFailed))
        text(continueLabel).assertIsNotEnabled()

        compose.emitUnitChange(changes) { failDirectory = false }
        text(followupFailed).assertIsDisplayed()
        text(checkFailed).assertDoesNotExist()
        text(continueLabel).assertIsEnabled()
    }

    @Test
    fun directoryRefreshFailurePreservesApprovalFailureAndAllowedOutcome() {
        val changes = changeFlow()
        var failDirectory = false
        var failApproval = true
        val service =
            singleDeviceService(
                entry = {
                    if (failDirectory) throw ApiFailure.IncompatibleResponse()
                    device()
                },
                approveConnection = { _, _ ->
                    if (failApproval) throw ApiFailure.Network(ConnectException("Offline"))
                    ApprovedRemoteDevice(deviceId, "Desktop", true, null)
                },
            )
        setApprovalCard(service, request = request(followup = null), changes = changes)
        val checkFailed = str(UiR.string.conversation_action_check_failed)
        val approvalFailed = str(RemoteDevicesR.string.chat_remote_approval_failed)
        val allowed = str(RemoteDevicesR.string.chat_remote_allowed)
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)

        text("Allow for 1 hour").performClick()
        text(approvalFailed).assertIsDisplayed()

        compose.emitUnitChange(changes) { failDirectory = true }
        text(approvalFailed, useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextColor(colors.error)
        text(checkFailed, useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextColor(colors.onSurfaceVariant)

        compose.emitUnitChange(changes) {
            failDirectory = false
            failApproval = false
        }
        text("Allow for 1 hour").performClick()
        text(allowed).assertIsDisplayed()

        compose.emitUnitChange(changes) { failDirectory = true }
        assertDisplayed(text(allowed), text(checkFailed))
    }

    @Test
    fun pendingAllowAndContinueRetainKeyboardFocusWhileDisabled() {
        val releaseApprove = CompletableDeferred<Unit>()
        val releaseFirstSend = CompletableDeferred<Unit>()
        val releaseRetrySend = CompletableDeferred<Unit>()
        compose.withKeyboardInput {
            try {
                val service =
                    singleDeviceService(
                        entry = { device() },
                        approveConnection = { _, _ ->
                            releaseApprove.await()
                            ApprovedRemoteDevice(deviceId, "Desktop", true, null)
                        },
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
                setApprovalCard(
                    service,
                    request = request(followup = "Continue"),
                    composer = composer,
                )
                text("Allow for 1 hour").focusAndClick()
                text("Allowing access…").assertIsNotEnabled().assertIsFocused()

                releaseApprove.complete(Unit)
                waitAny(hasText("Sending…"), 5_000)
                text("Sending…").assertIsNotEnabled().assertIsFocused()
                text("Access allowed").assertIsDisplayed()

                releaseFirstSend.complete(Unit)
                val continueButton = text("Continue")
                waitAny(hasText("Continue"), 5_000)
                continueButton.assertIsEnabled().assertIsFocused().performClick()
                text("Sending…").assertIsNotEnabled().assertIsFocused()
                text("Access allowed").assertIsDisplayed()

                releaseRetrySend.complete(Unit)
                text(str(UiR.string.conversation_action_followup_sent)).assertIsDisplayed()
            } finally {
                releaseApprove.complete(Unit)
                releaseFirstSend.complete(Unit)
                releaseRetrySend.complete(Unit)
            }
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

    private fun device(
        name: String = "Desktop",
        accessAllowed: Boolean = false,
        services: List<RemoteDeviceServicePolicy>? = null,
        resourcePolicy: RemoteDeviceResourcePolicy? = null,
        unifiedAccess: Boolean? = null,
    ) =
        RemoteDeviceDirectoryEntry(
            id = deviceId,
            displayName = name,
            accessAllowed = accessAllowed,
            unifiedAccess = unifiedAccess,
            services = services,
            resourcePolicy = resourcePolicy,
        )

    private fun scrollToText(label: String, substring: Boolean = false) =
        text(label, substring = substring).performScrollTo().assertIsDisplayed()

    private fun serviceItem(service: PolicyService, action: PolicyAction) =
        RemoteDeviceServicePolicy(service, action, null)

    private fun singleDeviceService(
        entry: suspend () -> RemoteDeviceDirectoryEntry,
        approveConnection: (suspend (String, String) -> ApprovedRemoteDevice)? = null,
        approveService: (suspend (String, AccessTarget, String) -> Unit)? = null,
    ) =
        remoteDeviceService(
            directory = { snapshotOf(entry()) },
            approveConnection = approveConnection,
            approveService = approveService,
        )

    private fun remoteDeviceService(
        directory: suspend () -> RemoteDeviceDirectorySnapshot,
        approveConnection: (suspend (String, String) -> ApprovedRemoteDevice)? = null,
        recordDuration: (RemoteDeviceDuration) -> Unit = {},
        approveService: (suspend (String, AccessTarget, String) -> Unit)? = null,
    ): RemoteDeviceActionService =
        testRemoteDeviceService(
            directory = directory,
            approveConnection =
                approveConnection ?: { _, _ -> error("Unexpected connection approval") },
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
    ) {
        compose.setRemoteDeviceCardContent(
            service = service,
            composer = composer,
            changes = changes,
            history = history,
            dark = dark,
        ) {
            RemoteDeviceApprovalCard(
                request,
                LocalConversationActionCards.current?.remoteDeviceActions,
            )
        }
    }

    private fun setNarrowDarkMarkdown(
        service: RemoteDeviceActionService,
        source: String,
        messageId: String,
    ) {
        compose.setRemoteDeviceCardContent(
            service = service,
            dark = true,
            density = Density(1f, 2f),
            width = 272.dp,
            scrollable = true,
        ) {
            ApprovalMarkdown(source, messageId)
        }
    }

    private fun setApprovalMarkdown(
        service: RemoteDeviceActionService,
        source: String,
        messageId: String,
    ) {
        compose.setRemoteDeviceCardContent(service = service) {
            ApprovalMarkdown(source, messageId)
        }
    }

    @Composable
    private fun ApprovalMarkdown(
        source: String,
        messageId: String,
        links: ConversationLinkActions? = null,
    ) {
        HistoryMarkdown(
            source = source,
            style = MaterialTheme.typography.bodyLarge,
            artifacts = null,
            messageId = messageId,
            artifactTurnKey = messageId,
            links = links,
            actionContext = ConversationActionContext(threadId),
        )
    }
}
