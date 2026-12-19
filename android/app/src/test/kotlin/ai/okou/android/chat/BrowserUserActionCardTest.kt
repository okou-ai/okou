package ai.okou.android.chat

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemControlColorMode
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemControlInputType as InputType
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemControlOptionsItem
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemFieldKind as FieldKind
import ai.okou.android.api.generated.BrowserUserActionResponseState
import ai.okou.android.jsonResponse
import ai.okou.android.resolvePalette
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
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

    private val validationError = "Enter a value that matches the website requirements."
    private val cardTag = "browser-user-action-card"
    private val sheetTag = "browser-input-sheet"
    private val inCard = hasAnyAncestor(hasTestTag(cardTag))
    private val inSheet = hasAnyAncestor(hasTestTag(sheetTag))

    @Test
    fun protectedSheetMasksPasswordsAndDropsEditsOnDismissal() {
        withApi { api ->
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
            openSheet("Site password (required)")
            compose.runOnIdle {
                val dialog = checkNotNull(ShadowDialog.getLatestDialog())
                assertTrue(
                    checkNotNull(dialog.window).attributes.flags and
                        WindowManager.LayoutParams.FLAG_SECURE != 0,
                )
            }
            compose.onNode(hasSetTextAction()).performTextInput("fixture password")
            compose.runOnIdle { visible.value = false }
            compose.onNode(hasTestTag(cardTag)).assertDoesNotExist()
            compose.onNodeWithContentDescription("Show password").performClick()
            compose.onNodeWithContentDescription("Hide password").assertIsDisplayed()
            compose.runOnIdle { visible.value = true }
            compose.onNode(hasText("Cancel") and inSheet).performClick()
            waitEnabledText("Enter input")
            openSheet("Site password (required)")
            compose.onNodeWithContentDescription("Show password").assertIsDisplayed()
            compose
                .onNodeWithText("Apply input")
                .assertIsDisplayed()
                .assertIsEnabled()
                .performClick()
            compose.onNodeWithText(validationError).assertIsDisplayed()
            api.assertNoApply()
        }
    }

    @Test
    fun applyRevealsInvalidFieldsAndSubmitsOnlyAfterCorrection() {
        withApi { api ->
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
            renderCard(api)
            openSheet("Display name (required)")
            val name = compose.onAllNodes(hasSetTextAction())[0]
            val agreement = compose.onNodeWithText("I agree (required)")
            val fieldError =
                SemanticsMatcher.expectValue(SemanticsProperties.Error, validationError)
            name.performTextInput("A")
            compose.onNodeWithText(validationError).assertDoesNotExist()
            agreement.performScrollTo().assertIsOff()

            compose.onNodeWithText("Apply input").assertIsEnabled().performClick()
            compose.onNode(hasSetTextAction() and fieldError).assertIsDisplayed()
            api.assertNoApply()

            name.performTextInput("da")
            compose.onNode(hasSetTextAction() and fieldError).assertDoesNotExist()
            agreement.performScrollTo()
            compose.onNodeWithText(validationError).performScrollTo().assertIsDisplayed()
            agreement.performClick().assertIsOn()
            compose.onNodeWithText("Apply input").performClick()
            waitText("Follow-up sent")
            val applied =
                api.requests.single { it.path.orEmpty().endsWith("/apply") }.body.readUtf8()
            assertTrue(applied.contains(""""value":"Ada""""))
            assertTrue(applied.contains(""""checked":true"""))
        }
    }

    @Test
    fun applyFocusesFirstInvalidFieldAndUsesMultilineMinimumHeightForTextarea() {
        withKeyboardMode {
            withApi { api ->
                api.response =
                    browserInputResponse(
                        fields =
                            listOf(
                                browserInputField(
                                    "notes",
                                    FieldKind.TEXT,
                                    InputType.TEXTAREA,
                                    label = "Notes",
                                ),
                                browserInputField(
                                    "agree",
                                    FieldKind.CHECKBOX,
                                    InputType.CHECKBOX,
                                    label = "Confirm notes",
                                ) {
                                    it.copy(checked = false)
                                },
                                browserInputField(
                                    "tags",
                                    FieldKind.SELECT,
                                    InputType.SELECT_MULTIPLE,
                                    label = "Tags",
                                ) {
                                    it.copy(
                                        multiple = true,
                                        optionSetFingerprint = "b".repeat(64),
                                        options =
                                            listOf(
                                                selectOption(0L, "", empty = true),
                                                selectOption(1L, "Priority"),
                                            ),
                                    )
                                },
                            ),
                    )
                renderCard(api)
                openSheet("Notes (required)")
                val notes = compose.onNode(hasSetTextAction())
                assertTrue(notes.getUnclippedBoundsInRoot().height >= 112.dp)

                compose.onNodeWithText("Apply input").performClick()
                notes.assertIsFocused()

                notes.performTextInput("Ready")
                compose.onNodeWithText("Apply input").performClick()
                val agree = compose.onNodeWithText("Confirm notes (required)")
                agree.assertIsFocused()
                agree.performClick()

                compose.onNodeWithText("Apply input").performClick()
                compose.onNodeWithText("Priority").assertIsFocused()
            }
        }
    }

    @Test
    fun outlinedSelectionReturnsKeyboardFocusAndSwatchesExposeTheCurrentColor() {
        withKeyboardMode {
            withApi { api ->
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
                                                selectOption(0L, "Current plan", selected = true),
                                                selectOption(
                                                    1L,
                                                    "Unavailable plan",
                                                    disabled = true,
                                                ),
                                                selectOption(2L, "New plan"),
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
                renderCard(api)
                openSheet("Current plan")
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
        }
    }

    @Test
    fun onlyStandaloneCurrentChatLinksPromoteAndTableLinkRemainsNavigable() {
        withApi { api ->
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
            waitText("Enter input")
            assertEquals(1, compose.onAllNodesWithTag(cardTag).fetchSemanticsNodes().size)
            compose.onNodeWithText("Open in browser").assertIsDisplayed().performFirstLinkClick()
            assertTrue(opened.single() is ConversationLink.Web)
            assertEquals(1, api.requests.count { it.method == "GET" })
        }
    }

    @Test
    fun sheetShowsReasonAndMultiSelectDropsPreselectedDisabledOption() {
        val applyEntered = CountDownLatch(1)
        val releaseApply = CountDownLatch(1)
        withApi { api ->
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
                                    optionSetFingerprint = "a".repeat(64),
                                    options =
                                        listOf(
                                            selectOption(
                                                0L,
                                                "Legacy plan",
                                                disabled = true,
                                                selected = true,
                                            ),
                                            selectOption(1L, "Standard plan"),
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
                renderCard(api)
                openSheet("Standard plan")
                compose
                    .onNode(hasText("Enter the requested details to continue.") and inSheet)
                    .assertIsDisplayed()
                compose.onNodeWithText("Legacy plan").assertIsNotEnabled()
                compose.onNodeWithText("Standard plan").performClick()
                compose.onNodeWithText("Apply input").assertIsEnabled().performClick()
                assertTrue(applyEntered.await(5, TimeUnit.SECONDS))
                waitMatcher(hasText("Applying input…") and inSheet)
                releaseApply.countDown()
                waitText("Follow-up sent")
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
        withApi { api ->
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
                waitEnabledText("Continue")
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
                assertFollowupRevoked()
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
        withApi { api ->
            val action = browserInputResponse(state = BrowserUserActionResponseState.SUCCEEDED)
            api.response = action
            api.composer.disconnectSend = true
            val history = MutableStateFlow(ConversationUiState())
            renderCard(api, history = history)
            waitEnabledText("Continue")
            compose.onNodeWithText("Continue").performClick()
            waitText("Couldn’t send the follow-up.")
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
            assertFollowupRevoked()
            assertEquals(1, api.composer.requests.count { it.method == "POST" })
            assertTrue(api.requests.all { it.method == "GET" })
        }
    }

    @Test
    fun ordinaryReadFailureHasNoManualRetryAndRetainsActionsWhenKnown() {
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        withApi { api ->
            api.readFailure = MockResponse().setResponseCode(422)
            renderCard(api, changes)
            waitText("Couldn’t check this request.")
            compose.onNodeWithText("Check status").assertDoesNotExist()
            compose.onNodeWithText("Enter input").assertDoesNotExist()

            api.readFailure = null
            emitThreadChange(changes)
            waitText("Enter input")

            api.readFailure = MockResponse().setResponseCode(422)
            emitThreadChange(changes)
            waitText("Couldn’t check this request.")
            compose.onNodeWithText("Check status").assertDoesNotExist()
            compose.onNodeWithText("Enter input").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithText("Cancel").assertIsDisplayed().assertIsEnabled()

            api.cancel = { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
            compose.onNodeWithText("Cancel").performClick()
            waitText("Couldn’t update this request. Try again.")
            compose.onNodeWithText("Check status").assertDoesNotExist()
            compose.onNodeWithText("Enter input").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithText("Cancel").assertIsDisplayed().assertIsEnabled()

            api.readFailure = null
            api.response = api.response.copy(state = BrowserUserActionResponseState.APPLYING)
            emitThreadChange(changes)
            val checkStatus = hasText("Check status") and isEnabled()
            waitMatcher(checkStatus)
            compose.onNodeWithText("Enter input").assertDoesNotExist()
            api.readFailure = MockResponse().setResponseCode(422)
            compose.onNode(checkStatus).performClick()
            waitText("Couldn’t check this request.")
            compose.onNodeWithText("Check status").assertIsDisplayed().assertIsEnabled()
        }
    }

    @Test
    fun inputStatusColorsDistinguishRejectionFromReadFailureAndExpiry() {
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        withApi { api ->
            api.readFailure = MockResponse().setResponseCode(422)
            renderCard(api, changes)
            assertStatusColor("Couldn’t check this request.") { it.onSurfaceVariant }

            api.readFailure = null
            api.cancel = { MockResponse().setResponseCode(429) }
            compose.runOnIdle { emitThreadChange(changes) }
            waitText("Enter input")
            compose.onNodeWithText("Cancel").performClick()
            assertStatusColor("Couldn’t update this request. Try again.") { it.error }

            api.cancel = { MockResponse().setResponseCode(410) }
            compose.onNodeWithText("Cancel").performClick()
            assertStatusColor("This browser input request expired.") { it.onSurfaceVariant }
            compose.onNodeWithText("Check status").assertDoesNotExist()
        }
    }

    @Test
    fun sheetStatusColorsDistinguishReadFailuresFromValidationAndFileRejections() {
        withApi { api ->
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
            val cases =
                listOf(
                    Triple(
                        "Couldn’t check the website. Try again.",
                        BrowserEditorProblem.CheckFailed to null,
                        ColorScheme::onSurfaceVariant,
                    ),
                    Triple(
                        "Couldn’t check this request.",
                        null to BrowserActionProblem.ReadFailed,
                        ColorScheme::onSurfaceVariant,
                    ),
                    Triple(
                        "The website rejected an input. Check the website, then review your entries.",
                        BrowserEditorProblem.InvalidValue to null,
                        ColorScheme::error,
                    ),
                    Triple(
                        "Couldn’t use these files. Check the file limits or choose them again.",
                        BrowserEditorProblem.FileFailed to null,
                        ColorScheme::error,
                    ),
                    Triple(
                        "Couldn’t update this request. Try again.",
                        null to BrowserActionProblem.WriteFailed,
                        ColorScheme::error,
                    ),
                )
            for ((label, problems, role) in cases) {
                compose.runOnIdle {
                    entry.value =
                        entry.value.copy(
                            editor = editor.copy(problem = problems.first),
                            problem = problems.second,
                        )
                }
                assertThemeTextColor(label, role)
            }
        }
    }

    @Test
    fun settledAndFollowupStatusesTakePrecedenceOverReadFailed() {
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        withApi { api ->
            api.response = browserInputResponse(state = BrowserUserActionResponseState.SUCCEEDED)
            api.composer.disconnectSend = true
            var model: BrowserUserActionModel? = null
            render(api, changes) {
                model = checkNotNull(LocalConversationActionCards.current?.browserUserActions)
                BrowserUserActionCard(browserInputRequest)
            }
            waitText("Input applied")
            compose.onNodeWithText("Continue").assertIsDisplayed().assertIsEnabled()

            // Refresh failure on SUCCEEDED (before followup) preserves "Input applied".
            api.readFailure = MockResponse().setResponseCode(422)
            triggerReadFailure(api, changes) { model }
            compose.onNodeWithText("Input applied").assertIsDisplayed()
            compose.onNodeWithText("Couldn’t check this request.").assertDoesNotExist()
            compose.onNodeWithText("Continue").assertIsEnabled()

            // Followup failure takes precedence over ReadFailed as well.
            compose.onNodeWithText("Continue").performClick()
            waitText("Couldn’t send the follow-up.")
            triggerReadFailure(api, changes) { model }
            compose.onNodeWithText("Couldn’t send the follow-up.").assertIsDisplayed()
            compose.onNodeWithText("Couldn’t check this request.").assertDoesNotExist()
            compose.onNodeWithText("Continue").assertIsEnabled()
        }
    }

    @Test
    fun invalidFieldErrorsSurviveSheetRecreation() {
        withApi { api ->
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
            val showOverlay = mutableStateOf(true)
            renderCard(api, showOverlay = { showOverlay.value })
            openSheet("Site password (required)")

            compose.onNodeWithText("Apply input").assertIsEnabled().performClick()
            compose.onNodeWithText(validationError).assertIsDisplayed()
            api.assertNoApply()

            // Recreating the overlay host keeps model-owned invalidFields visible without
            // resubmitting.
            recreateOverlay(showOverlay) {
                compose.onNodeWithText(validationError).assertDoesNotExist()
            }
            compose.onNodeWithTag(sheetTag).assertIsDisplayed()
            compose.onNodeWithText(validationError).assertIsDisplayed()
            api.assertNoApply()
        }
    }

    @Test
    fun recreatedSheetScrollsToNextStillInvalidFieldAfterFirstIsFixed() {
        withApi { api ->
            api.response =
                browserInputResponse(
                    fields =
                        listOf(browserInputField("field-0", label = "First field")) +
                            (1..10).map {
                                browserInputField(
                                    "filler-$it",
                                    label = "Optional note $it",
                                    required = false,
                                )
                            } +
                            browserInputField("field-last", label = "Final required field"),
                )
            val showOverlay = mutableStateOf(true)
            renderCard(api, showOverlay = { showOverlay.value })
            openSheet("First field (required)")

            compose.onNodeWithText("Apply input").assertIsEnabled().performClick()
            compose.waitForIdle()
            assertEquals(2, compose.onAllNodes(hasText(validationError)).fetchSemanticsNodes().size)

            // Fix the first invalid field without resubmitting.
            compose.onAllNodes(hasSetTextAction())[0].performTextInput("valid value")
            compose.waitForIdle()
            assertEquals(1, compose.onAllNodes(hasText(validationError)).fetchSemanticsNodes().size)

            // Recreating the sheet must scroll to the remaining invalid last field.
            recreateOverlay(showOverlay)
            compose.onNodeWithText("Final required field (required)").assertIsDisplayed()
            compose.onNodeWithText(validationError).assertIsDisplayed()
        }
    }

    @Test
    fun openingSheetKeepsCardButtonsDisabledAndUpdatesCheckboxValidationAtZeroMotion() {
        val resolver = compose.activity.contentResolver
        val setting = Settings.Global.ANIMATOR_DURATION_SCALE
        val savedScale = Settings.Global.getString(resolver, setting)
        try {
            Settings.Global.putFloat(resolver, setting, 0f)
            withApi { api ->
                api.response =
                    browserInputResponse(
                        fields =
                            listOf(
                                browserInputField(
                                    "agreement",
                                    FieldKind.CHECKBOX,
                                    InputType.CHECKBOX,
                                    label = "I agree",
                                ) {
                                    it.copy(checked = false)
                                },
                            ),
                    )
                renderCard(api)
                waitEnabledText("Enter input")
                val card = compose.onNodeWithTag(cardTag)
                val initialHeight = card.getUnclippedBoundsInRoot().run { bottom - top }

                openSheet("I agree (required)")
                assertEquals(initialHeight, card.getUnclippedBoundsInRoot().run { bottom - top })
                compose
                    .onNode(hasText("Enter input") and inCard)
                    .assertIsDisplayed()
                    .assertIsNotEnabled()
                compose
                    .onNode(hasText("Cancel") and inCard)
                    .assertIsDisplayed()
                    .assertIsNotEnabled()

                compose.onNodeWithText("Apply input").performClick()
                compose.onNodeWithText(validationError).assertIsDisplayed()
                compose.onNodeWithText("I agree (required)").performClick().assertIsOn()
                compose.onNodeWithText(validationError).assertDoesNotExist()

                compose.onNode(hasText("Cancel") and inSheet).performClick()
                waitEnabledText("Enter input")
                compose.onNode(hasText("Cancel") and inCard).assertIsEnabled()
            }
        } finally {
            Settings.Global.putString(resolver, setting, savedScale)
        }
    }

    @Test
    fun checkStatusSwapsToCheckingAndRetainsKeyboardFocus() {
        val checkEntered = CountDownLatch(1)
        val releaseCheck = CountDownLatch(1)
        try {
            withKeyboardMode {
                withApi { api ->
                    api.response =
                        browserInputResponse(state = BrowserUserActionResponseState.APPLYING)
                    renderCard(api)
                    waitEnabledText("Check status")
                    val checkButton = compose.onNodeWithText("Check status")
                    checkButton.performSemanticsAction(SemanticsActions.RequestFocus) {
                        assertTrue(it())
                    }
                    checkButton.assertIsFocused()
                    api.beforeRead = {
                        checkEntered.countDown()
                        assertTrue(releaseCheck.await(5, TimeUnit.SECONDS))
                    }
                    checkButton.performClick()
                    assertTrue(checkEntered.await(5, TimeUnit.SECONDS))
                    waitText("Checking…")
                    compose.onNodeWithText("Checking…").assertIsNotEnabled().assertIsFocused()
                    api.response =
                        browserInputResponse(state = BrowserUserActionResponseState.SUCCEEDED)
                    releaseCheck.countDown()
                    waitEnabledText("Continue")
                    compose.onNodeWithText("Continue").assertIsFocused()
                }
            }
        } finally {
            releaseCheck.countDown()
        }
    }

    @Test
    fun inlineCancelTransfersKeyboardFocusAcrossFollowupHandoff() {
        val cancelEntered = CountDownLatch(1)
        val releaseCancel = CountDownLatch(1)
        val firstSendEntered = CountDownLatch(1)
        val releaseFirstSend = CountDownLatch(1)
        val secondSendEntered = CountDownLatch(1)
        val releaseSecondSend = CountDownLatch(1)
        var sendAttempts = 0
        try {
            withKeyboardMode {
                withApi { api ->
                    api.cancel = {
                        cancelEntered.countDown()
                        assertTrue(releaseCancel.await(5, TimeUnit.SECONDS))
                        api.response =
                            api.response.copy(state = BrowserUserActionResponseState.CANCELLED)
                        jsonResponse(Json.encodeToString(api.response))
                    }
                    api.composer.disconnectSend = true
                    api.composer.beforeSendReturn = {
                        if (++sendAttempts == 1) {
                            firstSendEntered.countDown()
                            assertTrue(releaseFirstSend.await(5, TimeUnit.SECONDS))
                        } else {
                            secondSendEntered.countDown()
                            assertTrue(releaseSecondSend.await(5, TimeUnit.SECONDS))
                        }
                    }
                    renderCard(api)
                    waitEnabledText("Cancel")
                    val cancelButton = compose.onNodeWithText("Cancel")
                    cancelButton.performSemanticsAction(SemanticsActions.RequestFocus) {
                        assertTrue(it())
                    }
                    cancelButton.assertIsFocused().performClick()

                    compose.waitUntil(5_000) {
                        compose.waitForIdle()
                        cancelEntered.count == 0L
                    }
                    waitText("Canceling request…")
                    compose
                        .onNodeWithText("Canceling request…")
                        .assertIsNotEnabled()
                        .assertIsFocused()
                    assertEquals(
                        1,
                        compose.onAllNodesWithText("Canceling request…").fetchSemanticsNodes().size,
                    )

                    releaseCancel.countDown()
                    compose.waitUntil(5_000) {
                        compose.waitForIdle()
                        firstSendEntered.count == 0L
                    }
                    waitText("Sending…")
                    compose.onNodeWithText("Sending…").assertIsNotEnabled().assertIsFocused()

                    releaseFirstSend.countDown()
                    waitEnabledText("Continue")
                    compose.onNodeWithText("Continue").assertIsFocused().performClick()

                    compose.waitUntil(5_000) {
                        compose.waitForIdle()
                        secondSendEntered.count == 0L
                    }
                    waitText("Sending…")
                    compose.onNodeWithText("Sending…").assertIsNotEnabled().assertIsFocused()
                    api.composer.disconnectSend = false
                    releaseSecondSend.countDown()
                    waitText("Follow-up sent")
                }
            }
        } finally {
            releaseCancel.countDown()
            releaseFirstSend.countDown()
            releaseSecondSend.countDown()
        }
    }

    private fun withApi(block: (BrowserUserActionFixture) -> Unit) =
        BrowserUserActionFixture().use(block)

    private fun withKeyboardMode(block: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            block()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    private fun renderCard(
        api: BrowserUserActionFixture,
        changes: Flow<ChatChanges> = emptyFlow(),
        history: MutableStateFlow<ConversationUiState>? = null,
        showOverlay: () -> Boolean = { true },
    ) = render(api, changes, history, showOverlay) { BrowserUserActionCard(browserInputRequest) }

    private fun openSheet(readyText: String) {
        waitText("Enter input")
        compose.onNodeWithText("Enter input").performClick()
        waitText(readyText)
    }

    private fun waitText(text: String) = waitMatcher(hasText(text))

    private fun waitEnabledText(text: String) = waitMatcher(hasText(text) and isEnabled())

    private fun waitMatcher(matcher: SemanticsMatcher) =
        compose.waitUntilAtLeastOneExists(matcher, 5_000)

    private fun emitThreadChange(changes: MutableSharedFlow<ChatChanges>) {
        assertTrue(
            changes.tryEmit(
                ChatChanges(browserUserActionThreads = setOf(browserInputRequest.threadId)),
            ),
        )
    }

    private fun assertStatusColor(label: String, role: (ColorScheme) -> Color) {
        waitText(label)
        assertThemeTextColor(label, role)
    }

    private fun assertThemeTextColor(label: String, role: (ColorScheme) -> Color) {
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            val colors = resolvePalette(OkouColorPalette.DEFAULT, isDark)
            compose
                .onNodeWithText(label, useUnmergedTree = true)
                .assertIsDisplayed()
                .assertTextColor(role(colors))
        }
    }

    private fun assertFollowupRevoked() {
        waitText("Follow-up revoked")
        compose.onNodeWithText("Follow-up revoked").assertIsDisplayed()
        compose.onNodeWithText("Check status").assertDoesNotExist()
        compose.onNodeWithText("Continue").assertDoesNotExist()
    }

    private fun triggerReadFailure(
        api: BrowserUserActionFixture,
        changes: MutableSharedFlow<ChatChanges>,
        model: () -> BrowserUserActionModel?,
    ) {
        val getsBefore = api.requests.count { it.method == "GET" }
        compose.runOnIdle { emitThreadChange(changes) }
        compose.waitUntil(5_000) {
            compose.runOnIdle {
                val entry = model()?.currentEntry(browserInputRequest)
                api.requests.count { it.method == "GET" } > getsBefore &&
                    entry != null &&
                    entry.operation == null &&
                    entry.problem == BrowserActionProblem.ReadFailed
            }
        }
    }

    private fun recreateOverlay(
        showOverlay: androidx.compose.runtime.MutableState<Boolean>,
        whileHidden: () -> Unit = {},
    ) {
        compose.runOnIdle { showOverlay.value = false }
        compose.waitForIdle()
        whileHidden()
        compose.runOnIdle { showOverlay.value = true }
        compose.waitForIdle()
    }

    private fun selectOption(
        index: Long,
        label: String,
        disabled: Boolean = false,
        selected: Boolean = false,
        empty: Boolean = false,
    ) =
        BrowserUserActionResponseFieldsItemControlOptionsItem(
            index,
            label,
            disabled,
            selected,
            empty,
        )

    private fun BrowserUserActionFixture.assertNoApply() =
        assertTrue(requests.none { it.path.orEmpty().endsWith("/apply") })

    private fun render(
        api: BrowserUserActionFixture,
        changes: Flow<ChatChanges> = emptyFlow(),
        history: MutableStateFlow<ConversationUiState>? = null,
        showOverlay: () -> Boolean = { true },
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
                    if (showOverlay()) ConversationCardOverlayHost(cards)
                }
            }
        }
    }
}
