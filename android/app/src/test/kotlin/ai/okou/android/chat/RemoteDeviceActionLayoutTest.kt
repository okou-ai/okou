package ai.okou.android.chat

import ai.okou.android.ComposeRuleFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestMotionDurationScale
import ai.okou.android.TestOkouApplication
import ai.okou.android.advance
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.remotedevices.R as RemoteDevicesR
import ai.okou.android.remotedevices.RemoteDeviceDuration
import ai.okou.android.resolvePalette
import ai.okou.android.runWithManualClock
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
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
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
            text("Access allowed").assertIsDisplayed()
            text("Allow for 1 hour").assertDoesNotExist()
            text("Continue").performClick()
            val initial =
                if (failed) "Access allowed. Couldn’t send the follow-up." else "Follow-up sent"
            text(initial).assertIsDisplayed()
            if (failed) {
                text("Continue").assertIsDisplayed()
            } else {
                text("Continue").assertDoesNotExist()
            }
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
            text("Follow-up sent").assertDoesNotExist()
            text("Continue").assertDoesNotExist()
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
        text("Before.", substring = true).assertIsDisplayed()
        text(deviceName).performScrollTo().assertIsDisplayed()
        text("Check the desktop").performScrollTo().assertIsDisplayed()
        val allow = text("Allow for 1 hour").performScrollTo().assertIsDisplayed()
        val cancel = text("Cancel").performScrollTo().assertIsDisplayed()
        val allowBounds = allow.getUnclippedBoundsInRoot()
        val cancelBounds = cancel.getUnclippedBoundsInRoot()
        text("After.", substring = true).performScrollTo().assertIsDisplayed()
        assertTrue(allowBounds.bottom - allowBounds.top >= 48.dp)
        assertTrue(cancelBounds.bottom - cancelBounds.top >= 48.dp)
        assertTrue(allowBounds.right <= 272.dp && cancelBounds.right <= 272.dp)
        assertTrue(
            "Expected wrapped controls to leave an 8dp vertical gap: $allowBounds to $cancelBounds",
            cancelBounds.top - allowBounds.bottom in 7.dp..9.dp,
        )
        allow.performScrollTo().performClick()
        text("Access allowed").performScrollTo().assertIsDisplayed()
        cancel.assertDoesNotExist()
        assertEquals(listOf(threadId to deviceId), granted)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstReadShowsAnAccessibleStaticSkeletonWithAndWithoutMotion() {
        val reading = CompletableDeferred<RemoteDeviceDirectorySnapshot>()
        val service =
            remoteDeviceService(
                directory = { reading.await() },
                approveConnection = { _, _ -> error("The grant must stay disabled while reading") },
                approveService = { _, _, _ -> error("The grant must stay disabled while reading") },
            )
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
        text("Continue authorization").assertDoesNotExist()
        text("Previous request: Old approval").assertIsDisplayed()
        text("Table shell").assertIsDisplayed()
        text("Table computer use").assertIsDisplayed()
        text(computerUsePath).assertIsDisplayed()
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)
        assertTrue(opened.isEmpty())

        compose.runOnIdle { markdown = "legacy-remote" to legacyUrl }
        compose.onAllNodesWithTag("conversation_unavailable_action_card").assertCountEquals(1)
        compose.onAllNodesWithTag("remote_device_approval_card").assertCountEquals(0)
        text("Action unavailable").assertIsDisplayed()
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)

        compose.runOnIdle {
            markdown =
                "remote-handoff" to
                    "$computerUsePath\n\n$computerUseUrl\n\n| Request |\n| --- |\n| [Table approval]($approval) |"
        }
        compose.onAllNodesWithTag("remote_device_approval_card").assertCountEquals(0)
        compose.onAllNodesWithTag("conversation_unavailable_action_card").assertCountEquals(2)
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
        // Service scope is visible immediately while the directory is still loading.
        text("Run commands").assertIsDisplayed()
        text("Run the build").assertIsDisplayed()

        compose.runOnIdle { reading.complete(directory(RemoteDevicePolicyAction.ASK)) }
        text("Build Mac in the North Room").assertIsDisplayed()
        text("Run commands").assertIsDisplayed()
        text("Access duration").performScrollTo().assertIsDisplayed()
        text("1 hour").performScrollTo().assertIsDisplayed().performClick()
        text("24 hours").performClick()
        text("24 hours").performScrollTo().assertIsDisplayed()
        val allow = text("Allow").performScrollTo().assertIsDisplayed()
        val cancel = text("Cancel").performScrollTo().assertIsDisplayed()
        assertTrue(allow.getUnclippedBoundsInRoot().right <= 272.dp)
        assertTrue(cancel.getUnclippedBoundsInRoot().right <= 272.dp)

        allow.performClick()
        text("Access allowed").performScrollTo().assertIsDisplayed()
        text("Run commands").performScrollTo().assertIsDisplayed()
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
        text("Action unavailable").assertIsDisplayed()
        text("Allow").assertDoesNotExist()

        compose.emitUnitChange(changes) { action = RemoteDevicePolicyAction.ASK }
        text("Build Mac").assertIsDisplayed()
        text("Remote desktop").assertIsDisplayed()
        text("Allow").assertIsDisplayed()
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
        text("Build Mac").assertIsDisplayed()
        text("Resources").assertIsDisplayed()
        text("Read CPU and memory").assertIsDisplayed()
        text("Allow").performClick()
        text("Access allowed").assertIsDisplayed()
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
        text("Build Mac").assertIsDisplayed()
        val scope =
            text(
                    "Across all your chats, the agent can run commands, access files and the network, control this Mac and view resource usage.",
                )
                .assertIsDisplayed()
        val reason = text("Check the desktop").assertIsDisplayed()
        assertTrue(scope.getUnclippedBoundsInRoot().bottom <= reason.getUnclippedBoundsInRoot().top)
        val allow = text("Allow").performScrollTo().assertIsDisplayed()
        val cancel = text("Cancel").performScrollTo().assertIsDisplayed()
        assertTrue(allow.getUnclippedBoundsInRoot().right <= 272.dp)
        assertTrue(cancel.getUnclippedBoundsInRoot().right <= 272.dp)

        allow.performScrollTo().performClick()
        text("Access allowed").performScrollTo().assertIsDisplayed()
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

        text(continueLabel).assertIsEnabled().performClick()
        text(followupFailed).assertIsDisplayed()
        text(continueLabel).assertIsEnabled()

        compose.emitUnitChange(changes) { failDirectory = true }
        text(checkFailed).assertIsDisplayed()
        text(followupFailed).assertIsDisplayed()
        text(continueLabel).assertIsNotEnabled()

        compose.emitUnitChange(changes) { failDirectory = false }
        text(followupFailed).assertIsDisplayed()
        text(checkFailed).assertDoesNotExist()
        text(continueLabel).assertIsEnabled()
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
        text(allowed).assertIsDisplayed()
        text(checkFailed).assertIsDisplayed()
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
                val followupSent =
                    compose.activity.getString(UiR.string.conversation_action_followup_sent)
                text(followupSent).assertIsDisplayed()
            } finally {
                releaseApprove.complete(Unit)
                releaseFirstSend.complete(Unit)
                releaseRetrySend.complete(Unit)
            }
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

    private fun setApprovalMarkdown(
        service: RemoteDeviceActionService,
        source: String,
        messageId: String,
        dark: Boolean = false,
        density: Density? = null,
        width: Dp? = null,
        scrollable: Boolean = false,
    ) {
        compose.setRemoteDeviceCardContent(
            service = service,
            dark = dark,
            density = density,
            width = width,
            scrollable = scrollable,
        ) {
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
