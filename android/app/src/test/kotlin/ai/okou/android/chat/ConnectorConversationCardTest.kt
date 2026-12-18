package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.CONNECTOR_MANUAL_EXAMPLE
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.connectors.ConnectorAccountPolicyChoice
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.connectors.PermissionDuration
import ai.okou.android.historyEventWire
import ai.okou.android.resolvePalette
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
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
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
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.platform.app.InstrumentationRegistry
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
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ConnectorConversationCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val connectAction = hasText("Connect account") and hasClickAction()

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun builtinConnectContinuesAfterTheNativePanelVerifiesTheAccount() {
        ConnectorApiFixture(includeGrantExamples = true).use { fixture ->
            val sent = renderBuiltinConnect(fixture, CONNECTOR_MANUAL_EXAMPLE)
            openManualConnectSheet(sent)
            compose
                .onNode(connectAction and hasAnyAncestor(hasTestTag("connector-sheet")))
                .performClick()
            waitText("Follow-up sent")

            assertEquals(1, fixture.manualRequests.get())
            assertEquals(threadId, sent.single().threadId)
            assertEquals("Continue with the account", sent.single().prompt)
        }
    }

    @Test
    fun builtinConnectReusesTheHealthyDefaultWithoutOpeningAuthorization() {
        ConnectorApiFixture().use { fixture ->
            val sent = renderBuiltinConnect(fixture, CONNECTOR_CALENDAR)
            val continueButton = hasText("Continue") and hasClickAction()
            waitNode(continueButton)
            compose.onNodeWithText("工作日历").assertIsDisplayed()
            assertEquals(0, sent.size)
            compose.onNode(continueButton).performClick()
            waitText("Follow-up sent")

            compose.onNode(hasTestTag("connector-sheet")).assertDoesNotExist()
            assertEquals(threadId, sent.single().threadId)
            assertEquals(
                listOf("/api/connector-accounts/connections" to CONNECTOR_CALENDAR),
                fixture.chatConnectorReads.toList(),
            )
        }
    }

    @Test
    fun builtinContinueFailedFollowupRetriesSameId() {
        ConnectorApiFixture().use { fixture ->
            val sent = renderBuiltinConnect(fixture, CONNECTOR_CALENDAR, failFirstSend = true)
            val continueButton = hasText("Continue") and hasClickAction()
            waitNode(continueButton)
            compose.onNodeWithText("工作日历").assertIsDisplayed()

            compose.onNode(continueButton).performClick()
            waitText("Couldn’t send the follow-up.")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose
                .onNodeWithText("Couldn’t send the follow-up.", useUnmergedTree = true)
                .assertIsDisplayed()
                .assertTextColor(colors.error)
            assertEquals(1, sent.size)
            compose.onNode(continueButton).assertIsEnabled().performClick()
            waitText("Follow-up sent")

            assertEquals(2, sent.size)
            assertEquals(sent.first().clientEventId, sent.last().clientEventId)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun builtinConnectOpensReconnectForTheExistingDefaultWhenItNeedsAttention() {
        ConnectorApiFixture().use { fixture ->
            val sent = renderBuiltinConnect(fixture, "slack")
            val reauthorize = hasText("Reauthorize") and hasClickAction()
            waitNode(reauthorize)
            compose.onNode(reauthorize).performClick()
            val accountInSheet = hasText("示例团队") and hasAnyAncestor(hasTestTag("connector-sheet"))
            waitNode(accountInSheet)
            compose.onNode(accountInSheet).assertIsDisplayed()
            assertEquals(0, sent.size)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun unresolvedTranscriptAuthorizationKeepsItsPanelAndVerifyAction() {
        ConnectorApiFixture(includeGrantExamples = true).use { fixture ->
            val sent = renderBuiltinConnect(fixture, CONNECTOR_MANUAL_EXAMPLE)
            openManualConnectSheet()
            fixture.accountRetryAfterSeconds = 30
            fixture.failAccountReads = true
            compose
                .onNode(connectAction and hasAnyAncestor(hasTestTag("connector-sheet")))
                .performClick()

            val verify = hasText("Check authorization") and hasClickAction()
            waitNode(verify)
            compose.onNodeWithText("Cancel").assertIsNotEnabled()
            compose.onNode(hasTestTag("connector-sheet")).assertIsDisplayed()
            assertTrue(sent.isEmpty())
            fixture.failAccountReads = false
            compose.onNode(verify).performClick()
            waitText("Follow-up sent")
            assertEquals(1, fixture.manualRequests.get())
            assertEquals("Continue with the account", sent.single().prompt)
        }
    }

    @Test
    fun satisfiedConnectWithoutPromptRefreshesForItsSlugResyncAndForeground() {
        ConnectorApiFixture().use { fixture ->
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
            renderActionCard(fixture.service, block, invalidations = changes)
            waitText("Connected")
            compose
                .onNodeWithText("Connected")
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            compose.onNodeWithText("Continue").assertDoesNotExist()
            fixture.setAccountName(CONNECTOR_CALENDAR_PRIMARY, "Renamed calendar")
            emitChange(changes, ChatChanges(connectorSlugs = setOf("slack")))
            emitChange(changes, ChatChanges(connectorSlugs = setOf(CONNECTOR_CALENDAR)))
            waitText("Renamed calendar")

            fixture.setAccountName(CONNECTOR_CALENDAR_PRIMARY, "Resynced calendar")
            emitChange(changes, ChatChanges(resync = true))
            waitText("Resynced calendar")

            fixture.setAccountName(CONNECTOR_CALENDAR_PRIMARY, "Foreground calendar")
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            waitText("Foreground calendar")
            compose.onNodeWithText("Continue").assertDoesNotExist()
            assertEquals(
                4,
                fixture.chatConnectorReads.count {
                    it.first == "/api/connector-accounts/connections"
                },
            )
        }
    }

    @Test
    fun unhealthyBuiltinAuthorizationShowsDistinctEmailAndReauthorizationRequired() {
        ConnectorApiFixture().use { fixture ->
            fixture.expiredExactAccountId = CONNECTOR_CALENDAR_PRIMARY
            val block =
                ConversationActionBlock.Connector(
                    "/connectors/$CONNECTOR_CALENDAR/reconnect/$CONNECTOR_CALENDAR_PRIMARY?threadId=$threadId",
                    ConnectorConversationRequest(
                        threadId,
                        null,
                        ConnectorConversationAction.Authorize(
                            CONNECTOR_CALENDAR,
                            CONNECTOR_CALENDAR_PRIMARY,
                        ),
                    ),
                )
            renderActionCard(fixture.service, block)
            waitText("Reauthorization required")
            compose.onNodeWithText("工作日历").assertIsDisplayed()
            compose.onNodeWithText("calendar@example.com").assertIsDisplayed()
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose
                .onNodeWithText("Reauthorization required")
                .assertIsDisplayed()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
                .assertTextColor(colors.error)
        }
    }

    @Test
    fun reuseAccountRefreshShowsCheckingRequestWithoutStackingConnected() {
        ConnectorApiFixture().use { fixture ->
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
            renderActionCard(fixture.service, block, invalidations = changes)
            waitText("Connected")
            val gate = java.util.concurrent.CountDownLatch(1)
            fixture.accountsReplyGate = gate
            try {
                emitChange(changes, ChatChanges(connectorSlugs = setOf(CONNECTOR_CALENDAR)))
                waitText("Checking request…")
                compose.onNodeWithText("Connected").assertDoesNotExist()
                gate.countDown()
                waitText("Connected")
                compose.onNodeWithText("Checking request…").assertDoesNotExist()
            } finally {
                gate.countDown()
            }
        }
    }

    @Test
    fun customConnectAndReconnectShowTheirOwnHandoffTitles() {
        val connectorId = "44444444-4444-4444-8444-444444444444"
        val connectionId = "33333333-3333-4333-8333-333333333333"
        val links =
            listOf(
                "/connectors/_example/connect?threadId=$threadId",
                "/connectors/custom:$connectorId/reconnect/$connectionId?threadId=$threadId",
            )
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when (checkNotNull(request.requestUrl).encodedPath) {
                        "/api/custom-connectors" ->
                            jsonResponse(
                                """{"connectors":[{"id":"$connectorId","slug":"_example","displayName":"Example CRM","kind":"http","prefixTemplates":["https://api.example.com"],"authMode":"manual","fields":[{"key":"api_token","label":"API Token","kind":"secret","required":true}],"headerInjections":[]}]}""",
                            )
                        "/api/connector-accounts/connections" ->
                            jsonResponse(
                                """{"connections":[],"nextCursor":null,"defaultConnection":null}""",
                            )
                        "/api/connector-accounts/$connectionId" ->
                            jsonResponse(
                                """{"id":"$connectionId","target":{"kind":"custom","customConnectorId":"$connectorId"},"authMethod":"manual","displayName":"CRM Account","isDefault":false,"externalId":null,"externalUsername":null,"externalEmail":null,"oauthScopes":null,"connectionStatus":"reconnect-required","reconnectReason":null,"tokenExpiresAt":null,"createdAt":"2026-12-08T00:00:00Z","updatedAt":"2026-12-08T00:00:00Z","missingRequiredFields":["api_token"],"configuredFieldKeys":[]}""",
                            )
                        else -> MockResponse().setResponseCode(404)
                    }
            }
        withMockService(dispatcher) { service ->
            renderConversation(service, send = { error("No callback") }) {
                Column {
                    for (url in links) {
                        val block =
                            classifyConversationActionUrl(url, ConversationActionContext(threadId))
                                as ConversationActionBlock.Connector
                        ConnectorConversationCard(block, "assistant-message", Modifier)
                    }
                }
            }
            waitNode(connectAction, 5_000)
            waitNode(hasText("Reauthorize") and hasClickAction(), 5_000)
            compose.onNodeWithText("CRM Account").assertIsDisplayed()
        }
    }

    @Test
    fun approvingMemberAccessSendsSwitchFollowup() {
        ConnectorApiFixture().use { fixture ->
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
            renderActionCard(fixture.service, memberApprovalBlock(requestId)) { request ->
                sent += request
                AcceptedInput(checkNotNull(request.threadId))
            }
            val allow = hasText("Allow") and hasClickAction()
            waitNode(allow)
            compose.onNodeWithText("Allow for 1 hour").assertDoesNotExist()
            compose.onNode(allow).performClick()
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
        ConnectorApiFixture().use { fixture ->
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
            val chat = memberApprovalChat()
            val history = MutableStateFlow(ConversationUiState(thread = chat))
            renderConversation(
                fixture.service,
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
            compose.onNodeWithText("Follow-up sent").assertIsDisplayed()
            compose.onNodeWithText("Action unavailable").assertIsDisplayed()
            assertTrue(fixture.memberApprovals.isEmpty())
        }
    }

    @Test
    fun visibleMemberCardRefreshesPolicyAndSettlesFromTheSameChatReceipt() {
        ConnectorApiFixture().use { fixture ->
            val requestId = "30000000-0000-4000-8000-000000000001"
            val account = CONNECTOR_CALENDAR_PRIMARY
            fixture.expiredExactAccountId = account
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val chat = memberApprovalChat()
            val history = MutableStateFlow(ConversationUiState(thread = chat))
            renderActionCard(
                fixture.service,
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
                .forEach { compose.onNodeWithText(it).assertIsDisplayed() }
            compose.onNodeWithText(scope).assertDoesNotExist()
            runBlocking {
                fixture.service.setAccountPolicy(
                    CONNECTOR_CALENDAR,
                    account,
                    ConnectorAccountPolicyChoice.Deny,
                )
            }
            emitChange(changes, ChatChanges(connectorSlugs = setOf(CONNECTOR_CALENDAR)))
            waitNode(allow, 5_000)
            compose.onNodeWithText(scope).assertIsDisplayed()

            val titleBounds =
                compose.onNodeWithText("Approve connector account").getUnclippedBoundsInRoot()
            val nameBounds = compose.onNodeWithText("Google Calendar").getUnclippedBoundsInRoot()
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
            compose.onNode(allow).assertIsDisplayed().assertIsNotEnabled()

            fixture.rejectPolicyReadStatus = null
            emitChange(changes, ChatChanges(connectorSlugs = setOf(CONNECTOR_CALENDAR)))
            waitNode(allow and isEnabled(), 5_000)

            val transcript = memberApprovalTranscript(requestId)
            compose.runOnIdle {
                history.value =
                    ConversationUiState(thread = chat.copy(id = account), transcript = transcript)
            }
            compose.onNode(allow).assertIsDisplayed()
            compose.runOnIdle {
                history.value =
                    ConversationUiState(
                        thread = chat,
                        transcript = memberApprovalTranscript(requestId, HistoryRole.Assistant),
                    )
            }
            compose.onNode(allow).assertIsDisplayed()
            compose.runOnIdle {
                history.value = ConversationUiState(thread = chat, transcript = transcript)
            }
            waitText("Follow-up sent", 5_000)
            compose.onNode(allow).assertDoesNotExist()
            compose.onNodeWithText(scope).assertDoesNotExist()
            assertEquals(emptyList<String>(), fixture.memberApprovals.toList())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun revokedPermissionUpdatesOpenReviewAndDurationMenuSupportsKeyboardNavigation() {
        val keyboard = InstrumentationRegistry.getInstrumentation()
        keyboard.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val apiFixture = PermissionApi()
            apiFixture.setGrant("github", "repo:read")
            apiFixture.setGrant("slack", "messages:read")
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val sent = CopyOnWriteArrayList<SendRequestVariant1>()
            withMockService(apiFixture) { service ->
                renderActionCard(service, batchRequest(), invalidations = changes) { request ->
                    sent += request
                    AcceptedInput(checkNotNull(request.threadId))
                }
                waitText("Review")
                compose.onNodeWithText("Review").performSemanticsAction(SemanticsActions.OnClick) {
                    assertTrue(it())
                }
                compose.onNodeWithText("Continue").assertIsDisplayed()
                apiFixture.setGrant("github", null)
                emitChange(changes, ChatChanges(connectorPermissions = true))

                val allow = hasText("Allow") and hasClickAction()
                waitNode(allow)
                assertEquals(emptyList<String>(), apiFixture.writes.toList())
                assertEquals(0, sent.size)
                val duration = compose.onNodeWithText("Access duration")
                duration.performScrollTo().assertIsDisplayed().assertTextContains("24 hours")
                duration.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                duration.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                val menu = hasAnyAncestor(hasTestTag("workspace_popup"))
                val day = compose.onNode(hasText("24 hours") and menu)
                day.assertIsFocused().assertIsSelected().performKeyInput {
                    pressKey(Key.DirectionDown)
                }
                val week = compose.onNode(hasText("7 days") and menu)
                week.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                duration.assertIsFocused().assertTextContains("7 days")

                duration.performKeyInput { pressKey(Key.Enter) }
                week.assertIsFocused().assertIsSelected().performKeyInput { pressKey(Key.Escape) }
                duration.assertIsFocused().assertTextContains("7 days")
                compose.onNode(allow).performClick()
                waitText("Follow-up sent")

                assertEquals(listOf("github:7d"), apiFixture.writes.toList())
                assertEquals(1, sent.size)
            }
        } finally {
            keyboard.resetInTouchMode()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun pausedReviewKeepsDurationAndRefreshesPermissionsWithoutItsCard() {
        val api = PermissionApi()
        withMockService(api) { service ->
            val visible = mutableStateOf(true)
            val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
            val block = batchRequest()
            renderConversation(
                service,
                send = { AcceptedInput(checkNotNull(it.threadId)) },
                lifecycleOwner = lifecycle,
            ) {
                if (visible.value) ConnectorConversationCard(block, "assistant-message", Modifier)
            }
            waitNode(hasText("Review") and isEnabled())
            compose.onNodeWithText("Review").performClick()
            val duration = compose.onNodeWithText("Access duration")
            selectDuration("7 days")
            compose.runOnIdle { visible.value = false }
            compose.onNodeWithText("Review").assertDoesNotExist()

            compose.runOnIdle { lifecycle.currentState = Lifecycle.State.STARTED }
            duration.assertTextContains("7 days")
            api.setGrant("slack", "messages:read")
            compose.runOnIdle { lifecycle.currentState = Lifecycle.State.RESUMED }

            waitText("Currently allowed")
            duration.assertTextContains("7 days")
            assertTrue(api.writes.isEmpty())
            compose.onNodeWithText("Allow").performClick()
            compose.runOnIdle { visible.value = true }
            waitText("Follow-up sent")
            assertEquals(listOf("github:7d"), api.writes.toList())
        }
    }

    @Test
    fun batchResubmissionKeepsPriorGrantsAndFailedFollowupOnlyResendsTheMessage() {
        val apiFixture = PermissionApi(failFirstSlackWrite = true)
        val sent = CopyOnWriteArrayList<String>()
        withMockService(apiFixture) { service ->
            val block = batchRequest()
            renderActionCard(service, block) { request ->
                sent += checkNotNull(request.clientEventId)
                if (sent.size == 1) throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
                AcceptedInput(checkNotNull(request.threadId))
            }
            waitText("Review")
            compose.onNodeWithText("Review").performClick()
            compose.onNodeWithText("GitHub").assertIsDisplayed()
            compose.onNodeWithText("Slack").assertIsDisplayed()
            val duration = compose.onNodeWithText("Access duration")
            duration.assertIsDisplayed().assertTextContains("24 hours")
            assertEquals(emptyList<String>(), apiFixture.writes.toList())

            compose.onNodeWithText("Allow").performClick()
            waitText("Couldn’t save the request.")
            duration.assertIsNotEnabled().assertTextContains("24 hours")
            assertEquals(listOf("github:24h", "slack:24h"), apiFixture.writes.toList())
            compose.onNodeWithText("Allow").performClick()
            waitText("Couldn’t send the follow-up.")
            compose
                .onNode(hasText("Continue") and hasClickAction())
                .assertIsEnabled()
                .performClick()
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
        withMockService(apiFixture) { service ->
            renderActionCard(service, batchRequest()) { AcceptedInput(checkNotNull(it.threadId)) }
            val review = compose.onNodeWithText("Review")
            waitText("Review", 5_000)
            review.performClick()
            compose.onNodeWithText("Allow").performClick()
            waitText("Couldn’t save the request.", 5_000)
            assertEquals(listOf("github:24h"), apiFixture.writes.toList())
            compose.onNodeWithText("Cancel").performClick()

            review.performClick()
            compose.onNodeWithText("Access duration").assertIsEnabled()
            selectDuration("7 days")
            compose.onNodeWithText("Allow").performClick()
            waitText("Follow-up sent", 5_000)
            assertEquals(listOf("github:24h", "github:7d", "slack:7d"), apiFixture.writes.toList())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun savedBatchOffersAnEditableReviewAfterRevocation() {
        val api = PermissionApi()
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        val block = batchRequest(prompt = null)
        withMockService(api) { service ->
            renderActionCard(service, block, invalidations = changes)
            val review = hasText("Review") and hasClickAction() and isEnabled()
            waitNode(review, 5_000)
            compose.onNode(review).performClick()
            compose.onNodeWithText("Allow").performClick()
            waitText("Request saved", 5_000)

            api.setGrant("slack", null)
            emitChange(changes, ChatChanges(connectorSlugs = setOf("slack")))
            waitNode(review, 5_000)
            compose.onNode(review).performClick()
            compose.onNodeWithText("Currently allowed").assertIsDisplayed()
            compose.onNodeWithText("Access duration").assertIsEnabled()
            selectDuration("7 days")
            assertEquals(listOf("github:24h", "slack:24h"), api.writes.toList())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun aNewDecisionAllowsChoosingAnotherDurationAfterPartialSaveRecovery() {
        val api = PermissionApi(failFirstSlackWrite = true)
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        withMockService(api) { service ->
            renderActionCard(service, batchRequest(prompt = null), invalidations = changes)
            waitNode(hasText("Review") and isEnabled(), 5_000)
            compose.onNodeWithText("Review").performClick()
            compose.onNodeWithText("Allow").performClick()
            waitText("Couldn’t save the request.", 5_000)
            compose.onNodeWithText("Access duration").assertIsNotEnabled()

            api.setGrant("slack", "messages:read")
            emitChange(changes, ChatChanges(connectorPermissions = true))
            waitText("Already allowed", 5_000)
            compose.onNodeWithText("Access duration").assertDoesNotExist()

            api.setGrant("github", null)
            emitChange(changes, ChatChanges(connectorPermissions = true))
            waitNode(hasText("Allow") and isEnabled(), 5_000)
            compose.onNodeWithText("Access duration").assertIsEnabled()
            selectDuration("7 days")
            assertEquals(listOf("github:24h", "slack:24h"), api.writes.toList())
            compose.onNodeWithText("Allow").performClick()
            waitText("Request saved", 5_000)
            assertEquals(listOf("github:24h", "slack:24h", "github:7d"), api.writes.toList())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun permissionReviewWithoutPromptShowsExpiryAndUpdatesInPlaceOnPolicyChange() {
        val apiFixture = PermissionApi()
        apiFixture.setGrant("github", "repo:read")
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        val block = singlePermissionBlock(prompt = null)
        withMockService(apiFixture) { service ->
            val visible = mutableStateOf(true)
            renderConversation(service, send = { error("No callback") }, invalidations = changes) {
                if (visible.value) ConnectorConversationCard(block, "assistant-message", Modifier)
            }
            waitText("Already allowed")
            compose.onNodeWithText("Review").performClick()
            compose.onNodeWithText("Access expires", substring = true).assertIsDisplayed()
            compose.onNodeWithText("Continue").assertDoesNotExist()
            compose.onNodeWithText("Close").assertIsDisplayed()

            compose.runOnIdle { visible.value = false }
            compose.onNodeWithText("Review").assertDoesNotExist()
            apiFixture.setGrant("github", null)
            emitChange(changes, ChatChanges(connectorPermissions = true))
            waitNode(hasText("Allow") and hasClickAction())
            compose.onNodeWithText("Access expires", substring = true).assertDoesNotExist()
            compose.onNodeWithText("Access duration").assertIsDisplayed()

            compose.runOnIdle { visible.value = true }
            apiFixture.missingGrantTarget = "github"
            emitChange(changes, ChatChanges(connectorSlugs = setOf("github")))
            waitText("Action unavailable", 5_000)
            compose.onNodeWithText("Access duration").assertDoesNotExist()
            assertTrue(apiFixture.writes.isEmpty())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun permissionReviewShowsAlreadySatisfiedStatusAndPreservesChosenDurationAcrossRecomposition() {
        val apiFixture = PermissionApi()
        apiFixture.setGrant("github", "repo:read")
        val batch = batchRequest()
        val satisfiedBlock = singlePermissionBlock(prompt = null)
        withMockService(apiFixture) { service ->
            val showSatisfied = mutableStateOf(true)
            val showPending = mutableStateOf(false)
            val recomposeTick = mutableStateOf(0)
            renderConversation(service, send = { AcceptedInput(checkNotNull(it.threadId)) }) {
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
            compose.onNodeWithText("Already allowed").assert(polite)
            compose.onNodeWithText("Review").performClick()
            // Hide the underlying card so "Already allowed" must come from the review sheet itself.
            compose.runOnIdle { showSatisfied.value = false }
            compose.onNodeWithText("Review").assertDoesNotExist()
            compose.onNodeWithText("Already allowed").assertIsDisplayed().assert(polite)
            compose.onNodeWithText("Close").performClick()

            apiFixture.setGrant("github", null)
            compose.runOnIdle { showPending.value = true }
            waitNode(hasText("Review") and isEnabled())
            compose.onNodeWithText("Review").performClick()
            selectDuration("7 days")
            compose.onNodeWithText("Access duration").assertTextContains("7 days")

            // Hide card and force recomposition; store-backed chosenDuration remains "7 days".
            compose.runOnIdle {
                showPending.value = false
                recomposeTick.value++
            }
            compose.waitForIdle()
            compose.onNodeWithText("Access duration").assertTextContains("7 days")
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun openPermissionReviewStaysOpenOnTransientReadFailureAndRecovers() {
        val apiFixture = PermissionApi()
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        val singleBlock = singlePermissionBlock()
        withMockService(apiFixture) { service ->
            renderActionCard(service, singleBlock, invalidations = changes) {
                AcceptedInput(checkNotNull(it.threadId))
            }
            waitNode(hasText("Review") and isEnabled())
            compose.onNodeWithText("Review").performClick()
            selectDuration("7 days")
            compose.onNodeWithText("Access duration").assertTextContains("7 days")

            // Transient read failure keeps the review sheet open, disables controls, and preserves
            // the chosen duration with a non-error status note.
            apiFixture.failReads = true
            emitChange(changes, ChatChanges(connectorPermissions = true))
            val inSheet = hasAnyAncestor(isDialog())
            waitNode(hasText("Couldn’t check this request.") and inSheet)
            compose.onNode(hasText("Review connector permissions") and inSheet).assertIsDisplayed()
            compose
                .onNode(
                    hasText("Couldn’t check this request.") and inSheet,
                    useUnmergedTree = true,
                )
                .assertIsDisplayed()
                .assertTextColor(
                    resolvePalette(OkouColorPalette.DEFAULT, dark = false).onSurfaceVariant,
                )
            compose.onNodeWithText("Allow").assertIsNotEnabled()
            compose
                .onNode(
                    hasText("Review") and hasAnyAncestor(hasTestTag("connector-conversation-card")),
                )
                .assertIsDisplayed()
                .assertIsNotEnabled()
            compose
                .onNodeWithText("Access duration")
                .assertIsNotEnabled()
                .assertTextContains("7 days")

            // Recovery re-enables confirmation and applies the preserved 7-day duration.
            apiFixture.failReads = false
            emitChange(changes, ChatChanges(connectorPermissions = true))
            waitNode(hasText("Allow") and isEnabled())
            compose.onNodeWithText("Access duration").assertIsEnabled().assertTextContains("7 days")
            compose.onNodeWithText("Allow").performClick()
            waitText("Follow-up sent")
            assertEquals(listOf("github:7d"), apiFixture.writes)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun dismissingPermissionReviewClearsChosenDuration() {
        val apiFixture = PermissionApi()
        val batch = batchRequest()
        var cardsRef: ConversationActionCards? = null
        withMockService(apiFixture) { service ->
            renderConversation(service, send = { AcceptedInput(checkNotNull(it.threadId)) }) {
                cardsRef = LocalConversationActionCards.current
                ConnectorConversationCard(batch, "assistant-message", Modifier)
            }
            waitNode(hasText("Review") and isEnabled())

            // Cancelling the review sheet resets an unconfirmed duration choice.
            compose.onNodeWithText("Review").performClick()
            compose.onNodeWithText("Access duration").assertTextContains("24 hours")
            selectDuration("7 days")
            compose.onNodeWithText("Access duration").assertTextContains("7 days")
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Access duration").assertDoesNotExist()

            compose.onNodeWithText("Review").performClick()
            compose.onNodeWithText("Access duration").assertTextContains("24 hours")
            selectDuration("Always")
            compose.onNodeWithText("Access duration").assertTextContains("Always")

            // Dismissing overlays on navigation/chat switch also resets chosenDuration.
            compose.runOnIdle { checkNotNull(cardsRef).dismissOverlays() }
            compose.onNodeWithText("Access duration").assertDoesNotExist()

            compose.onNodeWithText("Review").performClick()
            compose.onNodeWithText("Access duration").assertTextContains("24 hours")
        }
    }

    private fun waitNode(matcher: SemanticsMatcher, timeoutMs: Long = 10_000) =
        compose.waitUntilAtLeastOneExists(matcher, timeoutMs)

    private fun waitText(text: String, timeoutMs: Long = 10_000) =
        waitNode(hasText(text), timeoutMs)

    private fun emitChange(changes: MutableSharedFlow<ChatChanges>, change: ChatChanges) {
        compose.runOnIdle { check(changes.tryEmit(change)) }
    }

    private fun selectDuration(label: String) {
        compose.onNodeWithText("Access duration").performClick()
        compose.onNodeWithText(label).performClick()
    }

    private fun openManualConnectSheet(sent: List<SendRequestVariant1>? = null) {
        waitNode(connectAction)
        compose.onNode(connectAction).performClick()
        val input =
            hasTestTag("connector-input") and
                hasContentDescription("Workspace") and
                hasSetTextAction()
        waitNode(input)
        sent?.let { assertEquals(0, it.size) }
        compose.onNode(input).performTextReplacement("Example workspace")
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
    ): HistoryTranscript {
        val wire =
            if (role == HistoryRole.Assistant) {
                historyEventWire(requestId, 1, threadId, type = "output.message")
            } else {
                historyEventWire(
                    requestId,
                    1,
                    threadId,
                    type = "input.prompt",
                    run = null,
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Calendar"}]}}""",
                )
            }
        return projectHistory(
            HistoryCheckpoint(
                threadId,
                listOf(HistoryEvent.decode(wire)),
                HistoryCursor(requestId, 1),
            ),
        )
    }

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

    private fun memberApprovalChat() =
        ConfirmedChat(
            threadId,
            title = "Calendar",
            sortAt = CHAT_DATE,
            createdAt = CHAT_DATE,
            updatedAt = CHAT_DATE,
            pinnedAt = null,
            archived = false,
            renamedAt = null,
        )

    private fun renderBuiltinConnect(
        fixture: ConnectorApiFixture,
        slug: String,
        failFirstSend: Boolean = false,
    ): List<SendRequestVariant1> {
        val sent = CopyOnWriteArrayList<SendRequestVariant1>()
        val link =
            "/connectors/$slug/connect?threadId=$threadId&callbackPrompt=Continue%20with%20the%20account"
        renderConversation(
            fixture.service,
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

    private fun withMockService(dispatcher: Dispatcher, verify: (ConnectorService) -> Unit) {
        MockWebServer().use { server ->
            server.dispatcher = dispatcher
            server.start()
            val transport =
                ApiTransport(
                    server.url("/"),
                    { "workspace-token" },
                    version = "1.0.0",
                    allowLoopbackCleartext = true,
                )
            transport.use { verify(ConnectorService(transport) {}) }
        }
    }

    private fun renderActionCard(
        service: ConnectorService,
        block: ConversationActionBlock.Connector,
        invalidations: Flow<ChatChanges> = emptyFlow(),
        history: StateFlow<ConversationUiState>? = null,
        send: (SendRequestVariant1) -> AcceptedInput = { error("No callback") },
    ) {
        renderConversation(service, send, invalidations = invalidations, history = history) {
            ConnectorConversationCard(block, "assistant-message", Modifier)
        }
    }

    private fun renderConversation(
        service: ConnectorService,
        send: (SendRequestVariant1) -> AcceptedInput,
        invalidations: Flow<ChatChanges> = emptyFlow(),
        history: StateFlow<ConversationUiState>? = null,
        lifecycleOwner: LifecycleOwner = compose.activity,
        content: @Composable () -> Unit,
    ) {
        val composer =
            object : ChatComposerService by TestChatComposerService() {
                override suspend fun sendInput(request: SendRequestVariant1) = send(request)
            }
        compose.setContent {
            val auth = viewModel {
                ConnectorModel(service, authorized = { true }, sessionFailure = { throw it })
            }
            val cards = viewModel {
                val overlays = ConversationCardOverlaySlot()
                val overlay = ConversationConnectorAuthorization(auth, overlays)
                ConversationActionCards.forTesting(invalidations, overlays) { scope ->
                    ConversationActionCardStores(
                        connectors =
                            ConnectorCardStores(
                                service,
                                composer,
                                overlay,
                                {},
                                { throw it },
                                scope,
                                history = history,
                            ),
                    )
                }
            }
            CompositionLocalProvider(
                LocalLifecycleOwner provides lifecycleOwner,
                LocalConversationActionCards provides cards,
            ) {
                OkouTheme(dark = false) {
                    content()
                    ConversationCardOverlayHost(cards)
                }
            }
        }
    }

    private fun jsonResponse(body: String) =
        MockResponse().setHeader("Content-Type", "application/json").setBody(body)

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
