package ai.okou.android.chat

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_MANUAL_EXAMPLE
import ai.okou.android.ComposeRuleFixture
import ai.okou.android.ComposeTestModels
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.connectors.ConnectorAccountPolicyChoice
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.connectors.PermissionDuration
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.node
import ai.okou.android.resolvePalette
import ai.okou.android.testConfirmedChat
import ai.okou.android.text
import ai.okou.android.waitAny
import ai.okou.android.withKeyboardInput
import ai.okou.android.withViewModels
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import androidx.test.ext.junit.rules.ActivityScenarioRule
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal fun AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>
    .withConnectorApi(
    includeGrantExamples: Boolean = false,
    block: ConnectorConversationFixture.(ConnectorApiFixture) -> Unit,
) {
    ConnectorApiFixture(includeGrantExamples = includeGrantExamples).use { api ->
        withViewModels("connector conversation") { models ->
            ConnectorConversationFixture(this, models, api.service).block(api)
        }
    }
}

internal fun AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>
    .withConnectorServer(dispatcher: Dispatcher, block: ConnectorConversationFixture.() -> Unit) {
    withMockConnectorService({ it.dispatcher = dispatcher }) { _, service ->
        withViewModels("connector conversation") { models ->
            ConnectorConversationFixture(this, models, service).block()
        }
    }
}

internal class ConnectorConversationFixture(
    private val rule:
        AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>,
    private val models: ComposeTestModels,
    private val service: ConnectorService,
) {
    fun renderConversation(
        send: (SendRequestVariant1) -> AcceptedInput = { error("No callback") },
        invalidations: Flow<ChatChanges> = emptyFlow(),
        history: StateFlow<ConversationUiState>? = null,
        dark: Boolean = false,
        lifecycleOwner: LifecycleOwner = rule.activity,
        content: @Composable () -> Unit,
    ) {
        val composer = TestChatComposerService(onSend = send)
        val auth =
            models.create("authorization") {
                ConnectorModel(service, authorized = { true }, sessionFailure = { throw it })
            }
        val cards =
            models.create("cards") {
                val overlays = ConversationCardOverlaySlot()
                val overlay = ConversationConnectorAuthorization(auth, overlays)
                ConversationActionCards.forTesting(invalidations, overlays) { scope ->
                    ConversationActionCardStores(
                        connectors =
                            ConnectorCardStores(
                                service,
                                ChatActionContinuation(composer, history),
                                overlay,
                                {},
                                { throw it },
                                scope,
                            ),
                    )
                }
            }
        rule.setContent {
            CompositionLocalProvider(
                LocalLifecycleOwner provides lifecycleOwner,
                LocalConversationActionCards provides cards,
            ) {
                OkouTheme(dark = dark) {
                    content()
                    ConversationCardOverlayHost(cards)
                }
            }
        }
    }

    fun renderCard(
        block: ConversationActionBlock.Connector,
        invalidations: Flow<ChatChanges> = emptyFlow(),
        history: StateFlow<ConversationUiState>? = null,
        dark: Boolean = false,
        send: (SendRequestVariant1) -> AcceptedInput = { error("No callback") },
    ) {
        renderConversation(
            send = send,
            invalidations = invalidations,
            history = history,
            dark = dark,
        ) {
            ConnectorConversationCard(block, "assistant-message", Modifier)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
internal class ConnectorConversationCardTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()

    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val connectAction = hasText("Connect account") and hasClickAction()

    @Test
    fun builtinConnectContinuesAfterTheNativePanelVerifiesTheAccount() {
        compose.withConnectorApi(includeGrantExamples = true) { fixture ->
            val sent = renderBuiltinConnect(CONNECTOR_MANUAL_EXAMPLE)
            openManualConnectSheet(sent)
            node(connectAction and hasAnyAncestor(hasTestTag("connector-sheet"))).performClick()
            waitText("Follow-up sent")

            assertEquals(1, fixture.manualRequests.get())
            assertEquals(threadId, sent.single().threadId)
            assertEquals("Continue with the account", sent.single().prompt)
        }
    }

    @Test
    fun builtinConnectReusesTheHealthyDefaultWithoutOpeningAuthorization() {
        compose.withConnectorApi { fixture ->
            val sent = renderBuiltinConnect(CONNECTOR_CALENDAR)
            val continueButton = hasText("Continue") and hasClickAction()
            waitNode(continueButton)
            text("工作日历").assertIsDisplayed()
            assertEquals(0, sent.size)
            node(continueButton).performClick()
            waitText("Follow-up sent")

            node(hasTestTag("connector-sheet")).assertDoesNotExist()
            assertEquals(threadId, sent.single().threadId)
            assertEquals(
                List(2) { "/api/connector-accounts/connections" to CONNECTOR_CALENDAR },
                fixture.chatConnectorReads.toList(),
            )
        }
    }

    @Test
    fun builtinContinueFailedFollowupRetriesSameId() {
        compose.withConnectorApi {
            val sent = renderBuiltinConnect(CONNECTOR_CALENDAR, failFirstSend = true)
            val continueButton = hasText("Continue") and hasClickAction()
            waitNode(continueButton)
            text("工作日历").assertIsDisplayed()

            node(continueButton).performClick()
            waitText("Couldn’t send the follow-up.")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            text("Couldn’t send the follow-up.", useUnmergedTree = true)
                .assertIsDisplayed()
                .assertTextColor(colors.error)
            assertEquals(1, sent.size)
            node(continueButton).assertIsEnabled().performClick()
            waitText("Follow-up sent")

            assertEquals(2, sent.size)
            assertEquals(sent.first().clientEventId, sent.last().clientEventId)
        }
    }

    @Test
    fun builtinConnectOpensReconnectForTheExistingDefaultWhenItNeedsAttention() {
        compose.withConnectorApi {
            val sent = renderBuiltinConnect("slack")
            val reauthorize = hasText("Reauthorize") and hasClickAction()
            waitNode(reauthorize)
            node(reauthorize).performClick()
            val accountInSheet = hasText("示例团队") and hasAnyAncestor(hasTestTag("connector-sheet"))
            waitNode(accountInSheet)
            node(accountInSheet).assertIsDisplayed()
            assertEquals(0, sent.size)
        }
    }

    @Test
    fun unresolvedTranscriptAuthorizationKeepsItsPanelAndVerifyAction() {
        compose.withConnectorApi(includeGrantExamples = true) { fixture ->
            val sent = renderBuiltinConnect(CONNECTOR_MANUAL_EXAMPLE)
            openManualConnectSheet()
            fixture.accountRetryAfterSeconds = 30
            fixture.failAccountReads = true
            node(connectAction and hasAnyAncestor(hasTestTag("connector-sheet"))).performClick()

            val verify = hasText("Check authorization") and hasClickAction()
            waitNode(verify)
            text("Cancel").assertIsNotEnabled()
            node(hasTestTag("connector-sheet")).assertIsDisplayed()
            assertTrue(sent.isEmpty())
            fixture.failAccountReads = false
            node(verify).performClick()
            waitText("Follow-up sent")
            assertEquals(1, fixture.manualRequests.get())
            assertEquals("Continue with the account", sent.single().prompt)
        }
    }

    @Test
    fun satisfiedConnectWithoutPromptRefreshesForItsSlugResyncAndForeground() {
        compose.withConnectorApi { fixture ->
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val block =
                ConversationActionBlock.Connector(
                    "/connectors/$CONNECTOR_CALENDAR/connect?threadId=$threadId",
                    ConnectorConversationRequest(
                        threadId,
                        null,
                        ConnectorConversationAction.Authorize(CONNECTOR_CALENDAR, null),
                    ),
                )
            renderCard(block, invalidations = changes)
            waitText("Connected")
            text("Connected")
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            text("Continue").assertDoesNotExist()
            fixture.setAccountName(CONNECTOR_CALENDAR_PRIMARY, "Renamed calendar")
            emitChange(changes, ChatChanges(connectorSlugs = setOf("slack")))
            emitChange(changes, ChatChanges(connectorSlugs = setOf(CONNECTOR_CALENDAR)))
            waitText("Renamed calendar")

            fixture.setAccountName(CONNECTOR_CALENDAR_PRIMARY, "Resynced calendar")
            emitChange(changes, ChatChanges(resync = true))
            waitText("Resynced calendar")

            fixture.setAccountName(CONNECTOR_CALENDAR_PRIMARY, "Foreground calendar")
            compose.reenterForeground()
            waitText("Foreground calendar")
            text("Continue").assertDoesNotExist()
            assertEquals(
                4,
                fixture.chatConnectorReads.count {
                    it.first == "/api/connector-accounts/connections"
                },
            )
        }
    }

    @Test
    fun approvingMemberAccessSendsSwitchFollowup() {
        compose.withConnectorApi { fixture ->
            val sent = CopyOnWriteArrayList<SendRequestVariant1>()
            val requestId = "30000000-0000-4000-8000-000000000001"
            val account = CONNECTOR_CALENDAR_PRIMARY
            runBlocking {
                fixture.service.setAccountPolicy(
                    CONNECTOR_CALENDAR,
                    account,
                    ConnectorAccountPolicyChoice.Deny,
                )
            }
            renderCard(memberApprovalBlock(requestId)) { request ->
                sent += request
                AcceptedInput(checkNotNull(request.threadId))
            }
            val allow = hasText("Allow") and hasClickAction()
            waitNode(allow)
            text("Allow for 1 hour").assertDoesNotExist()
            node(allow).performClick()
            waitText("Follow-up sent")

            assertEquals(listOf(account), fixture.memberApprovals.toList())
            assertEquals(requestId, sent.single().clientEventId)
            assertTrue(
                sent
                    .single()
                    .prompt
                    .orEmpty()
                    .contains("switch builtin:$CONNECTOR_CALENDAR --connection-id $account"),
            )
        }
    }

    @Test
    fun conflictingMemberLinkLeavesReceiptWithOriginalConnectCard() {
        compose.withConnectorApi { fixture ->
            val context = ConversationActionContext(threadId)
            val connect =
                classifyConversationActionUrl(
                    "/connectors/$CONNECTOR_CALENDAR/connect?threadId=$threadId&callbackPrompt=Connect",
                    context,
                )
                    as ConversationActionBlock.Connector
            val id = connectorConversationId(connect, "first")
            val member =
                classifyConversationActionUrl(
                    "/connectors/accounts/$CONNECTOR_CALENDAR_PRIMARY/member-approval" +
                        "?kind=builtin&connectorSlug=$CONNECTOR_CALENDAR&requestId=$id" +
                        "&threadId=$threadId&callbackPrompt=Approve",
                    context,
                )
                    as ConversationActionBlock.Connector
            assertEquals(id, connectorConversationId(member, "second"))

            val showMember = mutableStateOf(false)
            val chat = testConfirmedChat(threadId, title = "Calendar")
            val history = MutableStateFlow(ConversationUiState(thread = chat))
            renderConversation(
                send = { error("Reading a receipt must not send another follow-up") },
                history = history,
            ) {
                Column {
                    ConnectorConversationCard(connect, "first", Modifier)
                    if (showMember.value) ConnectorConversationCard(member, "second", Modifier)
                }
            }
            waitNode(hasText("Continue") and hasClickAction())
            compose.runOnIdle { showMember.value = true }
            waitText("Action unavailable", 5_000)
            compose.runOnIdle {
                history.value =
                    ConversationUiState(thread = chat, transcript = memberApprovalTranscript(id))
            }
            waitText("Follow-up sent", 5_000)
            text("Follow-up sent").assertIsDisplayed()
            text("Action unavailable").assertIsDisplayed()
            assertTrue(fixture.memberApprovals.isEmpty())
        }
    }

    @Test
    fun visibleMemberCardRefreshesPolicyAndSettlesFromTheSameChatReceipt() {
        compose.withConnectorApi { fixture ->
            val requestId = "30000000-0000-4000-8000-000000000001"
            val account = CONNECTOR_CALENDAR_PRIMARY
            fixture.expiredExactAccountId = account
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val chat = testConfirmedChat(threadId, title = "Calendar")
            val history = MutableStateFlow(ConversationUiState(thread = chat))
            renderCard(
                memberApprovalBlock(requestId),
                invalidations = changes,
                history = history,
                send = { error("Refresh must not send another continuation") },
            )

            val allow = hasText("Allow") and hasClickAction()
            val scope = "This approval applies to the account across your chats in this workspace."
            waitNode(hasText("Continue") and hasClickAction(), 5_000)
            listOf(
                    "Google Calendar",
                    "工作日历",
                    "calendar@example.com",
                    "Reauthorization required",
                )
                .forEach { text(it).assertIsDisplayed() }
            text(scope).assertDoesNotExist()
            runBlocking {
                fixture.service.setAccountPolicy(
                    CONNECTOR_CALENDAR,
                    account,
                    ConnectorAccountPolicyChoice.Deny,
                )
            }
            emitChange(changes, ChatChanges(connectorSlugs = setOf(CONNECTOR_CALENDAR)))
            waitNode(allow, 5_000)
            text(scope).assertIsDisplayed()

            val titleBounds = text("Approve connector account").getUnclippedBoundsInRoot()
            val nameBounds = text("Google Calendar").getUnclippedBoundsInRoot()
            assertTrue(
                "Builtin MemberApproval should reserve a 24dp ConnectorMark plus 8dp gap",
                abs((nameBounds.left - titleBounds.left - 32.dp).value) <= 1f,
            )
            assertTrue(
                "Builtin MemberApproval branding row should include 4dp top padding",
                nameBounds.top >= titleBounds.bottom + 4.dp,
            )

            fixture.rejectPolicyReadStatus = 400
            emitChange(changes, ChatChanges(connectorSlugs = setOf(CONNECTOR_CALENDAR)))
            waitText("Couldn’t check this request.", 5_000)
            node(allow).assertIsDisplayed().assertIsNotEnabled()

            fixture.rejectPolicyReadStatus = null
            emitChange(changes, ChatChanges(connectorSlugs = setOf(CONNECTOR_CALENDAR)))
            waitNode(allow and isEnabled(), 5_000)

            val transcript = memberApprovalTranscript(requestId)
            compose.runOnIdle {
                history.value =
                    ConversationUiState(thread = chat.copy(id = account), transcript = transcript)
            }
            node(allow).assertIsDisplayed()
            compose.runOnIdle {
                history.value =
                    ConversationUiState(
                        thread = chat,
                        transcript = memberApprovalTranscript(requestId, HistoryRole.Assistant),
                    )
            }
            node(allow).assertIsDisplayed()
            compose.runOnIdle {
                history.value = ConversationUiState(thread = chat, transcript = transcript)
            }
            waitText("Follow-up sent", 5_000)
            node(allow).assertDoesNotExist()
            text(scope).assertDoesNotExist()
            assertEquals(emptyList<String>(), fixture.memberApprovals.toList())
        }
    }

    @Test
    fun revokedPermissionUpdatesOpenReviewAndDurationMenuSupportsKeyboardNavigation() =
        compose.withKeyboardInput {
            val apiFixture = PermissionApi()
            apiFixture.setGrant("github", "repo:read")
            apiFixture.setGrant("slack", "messages:read")
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val sent = CopyOnWriteArrayList<SendRequestVariant1>()
            compose.withConnectorServer(apiFixture) {
                renderCard(
                    batchRequest(),
                    invalidations = changes,
                ) { request ->
                    sent += request
                    AcceptedInput(checkNotNull(request.threadId))
                }
                waitText("Review")
                text("Review").performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
                text("Continue").assertIsDisplayed()
                apiFixture.setGrant("github", null)
                emitChange(changes, ChatChanges(connectorPermissions = true))

                val allow = hasText("Allow") and hasClickAction()
                waitNode(allow)
                assertEquals(emptyList<String>(), apiFixture.writes.toList())
                assertEquals(0, sent.size)
                val duration = text("Access duration")
                duration.performScrollTo().assertIsDisplayed().assertTextContains("24 hours")
                duration.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                duration.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                val menu = hasAnyAncestor(hasTestTag("workspace_popup"))
                val day = node(hasText("24 hours") and menu)
                day.assertIsFocused().assertIsSelected().performKeyInput {
                    pressKey(Key.DirectionDown)
                }
                val week = node(hasText("7 days") and menu)
                week.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                duration.assertIsFocused().assertTextContains("7 days")

                duration.performKeyInput { pressKey(Key.Enter) }
                week.assertIsFocused().assertIsSelected().performKeyInput { pressKey(Key.Escape) }
                duration.assertIsFocused().assertTextContains("7 days")
                node(allow).performClick()
                waitText("Follow-up sent")

                assertEquals(listOf("github:7d"), apiFixture.writes.toList())
                assertEquals(1, sent.size)
            }
        }

    @Test
    fun pausedReviewKeepsDurationAndRefreshesPermissionsWithoutItsCard() {
        val api = PermissionApi()
        compose.withConnectorServer(api) {
            val visible = mutableStateOf(true)
            val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
            val block = batchRequest()
            renderConversation(
                send = { AcceptedInput(checkNotNull(it.threadId)) },
                lifecycleOwner = lifecycle,
            ) {
                if (visible.value) ConnectorConversationCard(block, "assistant-message", Modifier)
            }
            waitNode(hasText("Review") and isEnabled())
            text("Review").performClick()
            val duration = text("Access duration")
            selectDuration("7 days")
            compose.runOnIdle { visible.value = false }
            text("Review").assertDoesNotExist()

            compose.runOnIdle { lifecycle.currentState = Lifecycle.State.STARTED }
            duration.assertTextContains("7 days")
            api.setGrant("slack", "messages:read")
            compose.runOnIdle { lifecycle.currentState = Lifecycle.State.RESUMED }

            waitText("Currently allowed")
            duration.assertTextContains("7 days")
            assertTrue(api.writes.isEmpty())
            text("Allow").performClick()
            compose.runOnIdle { visible.value = true }
            waitText("Follow-up sent")
            assertEquals(listOf("github:7d"), api.writes.toList())
        }
    }

    @Test
    fun batchResubmissionKeepsPriorGrantsAndFailedFollowupOnlyResendsTheMessage() {
        val apiFixture = PermissionApi(failFirstSlackWrite = true)
        val sent = CopyOnWriteArrayList<String>()
        compose.withConnectorServer(apiFixture) {
            val block = batchRequest()
            renderCard(block) { request ->
                sent += checkNotNull(request.clientEventId)
                if (sent.size == 1) throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
                AcceptedInput(checkNotNull(request.threadId))
            }
            waitText("Review")
            text("Review").performClick()
            text("GitHub").assertIsDisplayed()
            text("Slack").assertIsDisplayed()
            val duration = text("Access duration")
            duration.assertIsDisplayed().assertTextContains("24 hours")
            assertEquals(emptyList<String>(), apiFixture.writes.toList())

            text("Allow").performClick()
            waitText("Couldn’t save the request.")
            duration.assertIsNotEnabled().assertTextContains("24 hours")
            assertEquals(listOf("github:24h", "slack:24h"), apiFixture.writes.toList())
            text("Allow").performClick()
            waitText("Couldn’t send the follow-up.")
            node(hasText("Continue") and hasClickAction()).assertIsEnabled().performClick()
            waitText("Follow-up sent")
            assertEquals(
                listOf("github:24h", "slack:24h", "slack:24h"),
                apiFixture.writes.toList(),
            )

            val eventId = connectorConversationId(block, "assistant-message")
            assertEquals(listOf(eventId, eventId), sent.toList())
        }
    }

    @Test
    fun rejectingTheFirstPermissionWriteKeepsDurationEditableAfterReopeningTheReview() {
        val apiFixture = PermissionApi(rejectFirstWrite = true)
        compose.withConnectorServer(apiFixture) {
            renderCard(batchRequest()) {
                AcceptedInput(checkNotNull(it.threadId))
            }
            val review = text("Review")
            waitText("Review", 5_000)
            review.performClick()
            text("Allow").performClick()
            waitText("Couldn’t save the request.", 5_000)
            assertEquals(listOf("github:24h"), apiFixture.writes.toList())
            text("Cancel").performClick()

            review.performClick()
            text("Access duration").assertIsEnabled()
            selectDuration("7 days")
            text("Allow").performClick()
            waitText("Follow-up sent", 5_000)
            assertEquals(listOf("github:24h", "github:7d", "slack:7d"), apiFixture.writes.toList())
        }
    }

    @Test
    fun savedBatchOffersAnEditableReviewAfterRevocation() {
        val api = PermissionApi()
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        val block = batchRequest(prompt = null)
        compose.withConnectorServer(api) {
            renderCard(block, invalidations = changes)
            val review = hasText("Review") and hasClickAction() and isEnabled()
            waitNode(review, 5_000)
            node(review).performClick()
            text("Allow").performClick()
            waitText("Request saved", 5_000)

            api.setGrant("slack", null)
            emitChange(changes, ChatChanges(connectorSlugs = setOf("slack")))
            waitNode(review, 5_000)
            node(review).performClick()
            text("Currently allowed").assertIsDisplayed()
            text("Access duration").assertIsEnabled()
            selectDuration("7 days")
            assertEquals(listOf("github:24h", "slack:24h"), api.writes.toList())
        }
    }

    @Test
    fun aNewDecisionAllowsChoosingAnotherDurationAfterPartialSaveRecovery() {
        val api = PermissionApi(failFirstSlackWrite = true)
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        compose.withConnectorServer(api) {
            renderCard(
                batchRequest(prompt = null),
                invalidations = changes,
            )
            waitNode(hasText("Review") and isEnabled(), 5_000)
            text("Review").performClick()
            text("Allow").performClick()
            waitText("Couldn’t save the request.", 5_000)
            text("Access duration").assertIsNotEnabled()

            api.setGrant("slack", "messages:read")
            emitChange(changes, ChatChanges(connectorPermissions = true))
            waitText("Already allowed", 5_000)
            text("Access duration").assertDoesNotExist()

            api.setGrant("github", null)
            emitChange(changes, ChatChanges(connectorPermissions = true))
            waitNode(hasText("Allow") and isEnabled(), 5_000)
            text("Access duration").assertIsEnabled()
            selectDuration("7 days")
            assertEquals(listOf("github:24h", "slack:24h"), api.writes.toList())
            text("Allow").performClick()
            waitText("Request saved", 5_000)
            assertEquals(listOf("github:24h", "slack:24h", "github:7d"), api.writes.toList())
        }
    }

    @Test
    fun permissionReviewWithoutPromptShowsExpiryAndUpdatesInPlaceOnPolicyChange() {
        val apiFixture = PermissionApi()
        apiFixture.setGrant("github", "repo:read")
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        val block = singlePermissionBlock(prompt = null)
        compose.withConnectorServer(apiFixture) {
            val visible = mutableStateOf(true)
            renderConversation(
                send = { error("No callback") },
                invalidations = changes,
            ) {
                if (visible.value) ConnectorConversationCard(block, "assistant-message", Modifier)
            }
            waitText("Already allowed")
            text("Review").performClick()
            text("Access expires", substring = true).assertIsDisplayed()
            text("Continue").assertDoesNotExist()
            text("Close").assertIsDisplayed()

            compose.runOnIdle { visible.value = false }
            text("Review").assertDoesNotExist()
            apiFixture.setGrant("github", null)
            emitChange(changes, ChatChanges(connectorPermissions = true))
            waitNode(hasText("Allow") and hasClickAction())
            text("Access expires", substring = true).assertDoesNotExist()
            text("Access duration").assertIsDisplayed()

            compose.runOnIdle { visible.value = true }
            apiFixture.missingGrantTarget = "github"
            emitChange(changes, ChatChanges(connectorSlugs = setOf("github")))
            waitText("Action unavailable", 5_000)
            text("Access duration").assertDoesNotExist()
            assertTrue(apiFixture.writes.isEmpty())
        }
    }

    @Test
    fun permissionReviewShowsAlreadySatisfiedStatusAndPreservesChosenDurationAcrossRecomposition() {
        val apiFixture = PermissionApi()
        apiFixture.setGrant("github", "repo:read")
        val batch = batchRequest()
        val satisfiedBlock = singlePermissionBlock(prompt = null)
        compose.withConnectorServer(apiFixture) {
            val showSatisfied = mutableStateOf(true)
            val showPending = mutableStateOf(false)
            val recomposeTick = mutableStateOf(0)
            renderConversation(
                send = { AcceptedInput(checkNotNull(it.threadId)) },
            ) {
                recomposeTick.value
                if (showSatisfied.value) {
                    ConnectorConversationCard(satisfiedBlock, "assistant-message", Modifier)
                }
                if (showPending.value) {
                    ConnectorConversationCard(batch, "assistant-message-2", Modifier)
                }
            }
            waitText("Already allowed")
            val polite =
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
            text("Already allowed").assert(polite)
            text("Review").performClick()
            // Hide the underlying card so "Already allowed" must come from the review sheet itself.
            compose.runOnIdle { showSatisfied.value = false }
            text("Review").assertDoesNotExist()
            text("Already allowed").assertIsDisplayed().assert(polite)
            text("Close").performClick()

            apiFixture.setGrant("github", null)
            compose.runOnIdle { showPending.value = true }
            waitNode(hasText("Review") and isEnabled())
            text("Review").performClick()
            selectDuration("7 days")
            text("Access duration").assertTextContains("7 days")

            // Hide card and force recomposition; store-backed chosenDuration remains "7 days".
            compose.runOnIdle {
                showPending.value = false
                recomposeTick.value++
            }
            compose.waitForIdle()
            text("Access duration").assertTextContains("7 days")
        }
    }

    @Test
    fun openPermissionReviewStaysOpenOnTransientReadFailureAndRecovers() {
        val apiFixture = PermissionApi()
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        val singleBlock = singlePermissionBlock()
        compose.withConnectorServer(apiFixture) {
            renderCard(singleBlock, invalidations = changes) {
                AcceptedInput(checkNotNull(it.threadId))
            }
            waitNode(hasText("Review") and isEnabled())
            text("Review").performClick()
            selectDuration("7 days")
            text("Access duration").assertTextContains("7 days")

            // Transient read failure keeps the review sheet open, disables controls, and preserves
            // the chosen duration with a non-error status note.
            apiFixture.failReads = true
            emitChange(changes, ChatChanges(connectorPermissions = true))
            val inSheet = hasAnyAncestor(isDialog())
            waitNode(hasText("Couldn’t check this request.") and inSheet)
            node(hasText("Review connector permissions") and inSheet).assertIsDisplayed()
            node(hasText("Couldn’t check this request.") and inSheet, useUnmergedTree = true)
                .assertIsDisplayed()
                .assertTextColor(
                    resolvePalette(OkouColorPalette.DEFAULT, dark = false).onSurfaceVariant,
                )
            text("Allow").assertIsNotEnabled()
            node(hasText("Review") and hasAnyAncestor(hasTestTag("connector-conversation-card")))
                .assertIsDisplayed()
                .assertIsNotEnabled()
            text("Access duration").assertIsNotEnabled().assertTextContains("7 days")

            // Recovery re-enables confirmation and applies the preserved 7-day duration.
            apiFixture.failReads = false
            emitChange(changes, ChatChanges(connectorPermissions = true))
            waitNode(hasText("Allow") and isEnabled())
            text("Access duration").assertIsEnabled().assertTextContains("7 days")
            text("Allow").performClick()
            waitText("Follow-up sent")
            assertEquals(listOf("github:7d"), apiFixture.writes)
        }
    }

    @Test
    fun dismissingPermissionReviewClearsChosenDuration() {
        val apiFixture = PermissionApi()
        val items =
            """[{"connectorSlug":"github","permission":"repo:read"},{"connectorSlug":"slack","permission":"messages:read"}]"""
        val link =
            "/connectors/permissions/batch?items=${java.net.URLEncoder.encode(items, "UTF-8")}&action=allow" +
                "&orgId=org_1&userId=user_1&expiresIn=24h&threadId=$threadId&callbackPrompt=Check+access"
        val sent = CopyOnWriteArrayList<SendRequestVariant1>()
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        var cardsRef: ConversationActionCards? = null
        compose.withConnectorServer(apiFixture) {
            renderConversation(
                send = {
                    sent += it
                    AcceptedInput(checkNotNull(it.threadId))
                },
                invalidations = changes,
            ) {
                cardsRef = LocalConversationActionCards.current
                HistoryMarkdown(
                    source = "[Review access]($link)",
                    style = MaterialTheme.typography.bodyLarge,
                    artifacts = null,
                    messageId = "assistant-message",
                    artifactTurnKey = "assistant-message",
                    actionContext =
                        ConversationActionContext(threadId, orgId = "org_1", userId = "user_1"),
                )
            }
            waitNode(hasText("Review") and isEnabled())

            // Cancelling the review sheet resets an unconfirmed duration choice.
            text("Review").performClick()
            text("Access duration").assertTextContains("24 hours")
            selectDuration("7 days")
            text("Access duration").assertTextContains("7 days")
            text("Cancel").performClick()
            text("Access duration").assertDoesNotExist()

            text("Review").performClick()
            text("Access duration").assertTextContains("24 hours")
            selectDuration("Always")
            text("Access duration").assertTextContains("Always")

            // Dismissing overlays on navigation/chat switch also resets chosenDuration.
            compose.runOnIdle { checkNotNull(cardsRef).dismissOverlays() }
            text("Access duration").assertDoesNotExist()

            text("Review").performClick()
            text("Access duration").assertTextContains("24 hours")
            assertTrue(apiFixture.writes.isEmpty())
            assertTrue(sent.isEmpty())
            text("Allow").performClick()
            waitText("Follow-up sent", 5_000)
            text("Access duration").assertDoesNotExist()
            emitChange(changes, ChatChanges(resync = true))
            text("Follow-up sent").assertIsDisplayed()
            text("Review").assertDoesNotExist()
            assertEquals(listOf("github:24h", "slack:24h"), apiFixture.writes.toList())
            assertEquals(threadId, sent.single().threadId)
            assertEquals("Check access", sent.single().prompt)
        }
    }

    private fun waitNode(matcher: SemanticsMatcher, timeoutMs: Long = 10_000) =
        waitAny(matcher, timeoutMs)

    private fun waitText(label: String, timeoutMs: Long = 10_000) =
        waitNode(hasText(label), timeoutMs)

    private fun emitChange(changes: MutableSharedFlow<ChatChanges>, change: ChatChanges) {
        compose.runOnIdle { check(changes.tryEmit(change)) }
    }

    private fun selectDuration(label: String) {
        text("Access duration").performClick()
        text(label).performClick()
    }

    private fun openManualConnectSheet(sent: List<SendRequestVariant1>? = null) {
        waitNode(connectAction)
        node(connectAction).performClick()
        val input =
            hasTestTag("connector-input") and
                hasContentDescription("Workspace") and
                hasSetTextAction()
        waitNode(input)
        sent?.let { assertEquals(0, it.size) }
        node(input).performTextReplacement("Example workspace")
    }

    private fun batchRequest(prompt: String? = "Continue after the review") =
        ConversationActionBlock.Connector(
            "/connectors/permissions/batch",
            ConnectorConversationRequest(
                threadId,
                prompt,
                ConnectorConversationAction.Permissions(
                    listOf(
                        Permission("github", "repo:read"),
                        Permission("slack", "messages:read"),
                    ),
                    allow = true,
                    duration = PermissionDuration.Day,
                    batch = true,
                ),
            ),
        )

    private fun singlePermissionBlock(
        prompt: String? = "Continue after the review",
    ): ConversationActionBlock.Connector {
        val batch = batchRequest(prompt)
        val permission = batch.request.action as ConnectorConversationAction.Permissions
        return batch.copy(
            request =
                batch.request.copy(
                    action =
                        permission.copy(items = listOf(permission.items.first()), batch = false),
                ),
        )
    }

    private fun memberApprovalTranscript(
        requestId: String,
        role: HistoryRole = HistoryRole.User,
    ): HistoryTranscript =
        projectEvents(
            if (role == HistoryRole.Assistant) {
                HistoryEvent.decode(
                    historyEventWire(requestId, 1, threadId, type = "output.message"),
                )
            } else {
                promptInputHistoryEvent(requestId, threadId, "Calendar")
            },
            threadId = threadId,
        )

    private fun memberApprovalBlock(requestId: String) =
        ConversationActionBlock.Connector(
            "/connectors/accounts/$CONNECTOR_CALENDAR_PRIMARY/member-approval",
            ConnectorConversationRequest(
                threadId,
                "Read the calendar",
                ConnectorConversationAction.MemberApproval(
                    CONNECTOR_CALENDAR,
                    custom = false,
                    CONNECTOR_CALENDAR_PRIMARY,
                    requestId,
                ),
            ),
        )

    private fun ConnectorConversationFixture.renderBuiltinConnect(
        slug: String,
        failFirstSend: Boolean = false,
    ): List<SendRequestVariant1> {
        val sent = CopyOnWriteArrayList<SendRequestVariant1>()
        val link =
            "/connectors/$slug/connect?threadId=$threadId&callbackPrompt=Continue%20with%20the%20account"
        renderConversation(
            send = { request ->
                sent += request
                if (failFirstSend && sent.size == 1) {
                    throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
                }
                AcceptedInput(checkNotNull(request.threadId))
            },
        ) {
            HistoryMarkdown(
                source = "[Connect]($link)",
                style = MaterialTheme.typography.bodyLarge,
                artifacts = null,
                messageId = "assistant-message",
                artifactTurnKey = "assistant-message",
                actionContext = ConversationActionContext(threadId),
            )
        }
        return sent
    }

    private inner class PermissionApi(
        private val failFirstSlackWrite: Boolean = false,
        private val rejectFirstWrite: Boolean = false,
    ) : Dispatcher() {
        val writes = CopyOnWriteArrayList<String>()
        @Volatile var missingGrantTarget: String? = null
        @Volatile var failReads: Boolean = false
        private val grants = ConcurrentHashMap<String, String>()
        private val slackWrites = AtomicInteger()

        fun setGrant(slug: String, permission: String?) {
            if (permission == null) grants.remove(slug) else grants[slug] = permission
        }

        override fun dispatch(request: RecordedRequest): MockResponse {
            val url = checkNotNull(request.requestUrl)
            return when {
                url.encodedPath.startsWith("/api/connector-catalog/") &&
                    url.encodedPath.endsWith("/permissions") -> {
                    if (failReads) return MockResponse().setResponseCode(503)
                    val slug = url.pathSegments[2]
                    val label = if (slug == "github") "GitHub" else "Slack"
                    val permission = if (slug == "github") "repo:read" else "messages:read"
                    jsonResponse(
                        """{"permissions":{"connectorSlug":"$slug","label":"$label","icon":{"url":"https://example.test/icon.png","invertInDarkMode":false},"permissionCount":1,"permissions":[{"name":"$permission"}],"categories":null,"defaultPolicy":{"permissionDefault":"ask","unknownPolicy":"ask"}}}""",
                    )
                }
                url.encodedPath == "/api/connector-permissions" && request.method == "GET" ->
                    rules(checkNotNull(url.queryParameter("connectorSlug")))
                url.encodedPath == "/api/connector-permissions" && request.method == "PUT" -> {
                    val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    assertEquals("patch", body.getValue("mode").jsonPrimitive.content)
                    val slug =
                        body
                            .getValue("target")
                            .jsonObject
                            .getValue("connectorSlug")
                            .jsonPrimitive
                            .content
                    val grant = body.getValue("grants").jsonArray.single().jsonObject
                    val duration = grant.getValue("expiresIn").jsonPrimitive.content
                    writes += "$slug:$duration"
                    if (rejectFirstWrite && writes.size == 1)
                        return MockResponse().setResponseCode(400)
                    if (
                        slug == "slack" && failFirstSlackWrite && slackWrites.getAndIncrement() == 0
                    )
                        return MockResponse().setResponseCode(503)
                    grants[slug] = grant.getValue("permission").jsonPrimitive.content
                    rules(slug)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        private fun rules(slug: String): MockResponse {
            if (failReads) return MockResponse().setResponseCode(503)
            if (slug == missingGrantTarget) return MockResponse().setResponseCode(404)
            val permission = grants[slug]
            val values =
                if (permission == null) "[]"
                else
                    """[{"permission":"$permission","action":"allow","expiresAt":"2099-01-01T00:00:00Z"}]"""
            return jsonResponse(
                """{"target":{"kind":"builtin","connectorSlug":"$slug"},"grants":$values}""",
            )
        }
    }
}
