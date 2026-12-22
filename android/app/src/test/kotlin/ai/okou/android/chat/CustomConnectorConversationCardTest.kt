package ai.okou.android.chat

import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_PRIMARY
import ai.okou.android.ComposeRuleFixture
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.VALID_CUSTOM_CONNECTOR_PNG_DATA_URL
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.hasAny
import ai.okou.android.node
import ai.okou.android.releaseLatches
import ai.okou.android.resolvePalette
import ai.okou.android.text
import ai.okou.android.waitAny
import ai.okou.android.waitGone
import ai.okou.android.withKeyboardInput
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isNotFocusable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
internal class CustomConnectorConversationCardTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()

    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val customId = CUSTOM_TEST_CONNECTOR_ID
    private val secondCustomId = CUSTOM_TEST_SECOND_CONNECTOR_ID
    private val connectionId = CUSTOM_TEST_CONNECTION_ID
    private val secondConnectionId = CUSTOM_TEST_SECOND_CONNECTION_ID

    private val onSheet = hasAnyAncestor(hasTestTag("connector-sheet"))
    private val connectButton = hasText("Connect account") and hasClickAction()
    private val tokenInput =
        hasTestTag("connector-input") and
            hasContentDescription("API Token (required)") and
            hasSetTextAction()

    private fun connectBlock(
        callbackPrompt: String? = null,
        encodedCallback: String? = null,
    ): ConversationActionBlock.Connector {
        val suffix = encodedCallback?.let { "&callbackPrompt=$it" }.orEmpty()
        return ConversationActionBlock.Connector(
            "/connectors/_crm/connect?threadId=$threadId$suffix",
            ConnectorConversationRequest(
                threadId,
                callbackPrompt,
                ConnectorConversationAction.CustomConnect("_crm"),
            ),
        )
    }

    private fun reconnectBlock(
        callbackPrompt: String? = null,
        encodedCallback: String? = null,
    ): ConversationActionBlock.Connector {
        val suffix = encodedCallback?.let { "&callbackPrompt=$it" }.orEmpty()
        return ConversationActionBlock.Connector(
            "/connectors/custom:$customId/reconnect/$connectionId?threadId=$threadId$suffix",
            ConnectorConversationRequest(
                threadId,
                callbackPrompt,
                ConnectorConversationAction.CustomReconnect(customId, connectionId),
            ),
        )
    }

    private fun approvalBlock(
        connectorId: String,
        accountId: String,
        requestId: String,
        prompt: String,
    ) =
        ConversationActionBlock.Connector(
            "/connectors/accounts/$accountId/member-approval",
            ConnectorConversationRequest(
                threadId,
                prompt,
                ConnectorConversationAction.MemberApproval(
                    connectorId,
                    custom = true,
                    accountId,
                    requestId,
                ),
            ),
        )

    private fun renderCard(
        service: ConnectorService,
        block: ConversationActionBlock.Connector,
        dark: Boolean = false,
        send: (SendRequestVariant1) -> AcceptedInput = { error("No callback") },
    ) = compose.renderConnectorActionCard(service, block, dark = dark, send = send)

    private fun recordSends(
        sent: CopyOnWriteArrayList<SendRequestVariant1>,
    ): (SendRequestVariant1) -> AcceptedInput = {
        sent += it
        AcceptedInput(threadId)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun customConnectManualCardRendersValidPngIconAndSubmitsRequiredFields() {
        val sent = CopyOnWriteArrayList<SendRequestVariant1>()
        withCustomServer(
            customApi(
                authMode = "manual",
                iconDataUrl = VALID_ICON,
                fieldsJson =
                    """[{"key":"api_token","label":"API Token","description":"From your dashboard","kind":"secret","required":true},{"key":"base_url","label":"Base URL","kind":"variable","required":false}]""",
            ),
        ) { service ->
            compose.renderConnectorConversation(service, send = recordSends(sent)) {
                val link =
                    "/connectors/_crm/connect?threadId=$threadId&callbackPrompt=Continue%20with%20CRM"
                HistoryMarkdown(
                    source = "[Connect CRM]($link)",
                    style = MaterialTheme.typography.bodyLarge,
                    artifacts = null,
                    messageId = "assistant-message",
                    artifactTurnKey = "assistant-message",
                    actionContext = ConversationActionContext(threadId),
                )
            }
            waitAny(connectButton)
            waitAny(hasTestTag("custom-connector-icon-image"))
            node(connectButton).performClick()

            waitAny(hasText("Connect account · Internal CRM") and onSheet)
            node(hasText("From your dashboard") and onSheet).assertIsDisplayed()
            val sheetSubmit = connectButton and onSheet
            node(sheetSubmit).assertIsNotEnabled()

            node(tokenInput).performTextReplacement("secret-value")
            node(sheetSubmit).assertIsEnabled().performClick()
            waitAny(hasText("Follow-up sent"))
            assertEquals("Continue with CRM", sent.single().prompt)
        }
    }

    @Test
    fun customReconnectCardShowsMonogramConfiguredHintAndSubmitsMissingField() {
        val sent = CopyOnWriteArrayList<SendRequestVariant1>()
        withCustomServer(
            customApi(
                authMode = "manual",
                iconDataUrl = null,
                fieldsJson =
                    """[{"key":"api_token","label":"API Token","kind":"secret","required":true},{"key":"base_url","label":"Base URL","description":"Service endpoint","kind":"variable","required":true}]""",
                initialConnected = false,
                initialAccountExists = true,
                missingRequiredFields = listOf("api_token"),
                configuredFieldKeys = listOf("base_url"),
            ),
        ) { service ->
            renderCard(
                service,
                reconnectBlock("Resume reconnect", "Resume%20reconnect"),
                send = recordSends(sent),
            )
            val reauthorize = hasText("Reauthorize") and hasClickAction()
            waitAny(reauthorize)
            node(hasTestTag("custom-connector-icon-monogram")).assertIsDisplayed()
            text("Team CRM").assertIsDisplayed()
            node(reauthorize).performClick()

            waitAny(hasText("Configured · Service endpoint") and onSheet)
            val sheetSubmit = reauthorize and onSheet
            node(sheetSubmit).assertIsNotEnabled()
            node(tokenInput).performTextReplacement("new-secret")
            node(sheetSubmit).assertIsEnabled().performClick()
            waitAny(hasText("Follow-up sent"))
            assertEquals("Resume reconnect", sent.single().prompt)
        }
    }

    @Test
    fun customReconnectDoesNotDisplayRawConnectorIdWhenReadFails() {
        withCustomServer(customApi(authMode = "manual", failListStatus = 500)) { service ->
            renderCard(service, reconnectBlock())
            val failedText = compose.activity.getString(UiR.string.conversation_action_check_failed)
            waitAny(hasText(failedText))
            assertFalse(hasAny(hasText(customId, substring = true)))
            assertFalse(hasAny(hasTestTag("custom-connector-icon-monogram")))
        }
    }

    @Test
    fun noneAuthModeWithNoFieldsEnablesConnectImmediatelyAndSettlesConnected() {
        withCustomServer(customApi(authMode = "none", fieldsJson = "[]")) { service ->
            renderCard(service, connectBlock())
            waitAny(connectButton)
            node(connectButton).performClick()

            val sheetSubmit = connectButton and onSheet
            waitAny(sheetSubmit)
            node(sheetSubmit).assertIsEnabled().performClick()
            waitAny(hasText("Connected"))
        }
    }

    @Test
    fun oauthCustomConnectorShowsBrowserActionsAndCompletesOnCheck() {
        val sent = CopyOnWriteArrayList<SendRequestVariant1>()
        withCustomServer(
            customApi(authMode = "oauth", fieldsJson = "[]", oauthStartResult = "authorization"),
        ) { service ->
            renderCard(
                service,
                connectBlock("Continue OAuth", "Continue%20OAuth"),
                send = recordSends(sent),
            )
            waitAny(connectButton)
            node(connectButton).performClick()

            val continueToProvider = hasText("Continue to provider") and hasClickAction()
            waitAny(continueToProvider)
            node(continueToProvider).performClick()

            val check = hasText("Check authorization") and hasClickAction()
            waitAny(check)
            text("Open provider page").assertIsDisplayed().assertIsEnabled()
            node(check).performClick()
            waitAny(hasText("Follow-up sent"))
            assertEquals("Continue OAuth", sent.single().prompt)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun customMemberApprovalRendersPngIconAndMonogramFallbackAndApproves() {
        val sent = CopyOnWriteArrayList<SendRequestVariant1>()
        withCustomServer(
            customApi(
                authMode = "manual",
                iconDataUrl = VALID_ICON,
                includeSecondConnectorWithBadIcon = true,
                initialConnected = true,
                initialAccountExists = true,
            ),
        ) { service ->
            val firstBlock =
                approvalBlock(
                    customId,
                    connectionId,
                    "30000000-0000-4000-8000-000000000051",
                    "Proceed with custom CRM",
                )
            val secondBlock =
                approvalBlock(
                    secondCustomId,
                    secondConnectionId,
                    "30000000-0000-4000-8000-000000000052",
                    "Proceed with broken icon CRM",
                )
            compose.renderConnectorConversation(service, send = recordSends(sent)) {
                Column {
                    ConnectorConversationCard(firstBlock, "msg-1", Modifier)
                    ConnectorConversationCard(secondBlock, "msg-2", Modifier)
                }
            }
            waitAny(hasTestTag("custom-connector-icon-image"))
            waitAny(hasTestTag("custom-connector-icon-monogram"))
            text("Internal CRM").assertIsDisplayed()
            text("Fallback CRM").assertIsDisplayed()

            text("Allow for 1 hour").assertDoesNotExist()
            compose.onAllNodes(hasText("Allow") and hasClickAction())[0].performClick()
            waitAny(hasText("Follow-up sent"))
            assertTrue(
                sent
                    .single()
                    .prompt
                    .orEmpty()
                    .contains("switch custom:$customId --connection-id $connectionId"),
            )
        }
    }

    @Test
    fun integrationManagedCustomReconnectRendersUnavailableActionCard() {
        withCustomServer(
            customApi(authMode = "oauth", fieldsJson = "[]", providerAdapter = "feishu"),
        ) { service ->
            renderCard(service, reconnectBlock())
            waitAny(hasText("Action unavailable"))
        }
    }

    @Test
    fun cancellingManualSheetClearsSecretInputOnReopen() {
        withCustomServer(customApi(authMode = "manual")) { service ->
            renderCard(service, connectBlock())
            waitAny(connectButton)
            node(connectButton).performClick()

            waitAny(tokenInput)
            node(tokenInput).performTextReplacement("temporary-secret")
            node(connectButton and onSheet).assertIsEnabled()
            node(hasText("Cancel") and onSheet).performClick()
            waitGone(hasTestTag("connector-sheet"), 5_000)

            node(connectButton).performClick()
            waitAny(tokenInput)
            node(connectButton and onSheet).assertIsNotEnabled()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp", fontScale = 2f)
    fun narrowHighFontScaleDarkThemeKeepsCardAndSheetActionsReachable() {
        withCustomServer(customApi(authMode = "manual", iconDataUrl = VALID_ICON)) { service ->
            renderCard(service, connectBlock(), dark = true)
            waitAny(connectButton)
            node(connectButton).performClick()

            waitAny(hasText("Cancel") and onSheet)
            val cancelBounds = node(hasText("Cancel") and onSheet).getUnclippedBoundsInRoot()
            val submitBounds = node(connectButton and onSheet).getUnclippedBoundsInRoot()
            assertTrue(cancelBounds.width.value > 0f && cancelBounds.height.value > 0f)
            assertTrue(submitBounds.width.value > 0f && submitBounds.height.value > 0f)
        }
    }

    @Test
    fun unhealthyCustomReconnectShowsDistinctEmailAndReauthorizationRequired() {
        withCustomServer(
            customApi(
                authMode = "manual",
                initialConnected = false,
                initialAccountExists = true,
                externalEmail = "crm@example.com",
            ),
        ) { service ->
            renderCard(service, reconnectBlock())
            waitAny(hasText("Reauthorization required"))
            text("Team CRM").assertIsDisplayed()
            text("crm@example.com").assertIsDisplayed()
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            text("Reauthorization required").assertIsDisplayed().assertTextColor(colors.error)
        }
    }

    private fun button(label: String) = node(hasText(label) and hasClickAction())

    private fun withKeyboardFooter(
        id: String,
        @StringRes button: Int,
        appliesInline: Boolean = false,
        block: (MutableState<ConnectorCardPhase>, MutableState<FollowupState>) -> Unit,
    ) =
        compose.withKeyboardInput(recreate = true) {
            val phase = mutableStateOf(ConnectorCardPhase.Ready)
            val followup = mutableStateOf(FollowupState.Idle)
            compose.setContent {
                OkouTheme(dark = false) {
                    ConnectorCardFooter(
                        id = id,
                        phase = phase.value,
                        followup = followup.value,
                        hasDetails = true,
                        applied = R.string.chat_connector_saved,
                        button = button,
                        appliesInline = appliesInline,
                        onClick = {},
                    )
                }
            }
            block(phase, followup)
        }

    @Test
    fun readyPhaseSendingFollowupRetainsSendingButtonAndKeyboardFocus() =
        withKeyboardFooter("footer-ready-sending", UiR.string.conversation_action_continue) {
            _,
            followup ->
            val continueButton = button("Continue")
            continueButton.performSemanticsAction(SemanticsActions.RequestFocus) {
                assertTrue(it())
            }
            continueButton.assertIsFocused()

            compose.runOnIdle { followup.value = FollowupState.Sending }
            button("Sending…")
                .assertIsDisplayed()
                .assertIsNotEnabled()
                .assertIsFocused()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            assertEquals(1, compose.onAllNodesWithText("Sending…").fetchSemanticsNodes().size)
        }

    @Test
    fun applyingPhaseSwapsButtonLabelWithoutDuplicateStatusNote() =
        withKeyboardFooter(
            "footer-applying",
            UiR.string.access_allow,
            appliesInline = true,
        ) { phase, _ ->
            val allowButton = button("Allow")
            allowButton.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            allowButton.assertIsFocused()

            compose.runOnIdle { phase.value = ConnectorCardPhase.Applying }
            button("Saving request…").assertIsDisplayed().assertIsNotEnabled().assertIsFocused()
            assertEquals(
                1,
                compose.onAllNodesWithText("Saving request…").fetchSemanticsNodes().size,
            )
            text("Allow").assertDoesNotExist()
        }

    @Test
    fun sheetBackedFooterKeepsReviewButtonIdleAndShowsStatusNoteWhileApplying() =
        withKeyboardFooter("footer-review-applying", R.string.chat_connector_review) { phase, _ ->
            compose.runOnIdle { phase.value = ConnectorCardPhase.Applying }
            text("Saving request…").assertIsDisplayed()
            button("Saving request…").assertDoesNotExist()
            button("Review").assertIsDisplayed().assertIsNotEnabled().assert(isNotFocusable())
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
            compose.renderConnectorActionCard(fixture.service, block)
            waitAny(hasText("Reauthorization required"))
            text("工作日历").assertIsDisplayed()
            text("calendar@example.com").assertIsDisplayed()
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            text("Reauthorization required")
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
            compose.renderConnectorActionCard(fixture.service, block, invalidations = changes)
            waitAny(hasText("Connected"))
            val gate = CountDownLatch(1)
            fixture.accountsReplyGate = gate
            releaseLatches(gate) {
                compose.runOnIdle {
                    check(changes.tryEmit(ChatChanges(connectorSlugs = setOf(CONNECTOR_CALENDAR))))
                }
                waitAny(hasText("Checking request…"))
                text("Connected").assertDoesNotExist()
                gate.countDown()
                waitAny(hasText("Connected"))
                text("Checking request…").assertDoesNotExist()
            }
        }
    }

    private fun withCustomServer(
        apiFixture: CustomConnectorTestApi,
        verify: (ConnectorService) -> Unit,
    ) = withMockConnectorService({ it.dispatcher = apiFixture }) { _, service -> verify(service) }

    private fun customApi(
        authMode: String,
        iconDataUrl: String? = null,
        fieldsJson: String =
            """[{"key":"api_token","label":"API Token","kind":"secret","required":true}]""",
        providerAdapter: String? = null,
        oauthStartResult: String = "authorization",
        includeSecondConnectorWithBadIcon: Boolean = false,
        initialConnected: Boolean = false,
        initialAccountExists: Boolean = false,
        missingRequiredFields: List<String> = emptyList(),
        configuredFieldKeys: List<String> = emptyList(),
        failListStatus: Int? = null,
        externalEmail: String? = null,
    ): CustomConnectorTestApi {
        val accounts = mutableListOf<CustomAccountFixture>()
        if (initialAccountExists) {
            accounts +=
                CustomAccountFixture(
                    id = connectionId,
                    displayName = "Team CRM",
                    connected = initialConnected,
                    missingRequiredFields = missingRequiredFields,
                    configuredFieldKeys = configuredFieldKeys,
                    externalEmail = externalEmail,
                )
            if (includeSecondConnectorWithBadIcon) {
                accounts +=
                    CustomAccountFixture(
                        id = secondConnectionId,
                        displayName = "Team CRM",
                        connected = initialConnected,
                        connectorId = secondCustomId,
                    )
            }
        }
        return CustomConnectorTestApi(
            authMode = authMode,
            fieldsJson = fieldsJson,
            iconDataUrl = iconDataUrl,
            providerAdapter = providerAdapter,
            oauthStartResult = oauthStartResult,
            oauthAttemptId = "attempt-ui",
            includeSecondConnectorWithBadIcon = includeSecondConnectorWithBadIcon,
            initialAccounts = accounts,
            defaultConnectionId = connectionId.takeIf { initialAccountExists },
            failListStatus = failListStatus,
            failListRetryAfter = "0",
        )
    }

    companion object {
        private const val VALID_ICON = VALID_CUSTOM_CONNECTOR_PNG_DATA_URL
    }
}
