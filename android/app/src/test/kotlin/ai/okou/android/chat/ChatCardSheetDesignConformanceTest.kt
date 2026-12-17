package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CONNECTOR_CALENDAR
import ai.okou.android.CONNECTOR_CALENDAR_SECONDARY
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.ConnectorDetailConnectorAuthMethodsItem
import ai.okou.android.api.generated.ConnectorDetailConnectorAuthMethodsItemGrantKind
import ai.okou.android.api.generated.ConnectorDetailConnectorAuthMethodsItemManualFieldsItem
import ai.okou.android.api.generated.ConnectorDetailConnectorAuthMethodsItemManualFieldsItemInputType
import ai.okou.android.api.generated.CustomConnectorAuthMode
import ai.okou.android.api.generated.MailDraftResponseMailDraftBouncesItem
import ai.okou.android.api.generated.MailDraftResponseMailDraftBouncesItemReason
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.connectors.ConnectorAccountTarget
import ai.okou.android.connectors.ConnectorAction
import ai.okou.android.connectors.ConnectorAuthorization
import ai.okou.android.connectors.ConnectorAuthorizationSheet
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorProblem
import ai.okou.android.connectors.ConnectorRead
import ai.okou.android.connectors.ConnectorServiceDetail
import ai.okou.android.connectors.CustomConnectorAuthorization
import ai.okou.android.connectors.CustomConnectorAuthorizationSheet
import ai.okou.android.connectors.CustomConnectorAuthorizationState
import ai.okou.android.connectors.CustomConnectorDefinition
import ai.okou.android.resolvePalette
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.minutes
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class ChatCardSheetDesignConformanceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val onSheet = hasAnyAncestor(hasTestTag("connector-sheet"))
    private val inActions = hasAnyAncestor(hasTestTag("connector-authorization-actions"))
    private val anyProgress =
        SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)

    @Test
    fun builtinConnectorOAuthStartUsesInButtonPendingStateRetainsFocusAndReservesFooterSpace() =
        withNonTouchMode {
            ConnectorApiFixture().use { fixture ->
                val target = ConnectorAccountTarget("sample", null)
                val detail =
                    ConnectorServiceDetail(
                        entry = ConnectorEntry("sample", "Sample", "Sample", null, null, null),
                        methods =
                            listOf(
                                ConnectorDetailConnectorAuthMethodsItem(
                                    id = "oauth",
                                    label = "OAuth",
                                    description = null,
                                    supportsRefresh = true,
                                    grantKind =
                                        ConnectorDetailConnectorAuthMethodsItemGrantKind.AUTH_CODE,
                                    manualFields = emptyList(),
                                    startOptions = emptyList(),
                                ),
                            ),
                        googleSecurityWarning = false,
                        hasPermissions = false,
                    )
                var detailRead by mutableStateOf(ConnectorRead(data = detail))
                var action by mutableStateOf<ConnectorAction?>(null)
                var canModify by mutableStateOf(true)
                compose.setContent {
                    val model = viewModel {
                        ConnectorModel(
                            fixture.service,
                            authorized = { true },
                            sessionFailure = {
                                throw it
                            },
                        )
                    }
                    OkouTheme(dark = false) {
                        ConnectorAuthorizationSheet(
                            model = model,
                            service = "Sample",
                            detail = detailRead,
                            account = null,
                            addingAccount = false,
                            canModify = canModify,
                            action = action,
                            cancel = {},
                            readFeedback = remember { SnackbarHostState() },
                        )
                    }
                }

                val continueButton =
                    compose.onNode(
                        hasText("Continue to provider") and hasClickAction() and inActions,
                    )
                continueButton.assertIsDisplayed().assertIsEnabled()
                continueButton.performSemanticsAction(SemanticsActions.RequestFocus) {
                    assertTrue(it())
                }
                continueButton.assertIsFocused()
                val idleBounds = continueButton.getUnclippedBoundsInRoot()

                compose.runOnIdle {
                    canModify = false
                    action = ConnectorAction(target, busy = true, startsAuthorization = true)
                }
                val submittingButton =
                    compose.onNode(hasText("Submitting…") and hasClickAction() and inActions)
                submittingButton.assertIsDisplayed().assertIsNotEnabled().assertIsFocused()
                assertEquals(idleBounds, submittingButton.getUnclippedBoundsInRoot())
                compose.onAllNodes(hasText("Submitting…") and inActions).assertCountEquals(1)
                compose.onAllNodes(anyProgress and inActions).assertCountEquals(0)
                compose.onNode(hasText("Continue to provider") and inActions).assertDoesNotExist()

                compose.runOnIdle {
                    canModify = true
                    action =
                        ConnectorAction(target, busy = false, problem = ConnectorProblem.Network)
                }
                compose.onNode(hasText("Continue to provider") and inActions).assertIsEnabled()
                assertEquals(
                    idleBounds,
                    compose
                        .onNode(hasText("Continue to provider") and inActions)
                        .getUnclippedBoundsInRoot(),
                )

                // A busy action without any loaded auth method must not render a Submitting button.
                compose.runOnIdle {
                    detailRead = ConnectorRead()
                    canModify = false
                    action = ConnectorAction(target, busy = true)
                }
                compose.onNode(hasText("Submitting…") and inActions).assertDoesNotExist()
                compose.onNode(hasText("Cancel") and inActions).assertIsDisplayed()
            }
        }

    @Test
    fun customConnectorOAuthStartUsesInButtonPendingStateRetainsFocusAndReservesFooterSpace() =
        withNonTouchMode {
            ConnectorApiFixture().use { fixture ->
                val connector =
                    CustomConnectorDefinition(
                        id = "44444444-4444-4444-8444-444444444444",
                        slug = "_crm",
                        displayName = "Internal CRM",
                        iconDataUrl = null,
                        authMode = CustomConnectorAuthMode.OAUTH,
                        fields = emptyList(),
                        integrationManaged = false,
                        managedStatus = null,
                    )
                var state by
                    mutableStateOf(
                        CustomConnectorAuthorizationState(
                            connector = connector,
                            connectionId = null,
                            accountLabel = null,
                            missingRequiredFields = emptyList(),
                            configuredFieldKeys = emptyList(),
                        ),
                    )
                compose.setContent {
                    val scope = rememberCoroutineScope()
                    val authorization = remember {
                        CustomConnectorAuthorization(fixture.service, scope, { throw it })
                    }
                    OkouTheme(dark = false) {
                        CustomConnectorAuthorizationSheet(
                            authorization = authorization,
                            state = state,
                            cancel = {},
                        )
                    }
                }

                val continueButton =
                    compose.onNode(
                        hasText("Continue to provider") and hasClickAction() and inActions,
                    )
                continueButton.assertIsDisplayed().assertIsEnabled()
                continueButton.performSemanticsAction(SemanticsActions.RequestFocus) {
                    assertTrue(it())
                }
                continueButton.assertIsFocused()
                val idleBounds = continueButton.getUnclippedBoundsInRoot()

                compose.runOnIdle { state = state.copy(busy = true) }
                val submittingButton =
                    compose.onNode(hasText("Submitting…") and hasClickAction() and inActions)
                submittingButton.assertIsDisplayed().assertIsNotEnabled().assertIsFocused()
                assertEquals(idleBounds, submittingButton.getUnclippedBoundsInRoot())
                compose.onAllNodes(hasText("Submitting…") and inActions).assertCountEquals(1)
                compose.onAllNodes(anyProgress and inActions).assertCountEquals(0)

                compose.runOnIdle {
                    state = state.copy(busy = false, problem = ConnectorProblem.Network)
                }
                assertEquals(
                    idleBounds,
                    compose
                        .onNode(hasText("Continue to provider") and inActions)
                        .getUnclippedBoundsInRoot(),
                )
            }
        }

    @Test
    fun connectorAccountAuthorizationHostKeepsSingleSheetAcrossLoadingReadyUnavailableAndFailure() {
        // Loading -> ready stays in the exact same Dialog without recreating SettingsSheet.
        val detailGate = CountDownLatch(1)
        ConnectorApiFixture().use { fixture ->
            fixture.detailReplyGate = detailGate
            try {
                compose.setContent {
                    val model =
                        viewModel(key = "host-loading") {
                            ConnectorModel(
                                    fixture.service,
                                    authorized = { true },
                                    sessionFailure = {
                                        throw it
                                    },
                                )
                                .apply {
                                    setOpen(true, loadBrowse = false)
                                    select(CONNECTOR_CALENDAR)
                                }
                        }
                    OkouTheme(dark = false) {
                        ConnectorAccountAuthorizationHost(
                            authorization = model,
                            slug = CONNECTOR_CALENDAR,
                            connectionId = null,
                            close = {},
                        )
                    }
                }
                compose.runOnIdle {}
                compose.waitUntilAtLeastOneExists(hasTestTag("connector-sheet"), 5_000)
                compose.onNode(hasText("Connect account") and onSheet).assertIsDisplayed()
                compose.onNode(hasText("Cancel") and onSheet).assertIsDisplayed().assertIsEnabled()
                val loadingDialog = checkNotNull(ShadowDialog.getLatestDialog())

                detailGate.countDown()
                compose.waitUntilAtLeastOneExists(
                    hasText("Connect account · Google Calendar") and onSheet,
                    10_000,
                )
                compose.waitUntilAtLeastOneExists(
                    hasText("Continue to provider") and onSheet,
                    10_000,
                )
                assertSame(loadingDialog, ShadowDialog.getLatestDialog())
            } finally {
                detailGate.countDown()
            }
        }

        // Missing reauthorize target account stays in the same connector-sheet with unavailable
        // notice.
        compose.activityRule.scenario.recreate()
        ConnectorApiFixture().use { fixture ->
            compose.setContent {
                val model =
                    viewModel(key = "host-missing") {
                        ConnectorModel(
                                fixture.service,
                                authorized = { true },
                                sessionFailure = {
                                    throw it
                                },
                            )
                            .apply {
                                setOpen(true, loadBrowse = false)
                                select(CONNECTOR_CALENDAR)
                            }
                    }
                OkouTheme(dark = false) {
                    ConnectorAccountAuthorizationHost(
                        authorization = model,
                        slug = CONNECTOR_CALENDAR,
                        connectionId = "missing-account-id",
                        close = {},
                    )
                }
            }
            compose.waitUntilAtLeastOneExists(
                hasText("This account is no longer available.") and onSheet,
                10_000,
            )
            compose.onNode(hasText("Cancel") and onSheet).assertIsDisplayed().assertIsEnabled()
            compose.onNode(hasText("Continue to provider") and onSheet).assertDoesNotExist()
        }

        // Detail read failure renders load-failed notice inside the same connector-sheet.
        compose.activityRule.scenario.recreate()
        ConnectorApiFixture().use { fixture ->
            fixture.denyCatalogDetail = true
            compose.setContent {
                val model =
                    viewModel(key = "host-failure") {
                        ConnectorModel(
                                fixture.service,
                                authorized = { true },
                                sessionFailure = {
                                    throw it
                                },
                            )
                            .apply {
                                setOpen(true, loadBrowse = false)
                                select(CONNECTOR_CALENDAR)
                            }
                    }
                OkouTheme(dark = false) {
                    ConnectorAccountAuthorizationHost(
                        authorization = model,
                        slug = CONNECTOR_CALENDAR,
                        connectionId = null,
                        close = {},
                    )
                }
            }
            compose.waitUntilAtLeastOneExists(
                hasText("Couldn’t load connectors.") and onSheet,
                10_000,
            )
            compose.onNode(hasText("Cancel") and onSheet).assertIsDisplayed().assertIsEnabled()
            compose.onNode(hasText("Continue to provider") and onSheet).assertDoesNotExist()
        }
    }

    @Test
    fun connectorAccountAuthorizationHostKeepsFormAndActiveStepOnBackgroundAccountReadFailure() {
        ConnectorApiFixture().use { fixture ->
            lateinit var model: ConnectorModel
            compose.setContent {
                model =
                    viewModel(key = "host-bg-failure") {
                        ConnectorModel(
                                fixture.service,
                                authorized = { true },
                                sessionFailure = { throw it },
                            )
                            .apply {
                                setOpen(true, loadBrowse = false)
                                select(CONNECTOR_CALENDAR)
                            }
                    }
                OkouTheme(dark = false) {
                    ConnectorAccountAuthorizationHost(
                        authorization = model,
                        slug = CONNECTOR_CALENDAR,
                        connectionId = CONNECTOR_CALENDAR_SECONDARY,
                        close = {},
                    )
                }
            }

            compose.waitUntilAtLeastOneExists(
                hasText("Continue to provider") and isEnabled() and onSheet,
                10_000,
            )

            // Transient background accounts refresh failure while cached accounts exist keeps the
            // form.
            fixture.failAccountReads = true
            fixture.accountRetryAfterSeconds = 0
            compose.runOnIdle { model.resume() }
            compose.waitUntil(10_000) {
                compose.runOnIdle { model.uiState.value.accounts.failure != null }
            }
            compose.onNode(hasText("Continue to provider") and onSheet).assertIsDisplayed()
            compose.onNode(hasText("Couldn’t load connectors.") and onSheet).assertDoesNotExist()

            // Active browser authorization step also remains intact even if accounts later fail.
            compose.onNode(hasText("Continue to provider") and onSheet).performClick()
            compose.waitUntilAtLeastOneExists(
                hasText("Check authorization") and onSheet,
                10_000,
            )
            compose.onNode(hasText("Couldn’t load connectors.") and onSheet).assertDoesNotExist()
        }
    }

    @Test
    fun builtinConnectorSheetSecuresSecretFieldsAndClearsSecretsOnDispose() {
        ConnectorApiFixture().use { fixture ->
            val oauthMethod =
                ConnectorDetailConnectorAuthMethodsItem(
                    id = "oauth",
                    label = "OAuth",
                    description = null,
                    supportsRefresh = true,
                    grantKind = ConnectorDetailConnectorAuthMethodsItemGrantKind.AUTH_CODE,
                    manualFields = emptyList(),
                    startOptions = emptyList(),
                )
            val manualPasswordMethod =
                ConnectorDetailConnectorAuthMethodsItem(
                    id = "manual",
                    label = "API Key",
                    description = null,
                    supportsRefresh = false,
                    grantKind = ConnectorDetailConnectorAuthMethodsItemGrantKind.MANUAL,
                    manualFields =
                        listOf(
                            ConnectorDetailConnectorAuthMethodsItemManualFieldsItem(
                                id = "api_key",
                                label = "API Key",
                                required = true,
                                placeholder = null,
                                inputType =
                                    ConnectorDetailConnectorAuthMethodsItemManualFieldsItemInputType
                                        .PASSWORD,
                            ),
                        ),
                    startOptions = emptyList(),
                )
            val entry = ConnectorEntry("sample", "Sample", "Sample", null, null, null)
            var methods by mutableStateOf(listOf(oauthMethod))
            var action by mutableStateOf<ConnectorAction?>(null)
            var visible by mutableStateOf(true)

            compose.setContent {
                val model = viewModel {
                    ConnectorModel(
                        fixture.service,
                        authorized = { true },
                        sessionFailure = {
                            throw it
                        },
                    )
                }
                OkouTheme(dark = false) {
                    if (visible) {
                        ConnectorAuthorizationSheet(
                            model = model,
                            service = "Sample",
                            detail =
                                ConnectorRead(
                                    data =
                                        ConnectorServiceDetail(
                                            entry = entry,
                                            methods = methods,
                                            googleSecurityWarning = false,
                                            hasPermissions = false,
                                        ),
                                ),
                            account = null,
                            addingAccount = false,
                            canModify = true,
                            action = action,
                            cancel = {},
                            readFeedback = remember { SnackbarHostState() },
                        )
                    }
                }
            }

            // Non-secret OAuth method leaves FLAG_SECURE off.
            compose.onNode(hasText("Continue to provider") and onSheet).assertIsDisplayed()
            assertFalse(latestDialogHasFlagSecure())

            // Manual PASSWORD field sets FLAG_SECURE and clears input on dispose/reopen.
            compose.runOnIdle { methods = listOf(manualPasswordMethod) }
            val secretInput = compose.onNode(hasTestTag("connector-input") and hasSetTextAction())
            secretInput.assertIsDisplayed()
            assertTrue(latestDialogHasFlagSecure())
            val connectButton =
                compose.onNode(hasText("Connect account") and hasClickAction() and inActions)
            connectButton.assertIsNotEnabled()
            secretInput.performTextReplacement("manual-secret-value")
            connectButton.assertIsEnabled()

            compose.runOnIdle { visible = false }
            compose.waitForIdle()
            compose.runOnIdle { visible = true }
            compose
                .onNode(hasText("Connect account") and hasClickAction() and inActions)
                .assertIsNotEnabled()

            // External authorization code sets FLAG_SECURE and clears code on dispose/reopen.
            val externalAction =
                ConnectorAction(
                    target = ConnectorAccountTarget("sample", null),
                    authorization =
                        ConnectorAuthorization.External(
                            url = "https://provider.example/external".toHttpUrl(),
                            sessionId = "ext-session-1",
                            sessionToken = "ext-token-1",
                            expiresIn = 10.minutes,
                        ),
                )
            compose.runOnIdle {
                methods = listOf(oauthMethod)
                action = externalAction
            }
            val codeInput = compose.onNode(hasTestTag("connector-input") and hasSetTextAction())
            codeInput.assertIsDisplayed()
            assertTrue(latestDialogHasFlagSecure())
            val submitCode =
                compose.onNode(hasText("Confirm code") and hasClickAction() and inActions)
            submitCode.assertIsNotEnabled()
            codeInput.performTextReplacement("returned-secret-code")
            submitCode.assertIsEnabled()

            compose.runOnIdle { visible = false }
            compose.waitForIdle()
            compose.runOnIdle { visible = true }
            compose
                .onNode(hasText("Confirm code") and hasClickAction() and inActions)
                .assertIsNotEnabled()
        }
    }

    @Test
    fun bankingAccessSheetColorsRepairRowAsErrorAndDoesNotDuplicateFooterRepairNotice() {
        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        val request = BankingAccessRequest(CHAT_PERSONAL, "Review balances", "Continue")
        val key = BankingCardKey("client-1", "sort-1")
        val status = bankingStatusFixture(granted = true, repair = true)
        var state by mutableStateOf(BankingState(status = status, reading = false))
        val editor = BankingEditor(key, request)

        BankingApiFixture().use { api ->
            compose.setContent {
                val scope = rememberCoroutineScope()
                val model = remember {
                    BankingActionModel(api.service, api.composer.service, {}, { throw it }, scope)
                }
                OkouTheme(dark = false) {
                    BankingAccessSheet(
                        model = model,
                        key = key,
                        request = request,
                        state = state,
                        editor = editor,
                        followup = FollowupState.Idle,
                        dismiss = {},
                    )
                }
            }

            val inSheet = hasAnyAncestor(isDialog())
            compose
                .onAllNodes(
                    hasText("Bank connection needs repair.") and inSheet,
                    useUnmergedTree = true,
                )
                .assertCountEquals(1)
            compose
                .onNode(
                    hasText("Bank connection needs repair.") and inSheet,
                    useUnmergedTree = true,
                )
                .assertIsDisplayed()
                .assertTextColor(colors.error)

            compose.runOnIdle { state = state.copy(activeWrite = BankingWrite.Save) }
            compose
                .onNode(
                    hasText("Bank connection needs repair.") and inSheet,
                    useUnmergedTree = true,
                )
                .assertTextColor(colors.onSurface.copy(alpha = 0.38f))
        }
    }

    @Test
    fun mailBounceDetailsExpandsAndCollapsesUnderNormalAndReducedMotion() {
        val bounces =
            listOf(
                    "one@example.com",
                    "two@example.com",
                    "three@example.com",
                    "four@example.com",
                )
                .map { recipient ->
                    MailDraftResponseMailDraftBouncesItem(
                        recipient = recipient,
                        reason = MailDraftResponseMailDraftBouncesItemReason.MAILBOX_FULL,
                        bouncedAt = "2026-12-10T12:00:00.000Z",
                    )
                }
        val draft = mailDraft("Bounce test").copy(bounces = bounces)
        val resolver = compose.activity.contentResolver
        val previousScale =
            Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        try {
            Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            compose.setContent { OkouTheme(dark = false) { MailBounceDetails(draft) } }
            compose.onNodeWithText("three@example.com", substring = true).assertDoesNotExist()
            compose.onNodeWithText("2 more bounced addresses").performClick()
            compose.onNodeWithText("three@example.com", substring = true).assertIsDisplayed()
            compose.onNodeWithText("four@example.com", substring = true).assertIsDisplayed()
            compose.onNodeWithText("Show less").performClick()
            compose.onNodeWithText("three@example.com", substring = true).assertDoesNotExist()

            Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
            compose.activityRule.scenario.recreate()
            compose.setContent { OkouTheme(dark = false) { MailBounceDetails(draft) } }
            compose.onNodeWithText("2 more bounced addresses").performClick()
            compose.onNodeWithText("four@example.com", substring = true).assertIsDisplayed()
            compose.onNodeWithText("Show less").performClick()
            compose.onNodeWithText("four@example.com", substring = true).assertDoesNotExist()
        } finally {
            Settings.Global.putFloat(
                resolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                previousScale,
            )
        }
    }

    @Test
    fun conversationResourceCardAndMessageArtifactCardGateFocusAndClicksOnInteractive() =
        withNonTouchMode {
            var interactive by mutableStateOf(false)
            var cardClicks = 0
            val openedArtifacts = mutableListOf<String>()
            var restored = 0
            val artifact =
                ReplyArtifact(
                    link = "https://files.example/report.pdf",
                    title = "Quarterly report",
                )
            val turnKey = "turn-1"
            val actions =
                ChatArtifactActions(
                    open = { link, _ -> openedArtifacts += link },
                    restoreKey = artifact.turnFocusKey(turnKey),
                    restored = { restored++ },
                    threadId = CHAT_PERSONAL,
                )

            compose.setContent {
                OkouTheme(dark = false) {
                    CompositionLocalProvider(LocalDestinationInteractive provides interactive) {
                        Column {
                            ConversationResourceCard(
                                contentModifier = Modifier.testTag("clickable-resource-card"),
                                onClick = { cardClicks++ },
                            ) { cardContent ->
                                ConversationResourceCardHeader(
                                    modifier = cardContent,
                                    leading = {},
                                    trailing = {},
                                ) {
                                    Text("Clickable card")
                                }
                            }
                            ConversationResourceCard(
                                contentModifier = Modifier.testTag("deleted-resource-card"),
                                onClick = null,
                            ) { cardContent ->
                                ConversationResourceCardHeader(
                                    modifier = cardContent,
                                    leading = {},
                                    trailing = {},
                                ) {
                                    Text("Deleted card")
                                }
                            }
                            MessageArtifactCard(
                                artifact = artifact,
                                turnKey = turnKey,
                                actions = actions,
                            )
                        }
                    }
                }
            }

            val clickableCard = compose.onNodeWithTag("clickable-resource-card")
            val deletedCard = compose.onNodeWithTag("deleted-resource-card")
            val artifactCard = compose.onNode(hasText("Quarterly report") and hasClickAction())

            clickableCard.performSemanticsAction(SemanticsActions.RequestFocus) {
                assertFalse(it())
            }
            clickableCard.assertIsNotFocused()
            deletedCard.performSemanticsAction(SemanticsActions.RequestFocus) { assertFalse(it()) }
            deletedCard.assertIsNotFocused()
            artifactCard.performSemanticsAction(SemanticsActions.RequestFocus) { assertFalse(it()) }
            artifactCard.assertIsNotFocused()
            clickableCard.performClick()
            artifactCard.performClick()
            assertEquals(0, cardClicks)
            assertEquals(0, restored)
            assertTrue(openedArtifacts.isEmpty())

            compose.runOnIdle { interactive = true }
            artifactCard.assertIsFocused()
            assertEquals(1, restored)

            clickableCard.performClick()
            artifactCard.performClick()
            assertEquals(1, cardClicks)
            assertEquals(listOf("https://files.example/report.pdf"), openedArtifacts)

            deletedCard.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            deletedCard.assertIsFocused()
        }

    private fun latestDialogHasFlagSecure(): Boolean {
        var secured = false
        compose.runOnIdle {
            val dialog = checkNotNull(ShadowDialog.getLatestDialog())
            secured =
                checkNotNull(dialog.window).attributes.flags and
                    WindowManager.LayoutParams.FLAG_SECURE != 0
        }
        return secured
    }

    private fun withNonTouchMode(block: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            block()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }
}
