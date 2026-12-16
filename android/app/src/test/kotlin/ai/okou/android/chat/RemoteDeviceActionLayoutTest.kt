package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RemoteDeviceAccessTarget
import ai.okou.android.api.RemoteDeviceService
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.RemoteDevice
import ai.okou.android.api.generated.RemoteDeviceDirectory
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItem
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemResourcePolicy
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemResourcePolicyAction
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItem
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItemAction
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItemServicesItemService
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.resolvePalette
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import java.net.ConnectException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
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
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun sendInput(request: SendRequestVariant1): Nothing =
                    error("Passive refresh must not send")
            }
        val service =
            object : RemoteDeviceActionService {
                override suspend fun remoteDeviceDirectory() =
                    RemoteDeviceDirectory(
                        listOf(
                            RemoteDeviceDirectoryDevicesItem(
                                deviceId,
                                "Desktop",
                                granted,
                                null,
                                emptyList(),
                            ),
                        ),
                    )

                override suspend fun approveRemoteConnection(
                    threadId: String,
                    deviceId: String,
                ): Nothing = error("Passive refresh must not approve")

                override suspend fun approveRemoteDeviceService(
                    deviceId: String,
                    target: RemoteDeviceAccessTarget,
                    threadId: String,
                ): Nothing = error("Passive refresh must not approve")
            }
        compose.setContent {
            val cards = viewModel {
                ConversationActionCards.forTesting(
                    changes.map { ChatChanges(remoteDevices = true) },
                ) { scope ->
                    ConversationActionCardStores(
                        remoteDeviceActions =
                            RemoteDeviceActionModel(
                                service,
                                composer,
                                scope,
                                {},
                                {},
                                history = history,
                            ),
                    )
                }
            }
            CompositionLocalProvider(LocalConversationActionCards provides cards) {
                OkouTheme(dark = true) {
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
        compose.onNodeWithText("Allow for 1 hour").assertIsDisplayed()
        compose.runOnIdle {
            granted = true
            check(changes.tryEmit(Unit))
        }
        compose.onNodeWithText("Continue").assertIsDisplayed()
        compose.runOnIdle { history.value = historyWithInput(threadId, actionId) }
        compose.onNodeWithText("Follow-up sent").assertIsDisplayed()
        compose.onNodeWithText("Continue").assertDoesNotExist()
    }

    @Test
    fun existingAccessOffersContinueAndSendsTheOriginalInput() {
        checkExistingAccess(failed = false)
    }

    @Test
    fun laterReceiptReplacesFailedFollowupWithoutResending() {
        checkExistingAccess(failed = true)
    }

    private fun checkExistingAccess(failed: Boolean) {
        val sent = mutableListOf<SendRequestVariant1>()
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                    sent += request
                    if (failed) throw ApiFailure.Http(403, null, null, null)
                    return AcceptedInput(threadId)
                }
            }
        val service =
            object : RemoteDeviceActionService {
                override suspend fun remoteDeviceDirectory() =
                    RemoteDeviceDirectory(
                        listOf(
                            RemoteDeviceDirectoryDevicesItem(
                                deviceId,
                                "Desktop",
                                true,
                                null,
                                emptyList(),
                            ),
                        ),
                    )

                override suspend fun approveRemoteConnection(
                    threadId: String,
                    deviceId: String,
                ): Nothing = error("The grant is already active")

                override suspend fun approveRemoteDeviceService(
                    deviceId: String,
                    target: RemoteDeviceAccessTarget,
                    threadId: String,
                ): Nothing = error("The grant is already active")
            }
        val request =
            RemoteDeviceRequest(threadId, deviceId, actionId, "Check the desktop", "Continue task")
        val history = MutableStateFlow(ConversationUiState())
        compose.setContent {
            val cards = viewModel {
                ConversationActionCards.forTesting { scope ->
                    ConversationActionCardStores(
                        remoteDeviceActions =
                            RemoteDeviceActionModel(
                                service,
                                composer,
                                scope,
                                {},
                                {},
                                history = history,
                            ),
                    )
                }
            }
            CompositionLocalProvider(LocalConversationActionCards provides cards) {
                OkouTheme(dark = false) { RemoteDeviceApprovalCard(request) }
            }
        }
        compose.onNodeWithText("Access allowed").assertIsDisplayed()
        compose.onNodeWithText("Allow for 1 hour").assertDoesNotExist()
        compose.onNodeWithText("Continue").performClick()
        val initial =
            if (failed) "Access allowed. Couldn’t send the follow-up." else "Follow-up sent"
        compose.onNodeWithText(initial).assertIsDisplayed()
        if (failed) {
            compose.onNodeWithText("Continue").assertIsDisplayed()
        } else {
            compose.onNodeWithText("Continue").assertDoesNotExist()
        }
        compose.runOnIdle {
            history.value = historyWithInput(threadId, deviceId, FollowupDelivery.Revoked)
        }
        compose.onNodeWithText(initial).assertIsDisplayed()
        compose.runOnIdle {
            history.value = historyWithInput(threadId, actionId, FollowupDelivery.Sent)
        }
        compose.onNodeWithText("Follow-up sent").assertIsDisplayed()
        compose.onNodeWithText("Continue").assertDoesNotExist()
        compose.runOnIdle {
            history.value = historyWithInput(threadId, actionId, FollowupDelivery.Rejected)
        }
        compose.onNodeWithText("Follow-up rejected").assertIsDisplayed()
        compose.onNodeWithText("Follow-up sent").assertDoesNotExist()
        compose.onNodeWithText("Continue").assertDoesNotExist()
        assertEquals(actionId, sent.single().clientEventId)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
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

                override suspend fun approveRemoteConnection(
                    threadId: String,
                    deviceId: String,
                ): RemoteDevice {
                    granted += threadId to deviceId
                    return RemoteDevice(deviceId, deviceName, true, null)
                }

                override suspend fun approveRemoteDeviceService(
                    deviceId: String,
                    target: RemoteDeviceAccessTarget,
                    threadId: String,
                ): Nothing = error("Connection approval must not call service access")
            }
        compose.setContent {
            val cards = viewModel {
                ConversationActionCards.forTesting { scope ->
                    ConversationActionCardStores(
                        remoteDeviceActions =
                            RemoteDeviceActionModel(
                                service,
                                TestChatComposerService(),
                                scope,
                                {},
                                {},
                            ),
                    )
                }
            }
            CompositionLocalProvider(
                LocalConversationActionCards provides cards,
                LocalDensity provides Density(1f, 2f),
            ) {
                OkouTheme(dark = true) {
                    Box(Modifier.width(272.dp)) {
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
        assertTrue(allowBounds.right <= 272.dp && cancelBounds.right <= 272.dp)
        assertTrue(
            "Expected wrapped controls to leave an 8dp vertical gap: $allowBounds to $cancelBounds",
            cancelBounds.top - allowBounds.bottom in 7.dp..9.dp,
        )
        allow.performClick()
        compose.onNodeWithText("Access allowed").assertIsDisplayed()
        cancel.assertDoesNotExist()
        assertEquals(listOf(threadId to deviceId), granted)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstReadShowsAnAccessibleStaticSkeletonWithAndWithoutMotion() {
        val reading = CompletableDeferred<RemoteDeviceDirectory>()
        val service =
            object : RemoteDeviceActionService {
                override suspend fun remoteDeviceDirectory() = reading.await()

                override suspend fun approveRemoteConnection(threadId: String, deviceId: String) =
                    error("The grant must stay disabled while reading")

                override suspend fun approveRemoteDeviceService(
                    deviceId: String,
                    target: RemoteDeviceAccessTarget,
                    threadId: String,
                ) = error("The grant must stay disabled while reading")
            }
        val skeleton = compose.onNodeWithTag("remote_device_name_skeleton")
        val fill =
            resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false).surfaceContainerHigh
        fun sampleFill() =
            skeleton.captureToImage().toPixelMap().let { it[it.width / 2, it.height / 2] }

        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                val cards = viewModel {
                    ConversationActionCards.forTesting { scope ->
                        ConversationActionCardStores(
                            remoteDeviceActions =
                                RemoteDeviceActionModel(
                                    service,
                                    TestChatComposerService(),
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
            compose.mainClock.advanceTimeBy(224)
            skeleton.assertDoesNotExist()
            compose.mainClock.advanceTimeBy(64)
            skeleton.assertContentDescriptionEquals("Checking request…")
            assertEquals(fill, sampleFill())
            compose.mainClock.advanceTimeBy(800)
            assertEquals(fill, sampleFill())

            compose.runOnIdle { animationScale.floatValue = 0f }
            compose.mainClock.advanceTimeBy(800)
            assertEquals(fill, sampleFill())
        } finally {
            reading.cancel()
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun removalAfterAConnectionFailureMakesTheApprovalUnavailable() {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var devices =
            listOf(RemoteDeviceDirectoryDevicesItem(deviceId, "Desktop", false, null, emptyList()))
        val service =
            object : RemoteDeviceActionService {
                override suspend fun remoteDeviceDirectory() = RemoteDeviceDirectory(devices)

                override suspend fun approveRemoteConnection(
                    threadId: String,
                    deviceId: String,
                ): RemoteDevice {
                    throw ApiFailure.Network(ConnectException("connection refused"))
                }

                override suspend fun approveRemoteDeviceService(
                    deviceId: String,
                    target: RemoteDeviceAccessTarget,
                    threadId: String,
                ): Nothing = error("Unexpected service grant")
            }
        compose.setContent {
            val cards = viewModel {
                ConversationActionCards.forTesting(
                    changes.map { ChatChanges(remoteDevices = true) },
                ) { scope ->
                    ConversationActionCardStores(
                        remoteDeviceActions =
                            RemoteDeviceActionModel(
                                service,
                                TestChatComposerService(),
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
        compose
            .onNodeWithText("Couldn’t reach Okou.", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextColor(resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false).error)

        compose.runOnIdle {
            devices = emptyList()
            check(changes.tryEmit(Unit))
        }
        compose.onNodeWithText("Action unavailable").assertIsDisplayed()
        allow.assertDoesNotExist()
    }

    @Test
    fun removingDeviceAfterDirectoryCheckFailsMakesTheApprovalUnavailable() {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var failDirectory = true
        var devices =
            listOf(RemoteDeviceDirectoryDevicesItem(deviceId, "Desktop", false, null, emptyList()))
        val service =
            object : RemoteDeviceActionService {
                override suspend fun remoteDeviceDirectory(): RemoteDeviceDirectory {
                    if (failDirectory) throw ApiFailure.IncompatibleResponse()
                    return RemoteDeviceDirectory(devices)
                }

                override suspend fun approveRemoteConnection(
                    threadId: String,
                    deviceId: String,
                ): RemoteDevice = error("The grant must stay disabled")

                override suspend fun approveRemoteDeviceService(
                    deviceId: String,
                    target: RemoteDeviceAccessTarget,
                    threadId: String,
                ): Nothing = error("The grant must stay disabled")
            }
        compose.setContent {
            val cards = viewModel {
                ConversationActionCards.forTesting(
                    changes.map { ChatChanges(remoteDevices = true) },
                ) { scope ->
                    ConversationActionCardStores(
                        remoteDeviceActions =
                            RemoteDeviceActionModel(
                                service,
                                TestChatComposerService(),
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
        val failure = compose.onNodeWithText("Couldn’t check this request.", useUnmergedTree = true)
        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        failure.assertIsDisplayed().assertTextColor(colors.onSurfaceVariant)
        compose.onNodeWithText("Try again").assertDoesNotExist()

        compose.runOnIdle {
            failDirectory = false
            devices = emptyList()
            check(changes.tryEmit(Unit))
        }
        compose.onNodeWithText("Action unavailable").assertIsDisplayed()
        failure.assertDoesNotExist()
    }

    @Test
    fun historicalRemoteAuthorizationLinksExplainHowToRequestAccessWithoutOfferingAnAction() {
        val shellPath = "/computer-use/shell/authorize/$actionId"
        val shellUrl = "https://app.okou.ai$shellPath?threadId=$threadId&callbackPrompt=Continue"
        val computerUsePath =
            "/computer-use/authorize/vm0_computer_use_authorization_request_${"A".repeat(43)}"
        val computerUseUrl =
            "https://app.okou.ai$computerUsePath?threadId=$threadId&callbackPrompt=Use+build+%2B+logs"
        val source =
            """
            $shellPath

            Previous request: [Old approval]($computerUseUrl)

            | Shell | Computer Use |
            | --- | --- |
            | [Table shell]($shellUrl) | [Table computer use]($computerUseUrl) |

            `$computerUsePath`
            """
                .trimIndent()
        compose.setContent {
            OkouTheme(dark = false) {
                HistoryMarkdown(
                    source = source,
                    style = MaterialTheme.typography.bodyLarge,
                    artifacts = null,
                    messageId = "remote-auth-history",
                    artifactTurnKey = "remote-auth-history",
                    links = ConversationLinkActions({ _, _ -> error("Unexpected link") }, null, {}),
                    actionContext = ConversationActionContext(threadId),
                )
            }
        }
        compose.onAllNodesWithText("Action unavailable").assertCountEquals(2)
        compose
            .onAllNodesWithText(
                "This remote access link is no longer valid. Ask Okou to request remote device access.",
            )
            .assertCountEquals(2)
        compose.onNodeWithText("Previous request: Old approval").assertIsDisplayed()
        compose.onNodeWithText("Table shell").assertIsDisplayed()
        compose.onNodeWithText("Table computer use").assertIsDisplayed()
        compose.onNodeWithText(computerUsePath).assertIsDisplayed()
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)
    }

    @Test
    fun remoteApprovalInATableOpensExactBrowserTargetWhileRetiredLinkStaysInert() {
        val retiredPath =
            "/computer-use/authorize/vm0_computer_use_authorization_request_${"A".repeat(43)}"
        val retired =
            "https://app.okou.ai$retiredPath?threadId=$threadId&callbackPrompt=Use+build+%2B+logs"
        val opened = mutableListOf<ConversationLink>()
        compose.setContent {
            OkouTheme(dark = false) {
                HistoryMarkdown(
                    source =
                        "$retiredPath\n\n$retired\n\n| Request |\n| --- |\n| [Table approval]($approval) |",
                    style = MaterialTheme.typography.bodyLarge,
                    artifacts = null,
                    messageId = "remote-handoff",
                    artifactTurnKey = "remote-handoff",
                    links = ConversationLinkActions({ link, _ -> opened += link }, null, {}),
                    actionContext = ConversationActionContext(threadId),
                )
            }
        }
        compose.onAllNodesWithTag("remote_device_approval_card").assertCountEquals(0)
        compose.onAllNodesWithTag("conversation_unavailable_action_card").assertCountEquals(2)
        compose
            .onAllNodesWithText(
                "This remote access link is no longer valid. Ask Okou to request remote device access.",
            )
            .assertCountEquals(2)
        compose.onNodeWithText("Continue authorization").assertDoesNotExist()
        compose.onNodeWithText("Table approval").performFirstLinkClick()
        assertEquals(listOf(conversationLink(approval)), opened)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun serviceScopedApprovalShowsServiceLabelDuringLoadAndApprovesService() {
        val reading = CompletableDeferred<RemoteDeviceDirectory>()
        val serviceGrants = mutableListOf<Triple<String, RemoteDeviceAccessTarget, String>>()
        var execAction = RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK
        val service =
            object : RemoteDeviceActionService {
                override suspend fun remoteDeviceDirectory(): RemoteDeviceDirectory =
                    if (!reading.isCompleted) {
                        reading.await()
                    } else {
                        RemoteDeviceDirectory(
                            listOf(
                                RemoteDeviceDirectoryDevicesItem(
                                    deviceId,
                                    "Build Mac in the North Room",
                                    true,
                                    null,
                                    emptyList(),
                                    services =
                                        listOf(
                                            RemoteDeviceDirectoryDevicesItemServicesItem(
                                                RemoteDeviceDirectoryDevicesItemServicesItemService
                                                    .FS,
                                                RemoteDeviceDirectoryDevicesItemServicesItemAction
                                                    .ALLOW,
                                                null,
                                            ),
                                            RemoteDeviceDirectoryDevicesItemServicesItem(
                                                RemoteDeviceDirectoryDevicesItemServicesItemService
                                                    .EXEC,
                                                execAction,
                                                null,
                                            ),
                                        ),
                                ),
                            ),
                        )
                    }

                override suspend fun approveRemoteConnection(
                    threadId: String,
                    deviceId: String,
                ): Nothing = error("Service approval must not call connection approval")

                override suspend fun approveRemoteDeviceService(
                    deviceId: String,
                    target: RemoteDeviceAccessTarget,
                    threadId: String,
                ) {
                    serviceGrants += Triple(deviceId, target, threadId)
                    execAction = RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW
                }
            }
        val scopedUrl =
            "/chats/$threadId?remoteConnectionApproval=$deviceId&remoteService=exec&actionId=$actionId&reason=Run+the+build"
        compose.setContent {
            val cards = viewModel {
                ConversationActionCards.forTesting { scope ->
                    ConversationActionCardStores(
                        remoteDeviceActions =
                            RemoteDeviceActionModel(
                                service,
                                TestChatComposerService(),
                                scope,
                                {},
                                {},
                            ),
                    )
                }
            }
            CompositionLocalProvider(
                LocalConversationActionCards provides cards,
                LocalDensity provides Density(1f, 2f),
            ) {
                OkouTheme(dark = true) {
                    Box(Modifier.width(272.dp)) {
                        HistoryMarkdown(
                            source = scopedUrl,
                            style = MaterialTheme.typography.bodyLarge,
                            artifacts = null,
                            messageId = "remote-service",
                            artifactTurnKey = "remote-service",
                            actionContext = ConversationActionContext(threadId),
                        )
                    }
                }
            }
        }
        // Service scope is visible immediately while the directory is still loading.
        compose.onNodeWithText("Run commands").assertIsDisplayed()
        compose.onNodeWithText("Run the build").assertIsDisplayed()

        compose.runOnIdle {
            reading.complete(
                RemoteDeviceDirectory(
                    listOf(
                        RemoteDeviceDirectoryDevicesItem(
                            deviceId,
                            "Build Mac in the North Room",
                            true,
                            null,
                            emptyList(),
                            services =
                                listOf(
                                    RemoteDeviceDirectoryDevicesItemServicesItem(
                                        RemoteDeviceDirectoryDevicesItemServicesItemService.FS,
                                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW,
                                        null,
                                    ),
                                    RemoteDeviceDirectoryDevicesItemServicesItem(
                                        RemoteDeviceDirectoryDevicesItemServicesItemService.EXEC,
                                        RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK,
                                        null,
                                    ),
                                ),
                        ),
                    ),
                ),
            )
        }
        compose.onNodeWithText("Build Mac in the North Room").assertIsDisplayed()
        compose.onNodeWithText("Run commands").assertIsDisplayed()
        val allow = compose.onNodeWithText("Allow for 1 hour").assertIsDisplayed()
        val cancel = compose.onNodeWithText("Cancel").assertIsDisplayed()
        assertTrue(allow.getUnclippedBoundsInRoot().right <= 272.dp)
        assertTrue(cancel.getUnclippedBoundsInRoot().right <= 272.dp)

        allow.performClick()
        compose.onNodeWithText("Access allowed").assertIsDisplayed()
        compose.onNodeWithText("Run commands").assertIsDisplayed()
        cancel.assertDoesNotExist()
        assertEquals(
            listOf(Triple(deviceId, RemoteDeviceAccessTarget.EXEC, threadId)),
            serviceGrants,
        )
    }

    @Test
    fun deniedServiceShowsUnavailableAndRecoversWhenPolicyChangesToAsk() {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var action = RemoteDeviceDirectoryDevicesItemServicesItemAction.DENY
        val service =
            object : RemoteDeviceActionService {
                override suspend fun remoteDeviceDirectory() =
                    RemoteDeviceDirectory(
                        listOf(
                            RemoteDeviceDirectoryDevicesItem(
                                deviceId,
                                "Build Mac",
                                true,
                                null,
                                emptyList(),
                                services =
                                    listOf(
                                        RemoteDeviceDirectoryDevicesItemServicesItem(
                                            RemoteDeviceDirectoryDevicesItemServicesItemService
                                                .DESKTOP,
                                            action,
                                            null,
                                        ),
                                    ),
                            ),
                        ),
                    )

                override suspend fun approveRemoteConnection(
                    threadId: String,
                    deviceId: String,
                ): Nothing = error("Denied service must not approve")

                override suspend fun approveRemoteDeviceService(
                    deviceId: String,
                    target: RemoteDeviceAccessTarget,
                    threadId: String,
                ): Nothing = error("Denied service must not approve")
            }
        compose.setContent {
            val cards = viewModel {
                ConversationActionCards.forTesting(
                    changes.map { ChatChanges(remoteDevices = true) },
                ) { scope ->
                    ConversationActionCardStores(
                        remoteDeviceActions =
                            RemoteDeviceActionModel(
                                service,
                                TestChatComposerService(),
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
                        RemoteDeviceRequest(
                            threadId,
                            deviceId,
                            actionId,
                            "Inspect UI",
                            null,
                            RemoteDeviceService.DESKTOP,
                        ),
                    )
                }
            }
        }
        compose.onNodeWithText("Action unavailable").assertIsDisplayed()
        compose.onNodeWithText("Allow for 1 hour").assertDoesNotExist()

        compose.runOnIdle {
            action = RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK
            check(changes.tryEmit(Unit))
        }
        compose.onNodeWithText("Build Mac").assertIsDisplayed()
        compose.onNodeWithText("Remote desktop").assertIsDisplayed()
        compose.onNodeWithText("Allow for 1 hour").assertIsDisplayed()
    }

    @Test
    fun historicalRemoteDeviceApprovalLinkRendersUnavailableCard() {
        val legacyUrl =
            "/chats/$threadId?remoteDeviceApproval=$deviceId&actionId=$actionId&reason=Check+the+desktop"
        compose.setContent {
            OkouTheme(dark = false) {
                HistoryMarkdown(
                    source = legacyUrl,
                    style = MaterialTheme.typography.bodyLarge,
                    artifacts = null,
                    messageId = "legacy-remote",
                    artifactTurnKey = "legacy-remote",
                    links = ConversationLinkActions({ _, _ -> error("Unexpected link") }, null, {}),
                    actionContext = ConversationActionContext(threadId),
                )
            }
        }
        compose.onAllNodesWithTag("conversation_unavailable_action_card").assertCountEquals(1)
        compose.onAllNodesWithTag("remote_device_approval_card").assertCountEquals(0)
        compose.onNodeWithText("Action unavailable").assertIsDisplayed()
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)
    }

    @Test
    fun resourcesScopedApprovalShowsResourcesLabelAndApprovesResourcePolicy() {
        val serviceGrants = mutableListOf<Triple<String, RemoteDeviceAccessTarget, String>>()
        var resourceAction = RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ASK
        val service =
            object : RemoteDeviceActionService {
                override suspend fun remoteDeviceDirectory() =
                    RemoteDeviceDirectory(
                        listOf(
                            RemoteDeviceDirectoryDevicesItem(
                                deviceId,
                                "Build Mac",
                                false,
                                null,
                                emptyList(),
                                services = emptyList(),
                                resourcePolicy =
                                    RemoteDeviceDirectoryDevicesItemResourcePolicy(
                                        resourceAction,
                                        null,
                                    ),
                            ),
                        ),
                    )

                override suspend fun approveRemoteConnection(
                    threadId: String,
                    deviceId: String,
                ): Nothing = error("Resources approval must not call connection approval")

                override suspend fun approveRemoteDeviceService(
                    deviceId: String,
                    target: RemoteDeviceAccessTarget,
                    threadId: String,
                ) {
                    serviceGrants += Triple(deviceId, target, threadId)
                    resourceAction = RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ALLOW
                }
            }
        val resourcesUrl =
            "/chats/$threadId?remoteConnectionApproval=$deviceId&remoteService=resources&actionId=$actionId&reason=Read+CPU+and+memory"
        compose.setContent {
            val cards = viewModel {
                ConversationActionCards.forTesting { scope ->
                    ConversationActionCardStores(
                        remoteDeviceActions =
                            RemoteDeviceActionModel(
                                service,
                                TestChatComposerService(),
                                scope,
                                {},
                                {},
                            ),
                    )
                }
            }
            CompositionLocalProvider(LocalConversationActionCards provides cards) {
                OkouTheme(dark = false) {
                    HistoryMarkdown(
                        source = resourcesUrl,
                        style = MaterialTheme.typography.bodyLarge,
                        artifacts = null,
                        messageId = "remote-resources",
                        artifactTurnKey = "remote-resources",
                        actionContext = ConversationActionContext(threadId),
                    )
                }
            }
        }
        compose.onNodeWithText("Build Mac").assertIsDisplayed()
        compose.onNodeWithText("Resources").assertIsDisplayed()
        compose.onNodeWithText("Read CPU and memory").assertIsDisplayed()
        compose.onNodeWithText("Allow for 1 hour").performClick()
        compose.onNodeWithText("Access allowed").assertIsDisplayed()
        assertEquals(
            listOf(Triple(deviceId, RemoteDeviceAccessTarget.RESOURCES, threadId)),
            serviceGrants,
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun unifiedMacApprovalShowsScopeAboveReasonAndApprovesMac() {
        val serviceGrants = mutableListOf<Triple<String, RemoteDeviceAccessTarget, String>>()
        var serviceAction = RemoteDeviceDirectoryDevicesItemServicesItemAction.ASK
        var resourceAction = RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ASK
        val service =
            object : RemoteDeviceActionService {
                override suspend fun remoteDeviceDirectory() =
                    RemoteDeviceDirectory(
                        listOf(
                            RemoteDeviceDirectoryDevicesItem(
                                deviceId,
                                "Build Mac",
                                false,
                                null,
                                emptyList(),
                                services =
                                    listOf(
                                        RemoteDeviceDirectoryDevicesItemServicesItem(
                                            RemoteDeviceDirectoryDevicesItemServicesItemService
                                                .EXEC,
                                            serviceAction,
                                            null,
                                        ),
                                        RemoteDeviceDirectoryDevicesItemServicesItem(
                                            RemoteDeviceDirectoryDevicesItemServicesItemService.FS,
                                            serviceAction,
                                            null,
                                        ),
                                    ),
                                resourcePolicy =
                                    RemoteDeviceDirectoryDevicesItemResourcePolicy(
                                        resourceAction,
                                        null,
                                    ),
                                unifiedAccess = true,
                            ),
                        ),
                    )

                override suspend fun approveRemoteConnection(
                    threadId: String,
                    deviceId: String,
                ): Nothing = error("Unified Mac approval must use service access")

                override suspend fun approveRemoteDeviceService(
                    deviceId: String,
                    target: RemoteDeviceAccessTarget,
                    threadId: String,
                ) {
                    serviceGrants += Triple(deviceId, target, threadId)
                    serviceAction = RemoteDeviceDirectoryDevicesItemServicesItemAction.ALLOW
                    resourceAction = RemoteDeviceDirectoryDevicesItemResourcePolicyAction.ALLOW
                }
            }
        compose.setContent {
            val cards = viewModel {
                ConversationActionCards.forTesting { scope ->
                    ConversationActionCardStores(
                        remoteDeviceActions =
                            RemoteDeviceActionModel(
                                service,
                                TestChatComposerService(),
                                scope,
                                {},
                                {},
                            ),
                    )
                }
            }
            CompositionLocalProvider(
                LocalConversationActionCards provides cards,
                LocalDensity provides Density(1f, 2f),
            ) {
                OkouTheme(dark = true) {
                    Box(Modifier.width(272.dp).verticalScroll(rememberScrollState())) {
                        HistoryMarkdown(
                            source = approval,
                            style = MaterialTheme.typography.bodyLarge,
                            artifacts = null,
                            messageId = "remote-unified-mac",
                            artifactTurnKey = "remote-unified-mac",
                            actionContext = ConversationActionContext(threadId),
                        )
                    }
                }
            }
        }
        compose.onNodeWithText("Build Mac").assertIsDisplayed()
        val scope =
            compose
                .onNodeWithText(
                    "Across all your chats, the agent can run commands, access files and the network, control this Mac and view resource usage.",
                )
                .assertIsDisplayed()
        val reason = compose.onNodeWithText("Check the desktop").assertIsDisplayed()
        assertTrue(scope.getUnclippedBoundsInRoot().bottom <= reason.getUnclippedBoundsInRoot().top)
        val allow = compose.onNodeWithText("Allow for 1 hour").performScrollTo().assertIsDisplayed()
        val cancel = compose.onNodeWithText("Cancel").performScrollTo().assertIsDisplayed()
        assertTrue(allow.getUnclippedBoundsInRoot().right <= 272.dp)
        assertTrue(cancel.getUnclippedBoundsInRoot().right <= 272.dp)

        allow.performScrollTo().performClick()
        compose.onNodeWithText("Access allowed").performScrollTo().assertIsDisplayed()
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
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                    throw ApiFailure.Http(503, null, null, null)
                }
            }
        val service =
            object : RemoteDeviceActionService {
                override suspend fun remoteDeviceDirectory(): RemoteDeviceDirectory {
                    if (failDirectory) throw ApiFailure.IncompatibleResponse()
                    return RemoteDeviceDirectory(
                        listOf(
                            RemoteDeviceDirectoryDevicesItem(
                                deviceId,
                                "Desktop",
                                true,
                                null,
                                emptyList(),
                            ),
                        ),
                    )
                }

                override suspend fun approveRemoteConnection(
                    threadId: String,
                    deviceId: String,
                ): Nothing = error("Existing grant must not re-approve")

                override suspend fun approveRemoteDeviceService(
                    deviceId: String,
                    target: RemoteDeviceAccessTarget,
                    threadId: String,
                ): Nothing = error("Existing grant must not re-approve")
            }
        compose.setContent {
            val cards = viewModel {
                ConversationActionCards.forTesting(
                    changes.map { ChatChanges(remoteDevices = true) },
                ) { scope ->
                    ConversationActionCardStores(
                        remoteDeviceActions =
                            RemoteDeviceActionModel(
                                service,
                                composer,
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
        val checkFailed = compose.activity.getString(R.string.conversation_action_check_failed)
        val followupFailed =
            compose.activity.getString(R.string.conversation_action_access_followup_failed)
        val continueLabel = compose.activity.getString(R.string.conversation_action_continue)

        compose.onNodeWithText(continueLabel).assertIsEnabled().performClick()
        compose.onNodeWithText(followupFailed).assertIsDisplayed()
        compose.onNodeWithText(continueLabel).assertIsEnabled()

        compose.runOnIdle {
            failDirectory = true
            check(changes.tryEmit(Unit))
        }
        compose.onNodeWithText(checkFailed).assertIsDisplayed()
        compose.onNodeWithText(followupFailed).assertDoesNotExist()
        compose.onNodeWithText(continueLabel).assertIsNotEnabled()

        compose.runOnIdle {
            failDirectory = false
            check(changes.tryEmit(Unit))
        }
        compose.onNodeWithText(followupFailed).assertIsDisplayed()
        compose.onNodeWithText(checkFailed).assertDoesNotExist()
        compose.onNodeWithText(continueLabel).assertIsEnabled()
    }

    @Test
    fun initialSkeletonHidesApprovalButtonsAndContinuingKeepsContinueDisabled() {
        val reading = CompletableDeferred<RemoteDeviceDirectory>()
        val sending = CompletableDeferred<AcceptedInput>()
        val service =
            object : RemoteDeviceActionService {
                override suspend fun remoteDeviceDirectory() = reading.await()

                override suspend fun approveRemoteConnection(
                    threadId: String,
                    deviceId: String,
                ): Nothing = error("Unexpected grant")

                override suspend fun approveRemoteDeviceService(
                    deviceId: String,
                    target: RemoteDeviceAccessTarget,
                    threadId: String,
                ): Nothing = error("Unexpected service grant")
            }
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun sendInput(request: SendRequestVariant1) = sending.await()
            }
        compose.setContent {
            val cards = viewModel {
                ConversationActionCards.forTesting { scope ->
                    ConversationActionCardStores(
                        remoteDeviceActions =
                            RemoteDeviceActionModel(
                                service,
                                composer,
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
        try {
            compose.onNodeWithText("Allow for 1 hour").assertDoesNotExist()
            compose.onNodeWithText("Cancel").assertDoesNotExist()
            compose.runOnIdle {
                reading.complete(
                    RemoteDeviceDirectory(
                        listOf(
                            RemoteDeviceDirectoryDevicesItem(
                                deviceId,
                                "Desktop",
                                true,
                                null,
                                emptyList(),
                            ),
                        ),
                    ),
                )
            }
            compose.onNodeWithText("Continue").assertIsDisplayed().assertIsEnabled().performClick()
            compose.onNodeWithText("Access allowed. Sending follow-up…").assertIsDisplayed()
            compose.onNodeWithText("Continue").assertIsDisplayed().assertIsNotEnabled()
            compose.runOnIdle { sending.complete(AcceptedInput(threadId)) }
            compose.onNodeWithText("Follow-up sent").assertIsDisplayed()
            compose.onNodeWithText("Continue").assertDoesNotExist()
        } finally {
            reading.cancel()
            sending.cancel()
        }
    }
}
