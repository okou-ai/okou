package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemControlColorMode
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemControlInputType as InputType
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemControlOptionsItem
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemFieldKind as FieldKind
import ai.okou.android.api.generated.BrowserUserActionResponseState
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.jsonResponse
import ai.okou.android.resolvePalette
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class BrowserUserActionCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val dark = mutableStateOf(false)

    @Test
    fun protectedSheetMasksPasswordsAndDropsEditsOnDismissal() {
        BrowserUserActionFixture().use { api ->
            api.response =
                browserInputResponse(
                    fields =
                        listOf(
                            browserInputField(
                                "password",
                                FieldKind.PASSWORD,
                                InputType.PASSWORD,
                                label = "Site password",
                            ),
                        ),
                )
            val visible = mutableStateOf(true)
            render(api) { if (visible.value) BrowserUserActionCard(browserInputRequest) }
            compose.waitUntilAtLeastOneExists(hasText("Enter input"), 5_000)
            compose.onNodeWithText("Enter input").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Site password (required)"), 5_000)
            compose.runOnIdle {
                val dialog = checkNotNull(ShadowDialog.getLatestDialog())
                assertTrue(
                    checkNotNull(dialog.window).attributes.flags and
                        WindowManager.LayoutParams.FLAG_SECURE != 0,
                )
            }
            compose.onNode(hasSetTextAction()).performTextInput("fixture password")
            compose.runOnIdle { visible.value = false }
            compose.onNode(hasTestTag("browser-user-action-card")).assertDoesNotExist()
            compose.onNodeWithContentDescription("Show password").performClick()
            compose.onNodeWithContentDescription("Hide password").assertIsDisplayed()
            compose.runOnIdle { visible.value = true }
            compose.onNodeWithText("Cancel").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Enter input"), 5_000)
            compose.onNodeWithText("Enter input").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Site password (required)"), 5_000)
            compose.onNodeWithContentDescription("Show password").assertIsDisplayed()
            val apply = compose.onNodeWithText("Apply input")
            apply.assertIsDisplayed().assertIsEnabled().performClick()
            compose
                .onNodeWithText("Enter a value that matches the website requirements.")
                .assertIsDisplayed()
            assertTrue(api.requests.none { it.path.orEmpty().endsWith("/apply") })
        }
    }

    @Test
    fun applyRevealsInvalidFieldsAndSubmitsOnlyAfterCorrection() {
        BrowserUserActionFixture().use { api ->
            api.response =
                browserInputResponse(
                    fields =
                        listOf(
                            browserInputField("name", label = "Display name") {
                                it.copy(minLength = 3)
                            },
                        ) +
                            List(7) {
                                browserInputField(
                                    "extra$it",
                                    required = false,
                                    label = "Optional note $it",
                                )
                            } +
                            browserInputField(
                                "agreement",
                                FieldKind.CHECKBOX,
                                InputType.CHECKBOX,
                                label = "I agree",
                            ) {
                                it.copy(checked = false)
                            },
                )
            render(api) { BrowserUserActionCard(browserInputRequest) }
            compose.waitUntilAtLeastOneExists(hasText("Enter input"), 5_000)
            compose.onNodeWithText("Enter input").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Display name (required)"), 5_000)
            val name = compose.onAllNodes(hasSetTextAction())[0]
            val agreement = compose.onNodeWithText("I agree (required)")
            val message = "Enter a value that matches the website requirements."
            val fieldError = SemanticsMatcher.expectValue(SemanticsProperties.Error, message)
            name.performTextInput("A")
            compose.onNodeWithText(message).assertDoesNotExist()
            agreement.performScrollTo().assertIsOff()

            compose.onNodeWithText("Apply input").assertIsEnabled().performClick()
            compose.onNode(hasSetTextAction() and fieldError).assertIsDisplayed()
            assertTrue(api.requests.none { it.path.orEmpty().endsWith("/apply") })

            name.performTextInput("da")
            compose.onNode(hasSetTextAction() and fieldError).assertDoesNotExist()
            agreement.performScrollTo()
            compose.onNodeWithText(message).performScrollTo().assertIsDisplayed()
            agreement.performClick().assertIsOn()
            compose.onNodeWithText("Apply input").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Follow-up sent"), 5_000)
            val applied =
                api.requests.single { it.path.orEmpty().endsWith("/apply") }.body.readUtf8()
            assertTrue(applied.contains(""""value":"Ada""""))
            assertTrue(applied.contains(""""checked":true"""))
        }
    }

    @Test
    fun outlinedSelectionReturnsKeyboardFocusAndSwatchesExposeTheCurrentColor() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            BrowserUserActionFixture().use { api ->
                api.response =
                    browserInputResponse(
                        fields =
                            listOf(
                                browserInputField(
                                    "plan",
                                    FieldKind.SELECT,
                                    InputType.SELECT_ONE,
                                    label = "Plan",
                                ) {
                                    it.copy(
                                        optionSetFingerprint = "a".repeat(64),
                                        options =
                                            listOf(
                                                BrowserUserActionResponseFieldsItemControlOptionsItem(
                                                    0,
                                                    "Current plan",
                                                    false,
                                                    true,
                                                    false,
                                                ),
                                                BrowserUserActionResponseFieldsItemControlOptionsItem(
                                                    1,
                                                    "Unavailable plan",
                                                    true,
                                                    false,
                                                    false,
                                                ),
                                                BrowserUserActionResponseFieldsItemControlOptionsItem(
                                                    2,
                                                    "New plan",
                                                    false,
                                                    false,
                                                    false,
                                                ),
                                            ),
                                    )
                                },
                                browserInputField(
                                    "color",
                                    FieldKind.COLOR,
                                    InputType.COLOR,
                                    label = "Accent",
                                ) {
                                    it.copy(
                                        colorValue = "#000000",
                                        colorMode =
                                            BrowserUserActionResponseFieldsItemControlColorMode
                                                .OPAQUE_SRGB,
                                    )
                                },
                            ),
                    )
                render(api) { BrowserUserActionCard(browserInputRequest) }
                compose.waitUntilAtLeastOneExists(hasText("Enter input"), 5_000)
                compose.onNodeWithText("Enter input").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Current plan"), 5_000)
                val trigger = compose.onNodeWithContentDescription("Plan (required)")
                trigger.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                trigger.performClick()
                val inMenu = hasAnyAncestor(hasTestTag("workspace_popup"))
                compose.onNode(hasText("Current plan") and inMenu).assertIsSelected()
                compose.onNode(hasText("Unavailable plan") and inMenu).assertIsNotEnabled()
                compose.onNode(hasText("New plan") and inMenu).performClick()
                trigger.assertIsFocused().assert(hasText("New plan"))

                val black = compose.onNodeWithContentDescription("Set color to #000000")
                val white = compose.onNodeWithContentDescription("Set color to #ffffff")
                black.assertIsOn()
                white.performClick().assertIsOn()
                black.assertIsOff()
            }
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun onlyStandaloneCurrentChatLinksPromoteAndTableLinkRemainsNavigable() {
        BrowserUserActionFixture().use { api ->
            val opened = mutableListOf<ConversationLink>()
            render(api) {
                HistoryMarkdown(
                    source =
                        """
                        | Request |
                        | --- |
                        | [Open in browser]($browserInputLink) |

                        $browserInputLink
                    """
                            .trimIndent(),
                    style = MaterialTheme.typography.bodyLarge,
                    artifacts = null,
                    messageId = "request-link",
                    artifactTurnKey = "request-link",
                    links =
                        ConversationLinkActions(
                            open = { link, _ -> opened += link },
                            restoreKey = null,
                            restored = {},
                        ),
                    actionContext = ConversationActionContext(browserInputRequest.threadId),
                )
            }
            compose.waitUntilAtLeastOneExists(hasText("Enter input"), 5_000)
            assertEquals(
                1,
                compose.onAllNodesWithTag("browser-user-action-card").fetchSemanticsNodes().size,
            )
            compose.onNodeWithText("Open in browser").assertIsDisplayed().performFirstLinkClick()
            assertTrue(opened.single() is ConversationLink.Web)
            assertEquals(1, api.requests.count { it.method == "GET" })
        }
    }

    @Test
    fun sheetShowsReasonAndMultiSelectDropsPreselectedDisabledOption() {
        val fingerprint = "a".repeat(64)
        val applyEntered = CountDownLatch(1)
        val releaseApply = CountDownLatch(1)
        BrowserUserActionFixture().use { api ->
            api.response =
                browserInputResponse(
                    fields =
                        listOf(
                            browserInputField(
                                "plans",
                                FieldKind.SELECT,
                                InputType.SELECT_MULTIPLE,
                                label = "Plans",
                            ) {
                                it.copy(
                                    multiple = true,
                                    optionSetFingerprint = fingerprint,
                                    options =
                                        listOf(
                                            BrowserUserActionResponseFieldsItemControlOptionsItem(
                                                0L,
                                                "Legacy plan",
                                                disabled = true,
                                                selected = true,
                                                empty = false,
                                            ),
                                            BrowserUserActionResponseFieldsItemControlOptionsItem(
                                                1L,
                                                "Standard plan",
                                                disabled = false,
                                                selected = false,
                                                empty = false,
                                            ),
                                        ),
                                )
                            },
                        ),
                )
            api.apply = {
                applyEntered.countDown()
                assertTrue(releaseApply.await(5, TimeUnit.SECONDS))
                api.response = api.response.copy(state = BrowserUserActionResponseState.SUCCEEDED)
                jsonResponse(Json.encodeToString(api.response))
            }
            try {
                render(api) { BrowserUserActionCard(browserInputRequest) }
                compose.waitUntilAtLeastOneExists(hasText("Enter input"), 5_000)
                compose.onNodeWithText("Enter input").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Standard plan"), 5_000)
                compose
                    .onNode(
                        hasText("Enter the requested details to continue.") and
                            hasAnyAncestor(hasTestTag("browser-input-sheet")),
                    )
                    .assertIsDisplayed()
                compose.onNodeWithText("Legacy plan").assertIsNotEnabled()
                compose.onNodeWithText("Standard plan").performClick()
                compose.onNodeWithText("Apply input").assertIsEnabled().performClick()
                assertTrue(applyEntered.await(5, TimeUnit.SECONDS))
                compose.waitUntilAtLeastOneExists(
                    hasText("Applying input…") and
                        hasAnyAncestor(hasTestTag("browser-input-sheet")),
                    5_000,
                )
                releaseApply.countDown()
                compose.waitUntilAtLeastOneExists(hasText("Follow-up sent"), 5_000)
                val applyBody =
                    api.requests
                        .last { it.path.orEmpty().endsWith("/apply") }
                        .body
                        .readUtf8()
                        .let { Json.parseToJsonElement(it).jsonObject }
                val indexes =
                    applyBody
                        .getValue("values")
                        .jsonArray
                        .single()
                        .jsonObject
                        .getValue("optionIndexes")
                        .jsonArray
                        .map { it.jsonPrimitive.content }
                assertEquals(listOf("1"), indexes)
            } finally {
                releaseApply.countDown()
            }
        }
    }

    @Test
    fun revocationIsVisibleWhileTheFollowupPostIsStillWaitingForItsResponse() {
        BrowserUserActionFixture().use { api ->
            val action = browserInputResponse(state = BrowserUserActionResponseState.SUCCEEDED)
            api.response = action
            val sending = CountDownLatch(1)
            val reply = CountDownLatch(1)
            api.composer.beforeSendReturn = {
                sending.countDown()
                check(reply.await(5, TimeUnit.SECONDS))
            }
            val history = MutableStateFlow(ConversationUiState())
            val settled = CountDownLatch(1)
            render(api, history = history) {
                val model = checkNotNull(LocalConversationActionCards.current?.browserUserActions)
                LaunchedEffect(model) {
                    model.observe(browserInputRequest).first {
                        it?.followup == FollowupState.Revoked && it.operation == null
                    }
                    settled.countDown()
                }
                BrowserUserActionCard(browserInputRequest)
            }
            try {
                compose.waitUntilAtLeastOneExists(hasText("Continue") and isEnabled(), 5_000)
                compose.onNodeWithText("Continue").performClick()
                compose.waitUntil(5_000) {
                    compose.waitForIdle()
                    sending.count == 0L
                }
                history.value =
                    historyWithInput(
                        browserInputRequest.threadId,
                        action.callbackIds.success.clientEventId,
                        FollowupDelivery.Revoked,
                    )
                compose.waitUntilAtLeastOneExists(hasText("Follow-up revoked"), 5_000)
                compose.onNodeWithText("Follow-up revoked").assertIsDisplayed()
                compose.onNodeWithText("Check status").assertDoesNotExist()
                compose.onNodeWithText("Continue").assertDoesNotExist()
            } finally {
                reply.countDown()
            }
            // The transcript can update the label before the owner receives the HTTP response.
            compose.waitUntil(5_000) {
                compose.waitForIdle()
                settled.count == 0L
            }
            compose.onNodeWithText("Follow-up revoked").assertIsDisplayed()
            assertEquals(1, api.composer.requests.count { it.method == "POST" })
        }
    }

    @Test
    fun transcriptRevocationSettlesFailedBrowserFollowup() {
        BrowserUserActionFixture().use { api ->
            val action = browserInputResponse(state = BrowserUserActionResponseState.SUCCEEDED)
            api.response = action
            api.composer.disconnectSend = true
            val history = MutableStateFlow(ConversationUiState())
            render(api, history = history) {
                BrowserUserActionCard(browserInputRequest)
            }
            compose.waitUntilAtLeastOneExists(hasText("Continue") and isEnabled(), 5_000)
            compose.onNodeWithText("Continue").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Couldn’t send the follow-up."), 5_000)
            compose.onNodeWithText("Continue").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithText("Check status").assertDoesNotExist()
            compose.runOnIdle {
                history.value =
                    historyWithInput(
                        browserInputRequest.threadId,
                        action.callbackIds.cancellation.clientEventId,
                        FollowupDelivery.Revoked,
                    )
            }
            compose.onNodeWithText("Continue").assertIsDisplayed()
            compose.runOnIdle {
                history.value =
                    historyWithInput(
                        browserInputRequest.threadId,
                        action.callbackIds.success.clientEventId,
                        FollowupDelivery.Revoked,
                    )
            }
            compose.waitUntilAtLeastOneExists(hasText("Follow-up revoked"), 5_000)
            compose.onNodeWithText("Check status").assertDoesNotExist()
            compose.onNodeWithText("Continue").assertDoesNotExist()
            assertEquals(1, api.composer.requests.count { it.method == "POST" })
            assertTrue(api.requests.all { it.method == "GET" })
        }
    }

    @Test
    fun ordinaryReadFailureHasNoManualRetryAndRetainsActionsWhenKnown() {
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        BrowserUserActionFixture().use { api ->
            api.readFailure = MockResponse().setResponseCode(422)
            render(api, changes) { BrowserUserActionCard(browserInputRequest) }
            compose.waitUntilAtLeastOneExists(hasText("Couldn’t check this request."), 5_000)
            compose.onNodeWithText("Check status").assertDoesNotExist()
            compose.onNodeWithText("Enter input").assertDoesNotExist()

            api.readFailure = null
            assertTrue(
                changes.tryEmit(
                    ChatChanges(browserUserActionThreads = setOf(browserInputRequest.threadId)),
                ),
            )
            compose.waitUntilAtLeastOneExists(hasText("Enter input"), 5_000)

            api.readFailure = MockResponse().setResponseCode(422)
            assertTrue(
                changes.tryEmit(
                    ChatChanges(browserUserActionThreads = setOf(browserInputRequest.threadId)),
                ),
            )
            compose.waitUntilAtLeastOneExists(hasText("Couldn’t check this request."), 5_000)
            compose.onNodeWithText("Check status").assertDoesNotExist()
            compose.onNodeWithText("Enter input").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithText("Cancel").assertIsDisplayed().assertIsEnabled()

            api.cancel = { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
            compose.onNodeWithText("Cancel").performClick()
            compose.waitUntilAtLeastOneExists(
                hasText("Couldn’t update this request. Try again."),
                5_000,
            )
            compose.onNodeWithText("Check status").assertDoesNotExist()
            compose.onNodeWithText("Enter input").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithText("Cancel").assertIsDisplayed().assertIsEnabled()

            api.readFailure = null
            api.response = api.response.copy(state = BrowserUserActionResponseState.APPLYING)
            assertTrue(
                changes.tryEmit(
                    ChatChanges(browserUserActionThreads = setOf(browserInputRequest.threadId)),
                ),
            )
            val checkStatus = hasText("Check status") and isEnabled()
            compose.waitUntilAtLeastOneExists(checkStatus, 5_000)
            compose.onNodeWithText("Enter input").assertDoesNotExist()
            api.readFailure = MockResponse().setResponseCode(422)
            compose.onNode(checkStatus).performClick()
            compose.waitUntilAtLeastOneExists(hasText("Couldn’t check this request."), 5_000)
            compose.onNodeWithText("Check status").assertIsDisplayed().assertIsEnabled()
        }
    }

    @Test
    fun inputStatusColorsDistinguishRejectionFromReadFailureAndExpiry() {
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        BrowserUserActionFixture().use { api ->
            fun verify(label: String, role: (ColorScheme) -> Color) {
                compose.waitUntilAtLeastOneExists(hasText(label), 5_000)
                for (isDark in listOf(false, true)) {
                    compose.runOnIdle { dark.value = isDark }
                    val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, isDark)
                    compose
                        .onNodeWithText(label, useUnmergedTree = true)
                        .assertIsDisplayed()
                        .assertTextColor(role(colors))
                }
            }

            api.readFailure = MockResponse().setResponseCode(422)
            render(api, changes) { BrowserUserActionCard(browserInputRequest) }
            verify("Couldn’t check this request.") { it.onSurfaceVariant }

            api.readFailure = null
            api.cancel = { MockResponse().setResponseCode(429) }
            compose.runOnIdle {
                assertTrue(
                    changes.tryEmit(
                        ChatChanges(browserUserActionThreads = setOf(browserInputRequest.threadId)),
                    ),
                )
            }
            compose.waitUntilAtLeastOneExists(hasText("Enter input"), 5_000)
            compose.onNodeWithText("Cancel").performClick()
            verify("Couldn’t update this request. Try again.") { it.error }

            api.cancel = { MockResponse().setResponseCode(410) }
            compose.onNodeWithText("Cancel").performClick()
            verify("This browser input request expired.") { it.onSurfaceVariant }
            compose.onNodeWithText("Check status").assertDoesNotExist()
        }
    }

    @Test
    fun sheetStatusColorsDistinguishReadFailuresFromValidationAndFileRejections() {
        BrowserUserActionFixture().use { api ->
            val action = browserInputResponse()
            val editor = BrowserActionEditor(BrowserInputForm(action))
            val entry = mutableStateOf(BrowserActionEntry(browserInputRequest, action, editor))
            render(api) {
                BrowserUserActionSheet(
                    entry.value,
                    checkNotNull(entry.value.editor),
                    checkNotNull(LocalConversationActionCards.current?.browserUserActions),
                )
            }

            fun verify(
                label: String,
                editorProblem: BrowserEditorProblem? = null,
                readProblem: BrowserActionProblem? = null,
                role: (ColorScheme) -> Color,
            ) {
                compose.runOnIdle {
                    entry.value =
                        entry.value.copy(
                            editor = editor.copy(problem = editorProblem),
                            problem = readProblem,
                        )
                }
                for (isDark in listOf(false, true)) {
                    compose.runOnIdle { dark.value = isDark }
                    val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, isDark)
                    compose
                        .onNodeWithText(label, useUnmergedTree = true)
                        .assertIsDisplayed()
                        .assertTextColor(role(colors))
                }
            }

            verify(
                "Couldn’t check the website. Try again.",
                editorProblem = BrowserEditorProblem.CheckFailed,
            ) {
                it.onSurfaceVariant
            }
            verify(
                "Couldn’t check this request.",
                readProblem = BrowserActionProblem.ReadFailed,
            ) {
                it.onSurfaceVariant
            }
            verify(
                "The website rejected an input. Check the website, then review your entries.",
                editorProblem = BrowserEditorProblem.InvalidValue,
            ) {
                it.error
            }
            verify(
                "Couldn’t use these files. Check the file limits or choose them again.",
                editorProblem = BrowserEditorProblem.FileFailed,
            ) {
                it.error
            }
            verify(
                "Couldn’t update this request. Try again.",
                readProblem = BrowserActionProblem.WriteFailed,
            ) {
                it.error
            }
        }
    }

    @Test
    fun failedApplyKeepsSheetDraftForRetryAndSendingContinueStaysDisabled() {
        val sending = CountDownLatch(1)
        val releaseSend = CountDownLatch(1)
        var failApply = true
        BrowserUserActionFixture().use { api ->
            api.response =
                browserInputResponse(
                    fields =
                        listOf(
                            browserInputField("name", label = "Display name"),
                        ),
                )
            api.apply = {
                if (failApply) {
                    MockResponse().setResponseCode(503)
                } else {
                    api.response =
                        api.response.copy(state = BrowserUserActionResponseState.SUCCEEDED)
                    jsonResponse(Json.encodeToString(api.response))
                }
            }
            api.composer.beforeSendReturn = {
                sending.countDown()
                check(releaseSend.await(5, TimeUnit.SECONDS))
            }
            try {
                render(api) { BrowserUserActionCard(browserInputRequest) }
                compose.waitUntilAtLeastOneExists(hasText("Enter input"), 5_000)
                compose.onNodeWithText("Enter input").performClick()
                compose.waitUntilAtLeastOneExists(hasText("Display name (required)"), 5_000)
                compose.onNode(hasSetTextAction()).performTextInput("Ada")
                compose.onNodeWithText("Apply input").performClick()

                val inSheet = hasAnyAncestor(hasTestTag("browser-input-sheet"))
                compose.waitUntilAtLeastOneExists(
                    hasText("Couldn’t update this request. Try again.") and inSheet,
                    5_000,
                )
                val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
                compose
                    .onNode(
                        hasText("Couldn’t update this request. Try again.") and inSheet,
                        useUnmergedTree = true,
                    )
                    .assertTextColor(colors.error)
                compose.onNode(hasSetTextAction()).assert(hasText("Ada"))

                failApply = false
                compose.onNode(hasText("Apply input") and inSheet).assertIsEnabled().performClick()
                compose.waitUntil(5_000) {
                    compose.waitForIdle()
                    sending.count == 0L
                }
                compose.onNodeWithText("Sending…").assertIsDisplayed()
                compose.onNodeWithText("Continue").assertIsDisplayed().assertIsNotEnabled()
                releaseSend.countDown()

                compose.waitUntilAtLeastOneExists(hasText("Follow-up sent"), 5_000)
                compose.onNodeWithText("Continue").assertDoesNotExist()
                val applyBodies =
                    api.requests
                        .filter { it.path.orEmpty().endsWith("/apply") }
                        .map { it.body.readUtf8() }
                assertEquals(2, applyBodies.size)
                assertTrue(applyBodies.last().contains(""""value":"Ada""""))
            } finally {
                releaseSend.countDown()
            }
        }
    }

    @Test
    fun keyboardDismissalReturnsFocusToEnterInputButtonWithHistoryCombine() {
        BrowserUserActionFixture().use { api ->
            api.response =
                browserInputResponse(
                    fields = listOf(browserInputField("name", label = "Display name")),
                )
            val keyboardInput =
                object : InputModeManager {
                    override val inputMode = InputMode.Keyboard

                    override fun requestInputMode(inputMode: InputMode) =
                        inputMode == this.inputMode
                }
            render(api, history = MutableStateFlow(ConversationUiState())) {
                CompositionLocalProvider(LocalInputModeManager provides keyboardInput) {
                    BrowserUserActionCard(browserInputRequest)
                }
            }
            compose.waitUntilAtLeastOneExists(hasText("Enter input"), 5_000)
            compose.onNodeWithText("Enter input").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Display name (required)"), 5_000)
            compose.onNodeWithText("Cancel").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Enter input"), 5_000)
            compose.onNodeWithText("Enter input").assertIsDisplayed().assertIsFocused()
        }
    }

    private fun render(
        api: BrowserUserActionFixture,
        changes: Flow<ChatChanges> = emptyFlow(),
        history: MutableStateFlow<ConversationUiState>? = null,
        content: @Composable () -> Unit,
    ) {
        val owner = ViewModelStore()
        compose.activity.lifecycle.addObserver(
            androidx.lifecycle.LifecycleEventObserver { _, event ->
                if (event == androidx.lifecycle.Lifecycle.Event.ON_DESTROY) owner.clear()
            },
        )
        compose.setContent {
            val cards =
                androidx.lifecycle.viewmodel.compose.viewModel<ConversationActionCards>(
                    viewModelStoreOwner =
                        object : androidx.lifecycle.ViewModelStoreOwner {
                            override val viewModelStore = owner
                        },
                ) {
                    ConversationActionCards.forTesting(changes) { scope ->
                        ConversationActionCardStores(
                            browserUserActions =
                                BrowserUserActionModel(
                                    api.service,
                                    api.composer.service,
                                    {},
                                    { throw it },
                                    scope,
                                    history = history,
                                ),
                        )
                    }
                }
            OkouTheme(dark = dark.value) {
                CompositionLocalProvider(LocalConversationActionCards provides cards) {
                    content()
                    ConversationCardOverlayHost(cards)
                }
            }
        }
    }
}
