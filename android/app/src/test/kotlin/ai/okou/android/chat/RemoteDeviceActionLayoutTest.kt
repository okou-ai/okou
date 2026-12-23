package ai.okou.android.chat

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.remotedevices.R as RemoteDevicesR
import ai.okou.android.remotedevices.RemoteDeviceDuration
import ai.okou.android.resolvePalette
import ai.okou.android.withKeyboardInput
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import java.net.ConnectException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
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
class RemoteDeviceActionLayoutTest {
    private val animationScale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = animationScale.floatValue
        }
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))

    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val deviceId = "11111111-1111-4111-8111-111111111111"
    private val actionId = "22222222-2222-4222-8222-222222222222"
    private val approval =
        "/chats/$threadId?remoteConnectionApproval=$deviceId&actionId=$actionId&reason=Check+the+desktop"

    @Test
    fun externalGrantAndReceiptReplaceTheApprovalControlsWithoutATap() {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val history = MutableStateFlow(ConversationUiState())
        var granted = false
        val composer = TestChatComposerService { error("Passive refresh must not send") }
        val service =
            remoteDeviceService(
                directory = {
                    RemoteDeviceDirectorySnapshot(listOf(device(accessAllowed = granted)))
                },
                approveConnection = { _, _ -> error("Passive refresh must not approve") },
                approveService = { _, _, _ -> error("Passive refresh must not approve") },
            )
        setApprovalCard(
            service,
            request = request(followup = "Continue"),
            composer = composer,
            changes = changes,
            history = history,
            dark = true,
        )
        openCard()
        compose.onApprovalText("Allow for 1 hour").assertIsDisplayed()
        emitChange(changes) { granted = true }
        compose.onApprovalText("Continue").assertIsDisplayed()
        compose.runOnIdle { history.value = historyWithInput(threadId, actionId) }
        compose.onApprovalText("Follow-up sent").assertIsDisplayed()
        compose.onApprovalText("Continue").assertDoesNotExist()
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
            val service =
                remoteDeviceService(
                    directory = {
                        RemoteDeviceDirectorySnapshot(listOf(device(accessAllowed = true)))
                    },
                    approveConnection = { _, _ -> error("The grant is already active") },
                    approveService = { _, _, _ -> error("The grant is already active") },
                )
            return Case(failed, sent, service, composer, MutableStateFlow(ConversationUiState()))
        }

        var active by mutableStateOf(makeCase(failed = false))
        compose.setContent {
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
                    OkouTheme(dark = false) {
                        RemoteDeviceApprovalCard(
                            request(followup = "Continue task"),
                            LocalConversationActionCards.current?.remoteDeviceActions,
                        )
                    }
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
            if (failed) {
                compose.onApprovalText("Continue").assertIsDisplayed()
            } else {
                compose.onApprovalText("Continue").assertDoesNotExist()
            }
            compose.runOnIdle {
                case.history.value = historyWithInput(threadId, deviceId, FollowupDelivery.Revoked)
            }
            compose.onApprovalText(initial).assertIsDisplayed()
            compose.runOnIdle {
                case.history.value = historyWithInput(threadId, actionId, FollowupDelivery.Sent)
            }
            compose.onApprovalText("Follow-up sent").assertIsDisplayed()
            compose.onApprovalText("Continue").assertDoesNotExist()
            compose.runOnIdle {
                case.history.value = historyWithInput(threadId, actionId, FollowupDelivery.Rejected)
            }
            compose.onApprovalText("Follow-up rejected").assertIsDisplayed()
            compose.onApprovalText("Follow-up sent").assertDoesNotExist()
            compose.onApprovalText("Continue").assertDoesNotExist()
            assertEquals(actionId, case.sent.single().clientEventId)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun sameChatApprovalWrapsAndKeepsBothControlsReachableAtLargeFontScale() {
        val deviceName = "Desktop in the North Conference Room"
        val granted = mutableListOf<Pair<String, String>>()
        val service =
            remoteDeviceService(
                directory = { RemoteDeviceDirectorySnapshot(listOf(device(name = deviceName))) },
                approveConnection = { thread, id ->
                    granted += thread to id
                    ApprovedRemoteDevice(id, deviceName, true, null)
                },
                approveService = { _, _, _ ->
                    error("Connection approval must not call service access")
                },
            )
        setApprovalMarkdown(
            service,
            source = "Before. $approval After.",
            messageId = "remote-device",
            dark = true,
            density = Density(1f, 2f),
            width = 272.dp,
            scrollable = true,
        )
        compose.onNodeWithText("Before.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("After.", substring = true).performScrollTo().assertIsDisplayed()
        openCard()
        compose.onApprovalText(deviceName).performScrollTo().assertIsDisplayed()
        compose.onApprovalText("Check the desktop").performScrollTo().assertIsDisplayed()
        val allow = compose.onApprovalText("Allow for 1 hour").assertIsDisplayed()
        val cancel = compose.onApprovalText("Cancel request").assertIsDisplayed()
        assertStackedActions(allow, cancel)
        allow.performClick()
        compose.onApprovalText("Access allowed").assertIsDisplayed()
        cancel.assertDoesNotExist()
        assertEquals(listOf(threadId to deviceId), granted)
    }

    @Test
    fun firstReadKeepsTheCardClosedUntilTheDeviceIsKnown() {
        val reading = CompletableDeferred<RemoteDeviceDirectorySnapshot>()
        val service =
            remoteDeviceService(
                directory = { reading.await() },
                approveConnection = { _, _ -> error("The grant must stay disabled while reading") },
                approveService = { _, _, _ -> error("The grant must stay disabled while reading") },
            )
        try {
            setApprovalCard(service)
            onCard("Loading request…").assertIsDisplayed()
            compose.onAllNodes(hasClickAction()).assertCountEquals(0)

            compose.runOnIdle { reading.complete(RemoteDeviceDirectorySnapshot(listOf(device()))) }
            onCard("Waiting for your confirmation").assertIsDisplayed()
            onCard("Desktop").assertIsDisplayed().assertIsEnabled()
        } finally {
            reading.cancel()
        }
    }

    @Test
    fun removalAfterAConnectionFailureMakesTheApprovalUnavailable() {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var devices = listOf(device())
        val service =
            remoteDeviceService(
                directory = { RemoteDeviceDirectorySnapshot(devices) },
                approveConnection = { _, _ ->
                    throw ApiFailure.Network(ConnectException("connection refused"))
                },
                approveService = { _, _, _ -> error("Unexpected service grant") },
            )
        setApprovalCard(service, changes = changes)
        openCard()
        val allow = compose.onApprovalText("Allow for 1 hour")
        allow.performClick()
        compose.onApprovalText("Couldn’t allow access.").assertIsDisplayed()
        compose.assertStatusColor(
            "Couldn’t allow access.",
            resolvePalette(OkouColorPalette.DEFAULT, dark = false).error,
        )

        emitChange(changes) { devices = emptyList() }
        compose.onNodeWithText("Action unavailable").assertIsDisplayed()
        allow.assertDoesNotExist()
    }

    @Test
    fun removingDeviceAfterDirectoryCheckFailsMakesTheApprovalUnavailable() {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var failDirectory = true
        var devices = listOf(device())
        val service =
            remoteDeviceService(
                directory = {
                    if (failDirectory) throw ApiFailure.IncompatibleResponse()
                    RemoteDeviceDirectorySnapshot(devices)
                },
                approveConnection = { _, _ -> error("The grant must stay disabled") },
                approveService = { _, _, _ -> error("The grant must stay disabled") },
            )
        setApprovalCard(service, request = request(followup = "Continue"), changes = changes)
        onCard("Couldn’t check this request.").assertIsDisplayed()
        openCard()
        val failure = compose.onApprovalText("Couldn’t check this request.")
        failure.assertIsDisplayed()
        compose.assertStatusColor(
            "Couldn’t check this request.",
            resolvePalette(OkouColorPalette.DEFAULT, dark = false).onSurfaceVariant,
        )
        compose.onNodeWithText("Try again").assertDoesNotExist()

        emitChange(changes) {
            failDirectory = false
            devices = emptyList()
        }
        compose.onNodeWithText("Action unavailable").assertIsDisplayed()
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
        compose.setContent {
            OkouTheme(dark = false) {
                ApprovalMarkdown(
                    source = markdown.second,
                    messageId = markdown.first,
                    links = ConversationLinkActions({ link, _ -> opened += link }, null, {}),
                )
            }
        }
        compose.onAllNodesWithTag("remote_device_approval_card").assertCountEquals(0)
        compose.onAllNodesWithTag("conversation_unavailable_action_card").assertCountEquals(2)
        compose.onAllNodesWithText("Action unavailable").assertCountEquals(2)
        compose.onAllNodesWithText(retiredMessage).assertCountEquals(2)
        compose.onNodeWithText("Continue authorization").assertDoesNotExist()
        compose.onNodeWithText("Previous request: Old approval").assertIsDisplayed()
        compose.onNodeWithText("Table shell").assertIsDisplayed()
        compose.onNodeWithText("Table computer use").assertIsDisplayed()
        compose.onNodeWithText(computerUsePath).assertIsDisplayed()
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)
        assertTrue(opened.isEmpty())

        compose.runOnIdle { markdown = "legacy-remote" to legacyUrl }
        compose.onAllNodesWithTag("conversation_unavailable_action_card").assertCountEquals(1)
        compose.onAllNodesWithTag("remote_device_approval_card").assertCountEquals(0)
        compose.onNodeWithText("Action unavailable").assertIsDisplayed()
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)

        compose.runOnIdle {
            markdown =
                "remote-handoff" to
                    "$computerUsePath\n\n$computerUseUrl\n\n| Request |\n| --- |\n| [Table approval]($approval) |"
        }
        compose.onAllNodesWithTag("remote_device_approval_card").assertCountEquals(0)
        compose.onAllNodesWithTag("conversation_unavailable_action_card").assertCountEquals(2)
        compose.onAllNodesWithText(retiredMessage).assertCountEquals(2)
        compose.onNodeWithText("Continue authorization").assertDoesNotExist()
        compose.onNodeWithText("Table approval").performFirstLinkClick()
        assertEquals(listOf(conversationLink(approval)), opened)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun serviceScopedApprovalWaitsForTheDeviceAndApprovesService() {
        val durations = mutableListOf<RemoteDeviceDuration>()
        val reading = CompletableDeferred<RemoteDeviceDirectorySnapshot>()
        val serviceGrants = mutableListOf<Triple<String, RemoteDeviceAccessTarget, String>>()
        var execAction = RemoteDevicePolicyAction.ASK
        fun directory(exec: RemoteDevicePolicyAction) =
            RemoteDeviceDirectorySnapshot(
                listOf(
                    device(
                        name = "Build Mac in the North Room",
                        accessAllowed = true,
                        services =
                            listOf(
                                serviceItem(
                                    RemoteDevicePolicyService.FS,
                                    RemoteDevicePolicyAction.ALLOW,
                                ),
                                serviceItem(RemoteDevicePolicyService.EXEC, exec),
                            ),
                    ),
                ),
            )
        val service =
            remoteDeviceService(
                recordDuration = { durations += it },
                directory = {
                    if (!reading.isCompleted) reading.await() else directory(execAction)
                },
                approveConnection = { _, _ ->
                    error("Service approval must not call connection approval")
                },
                approveService = { id, target, thread ->
                    serviceGrants += Triple(id, target, thread)
                    execAction = RemoteDevicePolicyAction.ALLOW
                },
            )
        val scopedUrl =
            "/chats/$threadId?remoteConnectionApproval=$deviceId&remoteService=exec&actionId=$actionId&reason=Run+the+build"
        setApprovalMarkdown(
            service,
            source = scopedUrl,
            messageId = "remote-service",
            dark = true,
            density = Density(1f, 2f),
            width = 272.dp,
            scrollable = true,
        )
        onCard("Loading request…").assertIsDisplayed()

        compose.runOnIdle { reading.complete(directory(RemoteDevicePolicyAction.ASK)) }
        onCard("Build Mac in the North Room").assertIsDisplayed()
        openCard()
        compose.onApprovalText("Build Mac in the North Room").performScrollTo().assertIsDisplayed()
        compose.onApprovalText("Run commands").performScrollTo().assertIsDisplayed()
        compose.onApprovalText("Run the build").performScrollTo().assertIsDisplayed()
        compose.onApprovalText("Access duration").performScrollTo().assertIsDisplayed()
        compose.onApprovalText("1 hour").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("24 hours").performClick()
        compose.onApprovalText("24 hours").performScrollTo().assertIsDisplayed()
        val allow = compose.onApprovalText("Allow").assertIsDisplayed()
        val cancel = compose.onApprovalText("Cancel request").assertIsDisplayed()
        assertStackedActions(allow, cancel)

        allow.performClick()
        compose.onApprovalText("Access allowed").performScrollTo().assertIsDisplayed()
        compose.onApprovalText("Run commands").performScrollTo().assertIsDisplayed()
        cancel.assertDoesNotExist()
        assertEquals(listOf(RemoteDeviceDuration.HOURS_24), durations)
        assertEquals(
            listOf(Triple(deviceId, RemoteDeviceAccessTarget.EXEC, threadId)),
            serviceGrants,
        )
    }

    @Test
    fun aTighterLimitLetsTheUserReplaceAnInvalidSelectionBeforeApproving() {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var limits = listOf("1h", "24h")
        val desktop = serviceItem(RemoteDevicePolicyService.DESKTOP, RemoteDevicePolicyAction.ASK)
        val service =
            remoteDeviceService(
                directory = {
                    val host = device(services = listOf(desktop)).copy(accessDurations = limits)
                    RemoteDeviceDirectorySnapshot(listOf(host))
                },
            )
        setApprovalCard(service, request(service = RemoteDeviceService.DESKTOP), changes = changes)
        openCard()
        compose.onApprovalText("1 hour").performClick()
        compose.onNodeWithText("24 hours").performClick()
        emitChange(changes) { limits = listOf("1h") }
        compose.onApprovalText("Allow").assertIsNotEnabled()
        compose.onApprovalText("Access duration").performClick()
        compose.onNodeWithText("1 hour").performClick()
        compose.onApprovalText("Allow for 1 hour").assertIsEnabled()
    }

    @Test
    fun deniedServiceShowsUnavailableAndRecoversWhenPolicyChangesToAsk() {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var action = RemoteDevicePolicyAction.DENY
        val service =
            remoteDeviceService(
                directory = {
                    RemoteDeviceDirectorySnapshot(
                        listOf(
                            device(
                                name = "Build Mac",
                                accessAllowed = true,
                                services =
                                    listOf(
                                        serviceItem(RemoteDevicePolicyService.DESKTOP, action),
                                    ),
                            ),
                        ),
                    )
                },
                approveConnection = { _, _ -> error("Denied service must not approve") },
                approveService = { _, _, _ -> error("Denied service must not approve") },
            )
        setApprovalCard(
            service,
            request = request(reason = "Inspect UI", service = RemoteDeviceService.DESKTOP),
            changes = changes,
        )
        compose.onNodeWithText("Action unavailable").assertIsDisplayed()
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)

        emitChange(changes) { action = RemoteDevicePolicyAction.ASK }
        openCard()
        compose.onApprovalText("Build Mac").assertIsDisplayed()
        compose.onApprovalText("Remote desktop").assertIsDisplayed()
        compose.onApprovalText("Allow").assertIsDisplayed()
    }

    @Test
    fun resourcesScopedApprovalShowsResourcesLabelAndApprovesResourcePolicy() {
        val serviceGrants = mutableListOf<Triple<String, RemoteDeviceAccessTarget, String>>()
        var resourceAction = RemoteDevicePolicyAction.ASK
        val service =
            remoteDeviceService(
                directory = {
                    RemoteDeviceDirectorySnapshot(
                        listOf(
                            device(
                                name = "Build Mac",
                                services = emptyList(),
                                resourcePolicy = RemoteDeviceResourcePolicy(resourceAction, null),
                            ),
                        ),
                    )
                },
                approveConnection = { _, _ ->
                    error("Resources approval must not call connection approval")
                },
                approveService = { id, target, thread ->
                    serviceGrants += Triple(id, target, thread)
                    resourceAction = RemoteDevicePolicyAction.ALLOW
                },
            )
        val resourcesUrl =
            "/chats/$threadId?remoteConnectionApproval=$deviceId&remoteService=resources&actionId=$actionId&reason=Read+CPU+and+memory"
        setApprovalMarkdown(service, source = resourcesUrl, messageId = "remote-resources")
        openCard()
        compose.onApprovalText("Build Mac").assertIsDisplayed()
        compose.onApprovalText("Resources").assertIsDisplayed()
        compose.onApprovalText("Read CPU and memory").assertIsDisplayed()
        compose.onApprovalText("Allow").performClick()
        compose.onApprovalText("Access allowed").assertIsDisplayed()
        assertEquals(
            listOf(Triple(deviceId, RemoteDeviceAccessTarget.RESOURCES, threadId)),
            serviceGrants,
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun unifiedMacApprovalShowsScopeAboveReasonAndApprovesMac() {
        val serviceGrants = mutableListOf<Triple<String, RemoteDeviceAccessTarget, String>>()
        var serviceAction = RemoteDevicePolicyAction.ASK
        var resourceAction = RemoteDevicePolicyAction.ASK
        val service =
            remoteDeviceService(
                directory = {
                    RemoteDeviceDirectorySnapshot(
                        listOf(
                            device(
                                name = "Build Mac",
                                services =
                                    listOf(
                                        serviceItem(RemoteDevicePolicyService.EXEC, serviceAction),
                                        serviceItem(RemoteDevicePolicyService.FS, serviceAction),
                                    ),
                                resourcePolicy = RemoteDeviceResourcePolicy(resourceAction, null),
                                unifiedAccess = true,
                            ),
                        ),
                    )
                },
                approveConnection = { _, _ ->
                    error("Unified Mac approval must use service access")
                },
                approveService = { id, target, thread ->
                    serviceGrants += Triple(id, target, thread)
                    serviceAction = RemoteDevicePolicyAction.ALLOW
                    resourceAction = RemoteDevicePolicyAction.ALLOW
                },
            )
        setApprovalMarkdown(
            service,
            source = approval,
            messageId = "remote-unified-mac",
            dark = true,
            density = Density(1f, 2f),
            width = 272.dp,
            scrollable = true,
        )
        openCard()
        compose.onApprovalText("Build Mac").performScrollTo().assertIsDisplayed()
        val scope =
            compose
                .onApprovalText(
                    "Across all your chats, the agent can run commands, access files and the network, control this Mac and view resource usage.",
                )
                .performScrollTo()
        val reason =
            compose.onApprovalText("Check the desktop").performScrollTo().assertIsDisplayed()
        assertTrue(scope.getUnclippedBoundsInRoot().bottom <= reason.getUnclippedBoundsInRoot().top)
        val allow = compose.onApprovalText("Allow").assertIsDisplayed()
        val cancel = compose.onApprovalText("Cancel request").assertIsDisplayed()
        assertStackedActions(allow, cancel)

        allow.performClick()
        compose.onApprovalText("Access allowed").performScrollTo().assertIsDisplayed()
        cancel.assertDoesNotExist()
        assertEquals(
            listOf(Triple(deviceId, RemoteDeviceAccessTarget.MAC, threadId)),
            serviceGrants,
        )
    }

    @Test
    fun failedDirectoryRefreshAfterFollowupFailureExplainsDisabledContinue() {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var failDirectory = false
        val composer = TestChatComposerService { throw ApiFailure.Http(503, null, null, null) }
        val service =
            remoteDeviceService(
                directory = {
                    if (failDirectory) throw ApiFailure.IncompatibleResponse()
                    RemoteDeviceDirectorySnapshot(listOf(device(accessAllowed = true)))
                },
                approveConnection = { _, _ -> error("Existing grant must not re-approve") },
                approveService = { _, _, _ -> error("Existing grant must not re-approve") },
            )
        setApprovalCard(
            service,
            request = request(followup = "Continue"),
            composer = composer,
            changes = changes,
        )
        val checkFailed = compose.activity.getString(UiR.string.conversation_action_check_failed)
        val followupFailed =
            compose.activity.getString(UiR.string.conversation_action_access_followup_failed)
        val continueLabel = compose.activity.getString(UiR.string.conversation_action_continue)

        openCard()
        compose.onApprovalText(continueLabel).assertIsEnabled().performClick()
        compose.onApprovalText(followupFailed).assertIsDisplayed()
        compose.onApprovalText(continueLabel).assertIsEnabled()

        emitChange(changes) { failDirectory = true }
        compose.onApprovalText(checkFailed).assertIsDisplayed()
        compose.onApprovalText(followupFailed).assertIsDisplayed()
        compose.onApprovalText(continueLabel).assertIsNotEnabled()

        emitChange(changes) { failDirectory = false }
        compose.onApprovalText(followupFailed).assertIsDisplayed()
        compose.onApprovalText(checkFailed).assertDoesNotExist()
        compose.onApprovalText(continueLabel).assertIsEnabled()
    }

    @Test
    fun directoryRefreshFailurePreservesApprovalFailureAndAllowedOutcome() {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var failDirectory = false
        var failApproval = true
        val service =
            remoteDeviceService(
                directory = {
                    if (failDirectory) throw ApiFailure.IncompatibleResponse()
                    RemoteDeviceDirectorySnapshot(listOf(device()))
                },
                approveConnection = { _, _ ->
                    if (failApproval) throw ApiFailure.Network(ConnectException("Offline"))
                    ApprovedRemoteDevice(deviceId, "Desktop", true, null)
                },
                approveService = { _, _, _ ->
                    error("Unified request must use approveRemoteConnection")
                },
            )
        setApprovalCard(service, request = request(followup = null), changes = changes)
        val checkFailed = compose.activity.getString(UiR.string.conversation_action_check_failed)
        val approvalFailed =
            compose.activity.getString(RemoteDevicesR.string.chat_remote_approval_failed)
        val allowed = compose.activity.getString(RemoteDevicesR.string.chat_remote_allowed)
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)

        openCard()
        compose.onApprovalText("Allow for 1 hour").performClick()
        compose.onApprovalText(approvalFailed).assertIsDisplayed()

        emitChange(changes) { failDirectory = true }
        compose.onApprovalText(approvalFailed).assertIsDisplayed()
        compose.assertStatusColor(approvalFailed, colors.error)
        compose.onApprovalText(checkFailed).assertIsDisplayed()
        compose.assertStatusColor(checkFailed, colors.onSurfaceVariant)

        emitChange(changes) {
            failDirectory = false
            failApproval = false
        }
        compose.onApprovalText("Allow for 1 hour").performClick()
        compose.onApprovalText(allowed).assertIsDisplayed()

        emitChange(changes) { failDirectory = true }
        compose.onApprovalText(allowed).assertIsDisplayed()
        compose.onApprovalText(checkFailed).assertIsDisplayed()
    }

    @Test
    fun pendingAllowAndContinueRetainKeyboardFocusWhileDisabled() {
        val releaseApprove = CompletableDeferred<Unit>()
        val releaseFirstSend = CompletableDeferred<Unit>()
        val releaseRetrySend = CompletableDeferred<Unit>()
        compose.withKeyboardInput {
            try {
                val service =
                    remoteDeviceService(
                        directory = { RemoteDeviceDirectorySnapshot(listOf(device())) },
                        approveConnection = { _, _ ->
                            releaseApprove.await()
                            ApprovedRemoteDevice(deviceId, "Desktop", true, null)
                        },
                        approveService = { _, _, _ ->
                            error("Unified request must use approveRemoteConnection")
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
                openCard()
                val allow = compose.onApprovalText("Allow for 1 hour")
                allow.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                allow.assertIsFocused().performClick()
                compose.onApprovalText("Allowing access…").assertIsNotEnabled().assertIsFocused()

                releaseApprove.complete(Unit)
                compose.waitUntil(5_000) {
                    compose
                        .onAllNodes(hasText("Sending…") and inApprovalSheet)
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                compose.onApprovalText("Sending…").assertIsNotEnabled().assertIsFocused()
                compose.onApprovalText("Access allowed").assertIsDisplayed()

                releaseFirstSend.complete(Unit)
                val continueButton = compose.onApprovalText("Continue")
                compose.waitUntil(5_000) {
                    compose
                        .onAllNodes(hasText("Continue") and inApprovalSheet)
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                continueButton.assertIsEnabled().assertIsFocused().performClick()
                compose.onApprovalText("Sending…").assertIsNotEnabled().assertIsFocused()
                compose.onApprovalText("Access allowed").assertIsDisplayed()

                releaseRetrySend.complete(Unit)
                val followupSent =
                    compose.activity.getString(UiR.string.conversation_action_followup_sent)
                compose.onApprovalText(followupSent).assertIsDisplayed()
            } finally {
                releaseApprove.complete(Unit)
                releaseFirstSend.complete(Unit)
                releaseRetrySend.complete(Unit)
            }
        }
    }

    private fun openCard() = compose.openApproval("remote_device_approval_card")

    private fun onCard(text: String) =
        compose.onNode(
            hasTestTag("remote_device_approval_card") and hasText(text, substring = true),
        )

    /** Large text gives each button its own row, both a full touch target. */
    private fun assertStackedActions(
        first: SemanticsNodeInteraction,
        second: SemanticsNodeInteraction,
    ) {
        val bounds = listOf(first, second).map { it.getUnclippedBoundsInRoot() }.sortedBy { it.top }
        assertTrue(bounds.all { it.bottom - it.top >= 48.dp })
        assertTrue("$bounds", bounds[1].top - bounds[0].bottom in 7.dp..9.dp)
        assertEquals(bounds[0].left, bounds[1].left)
        assertEquals(bounds[0].right, bounds[1].right)
    }

    private fun emitChange(changes: MutableSharedFlow<Unit>, update: () -> Unit) {
        compose.runOnIdle {
            update()
            check(changes.tryEmit(Unit))
        }
    }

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

    private fun serviceItem(
        service: RemoteDevicePolicyService,
        action: RemoteDevicePolicyAction,
    ) = RemoteDeviceServicePolicy(service, action, null)

    private fun remoteDeviceService(
        directory: suspend () -> RemoteDeviceDirectorySnapshot,
        approveConnection: suspend (String, String) -> ApprovedRemoteDevice = { _, _ ->
            error("Unexpected connection approval")
        },
        recordDuration: (RemoteDeviceDuration) -> Unit = {},
        approveService: suspend (String, RemoteDeviceAccessTarget, String) -> Unit = { _, _, _ ->
            error("Unexpected service approval")
        },
    ): RemoteDeviceActionService =
        testRemoteDeviceService(
            directory = directory,
            approveConnection = approveConnection,
            approveService = { deviceId, target, threadId, duration, _ ->
                recordDuration(duration)
                approveService(deviceId, target, threadId)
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
        setCardContent(service, composer, changes, history, dark) {
            RemoteDeviceApprovalCard(
                request,
                LocalConversationActionCards.current?.remoteDeviceActions,
            )
        }
    }

    private fun setApprovalMarkdown(
        service: RemoteDeviceActionService,
        source: String,
        messageId: String,
        dark: Boolean = false,
        density: Density? = null,
        width: Dp? = null,
        scrollable: Boolean = false,
    ) {
        setCardContent(service, dark = dark, density = density) {
            if (width != null) {
                val modifier =
                    if (scrollable) {
                        Modifier.width(width).verticalScroll(rememberScrollState())
                    } else {
                        Modifier.width(width)
                    }
                Box(modifier) { ApprovalMarkdown(source, messageId) }
            } else {
                ApprovalMarkdown(source, messageId)
            }
        }
    }

    private fun setCardContent(
        service: RemoteDeviceActionService,
        composer: ChatComposerService = TestChatComposerService(),
        changes: Flow<Unit> = emptyFlow(),
        history: StateFlow<ConversationUiState>? = null,
        dark: Boolean = false,
        density: Density? = null,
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
                                ChatActionContinuation(composer, history),
                                scope,
                                {},
                                {},
                            ),
                    )
                }
            }
            val providers =
                listOfNotNull(
                    LocalConversationActionCards provides cards,
                    density?.let { LocalDensity provides it },
                )
            CompositionLocalProvider(*providers.toTypedArray()) {
                OkouTheme(dark = dark) { content() }
            }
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
