package ai.okou.android.chat

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.BrowserUserActionColorMode as ColorMode
import ai.okou.android.chat.BrowserUserActionFieldKind as FieldKind
import ai.okou.android.chat.BrowserUserActionInputType as InputType
import ai.okou.android.chat.BrowserUserActionOption as SelectOption
import ai.okou.android.chat.BrowserUserActionState as ActionState
import ai.okou.android.jsonResponse
import ai.okou.android.resolvePalette
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
@Config(
    sdk = [35],
    application = BrowserTestApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp",
)
class BrowserUserActionCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val dark = mutableStateOf(false)

    private val validationError = "Enter a value that matches the website requirements."
    private val cardTag = "browser-user-action-card"
    private val sheetTag = "browser-input-sheet"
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
            render(api) { model ->
                if (visible.value) BrowserUserActionCard(browserInputRequest, model)
            }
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
            closeSheet()
            openSheet("Site password (required)")
            compose.onNodeWithContentDescription("Show password").assertIsDisplayed()
            compose
                .onNodeWithText("Fill & return")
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

            compose.onNodeWithText("Fill & return").assertIsEnabled().performClick()
            compose.onNode(hasSetTextAction() and fieldError).assertIsDisplayed()
            api.assertNoApply()

            name.performTextInput("da")
            compose.onNode(hasSetTextAction() and fieldError).assertDoesNotExist()
            agreement.performScrollTo()
            compose.onNodeWithText(validationError).performScrollTo().assertIsDisplayed()
            agreement.performClick().assertIsOn()
            compose.onNodeWithText("Fill & return").performClick()
            waitCardText("Follow-up sent")
            val applied =
                api.requests.single { it.path.orEmpty().endsWith("/apply") }.body.readUtf8()
            assertTrue(applied.contains(""""value":"Ada""""))
            assertTrue(applied.contains(""""checked":true"""))
        }
    }

    @Test
    fun applyFocusesFirstInvalidFieldAndUsesMultilineMinimumHeightForTextarea() =
        compose.withKeyboardInput {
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

                compose.onNodeWithText("Fill & return").performClick()
                notes.assertIsFocused()

                notes.performTextInput("Ready")
                compose.onNodeWithText("Fill & return").performClick()
                val agree = compose.onNodeWithText("Confirm notes (required)")
                agree.assertIsFocused()
                agree.performClick()

                compose.onNodeWithText("Fill & return").performClick()
                compose.onNodeWithText("Priority").assertIsFocused()
            }
        }

    @Test
    fun outlinedSelectionReturnsKeyboardFocusAndSwatchesExposeTheCurrentColor() =
        compose.withKeyboardInput {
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
                                        colorMode = ColorMode.OPAQUE_SRGB,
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
                api.jsonState(ActionState.SUCCEEDED)
            }
            releaseLatches(releaseApply) {
                renderCard(api)
                openSheet("Standard plan")
                compose
                    .onNode(hasText("Enter the requested details to continue.") and inSheet)
                    .assertIsDisplayed()
                compose.onNodeWithText("Legacy plan").assertIsNotEnabled()
                compose.onNodeWithText("Standard plan").performClick()
                compose.onNodeWithText("Fill & return").assertIsEnabled().performClick()
                assertTrue(applyEntered.await(5, TimeUnit.SECONDS))
                waitMatcher(hasText("Filling form…") and inSheet)
                releaseApply.countDown()
                waitCardText("Follow-up sent")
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
            }
        }
    }

    @Test
    fun revocationIsVisibleWhileTheFollowupPostIsStillWaitingForItsResponse() {
        withApi { api ->
            val action = browserInputResponse(state = ActionState.SUCCEEDED)
            api.response = action
            val sending = CountDownLatch(1)
            val reply = CompletableDeferred<Unit>()
            api.continuation.onSend = {
                sending.countDown()
                reply.await()
                api.continuation.recorded(it.threadId, it.actionId) ?: FollowupDelivery.Sent
            }
            val settled = CountDownLatch(1)
            render(api) { model ->
                LaunchedEffect(model) {
                    model.observe(browserInputRequest).first {
                        it?.followup == FollowupState.Revoked && it.operation == null
                    }
                    settled.countDown()
                }
                BrowserUserActionCard(browserInputRequest, model)
            }
            try {
                openDetails("Continue")
                compose.onNodeWithText("Continue").performClick()
                compose.waitUntil(5_000) {
                    compose.waitForIdle()
                    sending.count == 0L
                }
                api.continuation.setReceipt(
                    browserInputRequest.threadId,
                    action.callbackIds.success.clientEventId,
                    FollowupDelivery.Revoked,
                )
                assertFollowupRevoked()
            } finally {
                reply.complete(Unit)
            }
            // The transcript can update the label before the owner receives the HTTP response.
            compose.waitUntil(5_000) {
                compose.waitForIdle()
                settled.count == 0L
            }
            compose.onNodeWithText("Follow-up revoked").assertIsDisplayed()
            assertEquals(1, api.continuation.sends.size)
        }
    }

    @Test
    fun transcriptRevocationSettlesFailedBrowserFollowup() {
        withApi { api ->
            val action = browserInputResponse(state = ActionState.SUCCEEDED)
            api.response = action
            api.continuation.onSend = { throw ApiFailure.Network(IOException("Follow-up failed")) }
            renderCard(api)
            openDetails("Continue")
            compose.onNodeWithText("Continue").performClick()
            waitText("Couldn’t send the follow-up.")
            compose.onNodeWithText("Continue").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithText("Check status").assertDoesNotExist()
            compose.runOnIdle {
                api.continuation.setReceipt(
                    browserInputRequest.threadId,
                    action.callbackIds.cancellation.clientEventId,
                    FollowupDelivery.Revoked,
                )
            }
            compose.onNodeWithText("Continue").assertIsDisplayed()
            compose.runOnIdle {
                api.continuation.setReceipt(
                    browserInputRequest.threadId,
                    action.callbackIds.success.clientEventId,
                    FollowupDelivery.Revoked,
                )
            }
            assertFollowupRevoked()
            assertEquals(1, api.continuation.sends.size)
            assertTrue(api.requests.all { it.method == "GET" })
        }
    }

    @Test
    fun ordinaryReadFailureHasNoManualRetryAndRetainsActionsWhenKnown() {
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        withApi { api ->
            api.readFailure = MockResponse().setResponseCode(422)
            renderCard(api, changes)
            openDetails("Couldn’t check this request.")
            compose.onNodeWithText("Check status").assertDoesNotExist()
            compose.onNodeWithText("Done").performClick()

            api.readFailure = null
            emitThreadChange(changes)
            waitCardText("Waiting for your confirmation")

            api.readFailure = MockResponse().setResponseCode(422)
            emitThreadChange(changes)
            waitCardText("Couldn’t check this request.")
            openSheet("Cancel request")
            compose.onNodeWithText("Fill & return").assertIsEnabled()

            api.cancel = { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
            compose.onNodeWithText("Cancel request").performClick()
            waitCardText("Couldn’t update this request. Try again.")
            openSheet("Cancel request")
            compose.onNodeWithText("Fill & return").assertIsEnabled()
            closeSheet()

            api.readFailure = null
            api.response = api.response.copy(state = ActionState.APPLYING)
            emitThreadChange(changes)
            waitCardText("Filling form…")
            openDetails("Check status")
            compose.onNodeWithText("Fill & return").assertDoesNotExist()
            api.readFailure = MockResponse().setResponseCode(422)
            compose.onNodeWithText("Check status").performClick()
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
            openDetails("Couldn’t check this request.")
            assertThemeTextColor("Couldn’t check this request.") { it.onSurfaceVariant }
            compose.onNodeWithText("Done").performClick()

            api.readFailure = null
            api.cancel = { MockResponse().setResponseCode(429) }
            compose.runOnIdle { emitThreadChange(changes) }
            waitCardText("Waiting for your confirmation")
            openSheet("Cancel request")
            compose.onNodeWithText("Cancel request").performClick()
            waitCardText("Couldn’t update this request. Try again.")
            // Opening the form again starts it without the failure, which the card keeps until
            // then.
            openSheet("Cancel request")

            api.cancel = { MockResponse().setResponseCode(410) }
            compose.onNodeWithText("Cancel request").performClick()
            waitCardText("This browser input request expired.")
            openDetails("This browser input request expired.")
            assertThemeTextColor("This browser input request expired.") { it.onSurfaceVariant }
            compose.onNodeWithText("Check status").assertDoesNotExist()
        }
    }

    @Test
    fun sheetStatusColorsDistinguishReadFailuresFromValidationAndFileRejections() {
        withApi { api ->
            val action = browserInputResponse()
            val editor = BrowserActionEditor(BrowserInputForm(action))
            val entry = mutableStateOf(BrowserActionEntry(browserInputRequest, action, editor))
            render(api, showOverlay = { false }) { model ->
                BrowserUserActionSheet(entry.value, checkNotNull(entry.value.editor), model)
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
            api.response = browserInputResponse(state = ActionState.SUCCEEDED)
            api.continuation.onSend = { throw ApiFailure.Network(IOException("Follow-up failed")) }
            var model: BrowserUserActionModel? = null
            render(api, changes) { activeModel ->
                model = activeModel
                BrowserUserActionCard(browserInputRequest, activeModel)
            }
            openDetails("Values filled")
            compose.onNodeWithText("Continue").assertIsDisplayed().assertIsEnabled()

            // Refresh failure on SUCCEEDED (before followup) preserves "Values filled".
            api.readFailure = MockResponse().setResponseCode(422)
            triggerReadFailure(api, changes) { model }
            compose.onNodeWithText("Values filled").assertIsDisplayed()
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

            compose.onNodeWithText("Fill & return").assertIsEnabled().performClick()
            compose.waitForIdle()
            assertEquals(2, compose.onAllNodes(hasText(validationError)).fetchSemanticsNodes().size)
            api.assertNoApply()

            // Fix the first invalid field without resubmitting.
            compose.onAllNodes(hasSetTextAction())[0].performTextInput("valid value")
            compose.waitForIdle()
            assertEquals(1, compose.onAllNodes(hasText(validationError)).fetchSemanticsNodes().size)

            // Recreating the sheet keeps model-owned invalidFields visible without resubmitting
            // and scrolls to the remaining invalid last field.
            recreateOverlay(showOverlay) {
                compose.onNodeWithText(validationError).assertDoesNotExist()
            }
            compose.onNodeWithTag(sheetTag).assertIsDisplayed()
            compose.onNodeWithText("Final required field (required)").assertIsDisplayed()
            compose.onNodeWithText(validationError).assertIsDisplayed()
            api.assertNoApply()
        }
    }

    @Test
    fun openingSheetKeepsCardHeightAndUpdatesCheckboxValidationAtZeroMotion() {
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
                waitCardText("Waiting for your confirmation")
                val card = compose.onNodeWithTag(cardTag)
                val initialHeight = card.getUnclippedBoundsInRoot().run { bottom - top }

                openSheet("I agree (required)")
                assertEquals(initialHeight, card.getUnclippedBoundsInRoot().run { bottom - top })
                compose.onNodeWithText("Fill & return").performClick()
                compose.onNodeWithText(validationError).assertIsDisplayed()
                compose.onNodeWithText("I agree (required)").performClick().assertIsOn()
                compose.onNodeWithText(validationError).assertDoesNotExist()

                closeSheet()
                card.assertIsEnabled()
                assertEquals(initialHeight, card.getUnclippedBoundsInRoot().run { bottom - top })
            }
        } finally {
            Settings.Global.putString(resolver, setting, savedScale)
        }
    }

    @Test
    fun checkStatusSwapsToCheckingAndRetainsKeyboardFocus() = compose.withKeyboardInput {
        val checkEntered = CountDownLatch(1)
        val releaseCheck = CountDownLatch(1)
        withApi { api ->
            releaseLatches(releaseCheck) {
                api.response = browserInputResponse(state = ActionState.APPLYING)
                renderCard(api)
                openDetails("Check status")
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
                api.response = browserInputResponse(state = ActionState.SUCCEEDED)
                releaseCheck.countDown()
                waitEnabledText("Continue")
                compose.onNodeWithText("Continue").assertIsFocused()
            }
        }
    }

    @Test
    fun cancelingFromTheSheetReportsItsStateOnTheCardAndKeepsContinueFocused() =
        compose.withKeyboardInput {
            val cancelEntered = CountDownLatch(1)
            val releaseCancel = CountDownLatch(1)
            val firstSendEntered = CountDownLatch(1)
            val releaseFirstSend = CompletableDeferred<Unit>()
            val secondSendEntered = CountDownLatch(1)
            val releaseSecondSend = CompletableDeferred<Unit>()
            val failSend = AtomicBoolean(true)
            var sendAttempts = 0
            withApi { api ->
                releaseLatches(releaseCancel) {
                    try {
                        api.cancel = {
                            cancelEntered.countDown()
                            assertTrue(releaseCancel.await(5, TimeUnit.SECONDS))
                            api.jsonState(ActionState.CANCELLED)
                        }
                        api.continuation.onSend = {
                            if (++sendAttempts == 1) {
                                firstSendEntered.countDown()
                                releaseFirstSend.await()
                            } else {
                                secondSendEntered.countDown()
                                releaseSecondSend.await()
                            }
                            if (failSend.get())
                                throw ApiFailure.Network(IOException("Follow-up failed"))
                            FollowupDelivery.Sent
                        }
                        renderCard(api)
                        openSheet("Cancel request")
                        compose.onNodeWithText("Cancel request").performClick()
                        compose.waitUntil(5_000) {
                            compose.waitForIdle()
                            cancelEntered.count == 0L
                        }
                        waitCardText("Canceling request…")
                        compose.onNodeWithTag(sheetTag).assertDoesNotExist()

                        releaseCancel.countDown()
                        compose.waitUntil(5_000) {
                            compose.waitForIdle()
                            firstSendEntered.count == 0L
                        }
                        waitCardText("Sending…")

                        releaseFirstSend.complete(Unit)
                        waitCardText("Couldn’t send the follow-up.")
                        openDetails("Continue")
                        val continueButton = compose.onNodeWithText("Continue")
                        continueButton.performSemanticsAction(SemanticsActions.RequestFocus) {
                            assertTrue(it())
                        }
                        continueButton.assertIsFocused().performClick()

                        compose.waitUntil(5_000) {
                            compose.waitForIdle()
                            secondSendEntered.count == 0L
                        }
                        waitText("Sending…")
                        compose.onNodeWithText("Sending…").assertIsNotEnabled().assertIsFocused()
                        failSend.set(false)
                        releaseSecondSend.complete(Unit)
                        waitText("Follow-up sent")
                    } finally {
                        releaseFirstSend.complete(Unit)
                        releaseSecondSend.complete(Unit)
                    }
                }
            }
        }

    private fun withApi(block: (BrowserUserActionTestFixture) -> Unit) =
        BrowserUserActionTestFixture().use(block)

    private fun renderCard(
        api: BrowserUserActionTestFixture,
        changes: Flow<ChatChanges> = emptyFlow(),
        showOverlay: () -> Boolean = { true },
    ) =
        render(api, changes, showOverlay) { model ->
            BrowserUserActionCard(browserInputRequest, model)
        }

    private fun openSheet(readyText: String) {
        openCard()
        waitText(readyText)
        compose.onNodeWithTag(sheetTag).assertExists()
    }

    private fun openDetails(readyText: String) {
        openCard()
        waitMatcher(
            hasText(readyText) and hasAnyAncestor(hasTestTag("conversation_approval_sheet")),
        )
    }

    private fun openCard() {
        waitMatcher(hasTestTag(cardTag) and isEnabled())
        compose.onNodeWithTag(cardTag).performClick()
    }

    /** Leaves the form as a swipe or Back does: the request stays open. */
    private fun closeSheet() {
        compose.runOnUiThread {
            (checkNotNull(ShadowDialog.getLatestDialog()) as ComponentDialog)
                .onBackPressedDispatcher
                .onBackPressed()
        }
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag(sheetTag)).fetchSemanticsNodes().isEmpty()
        }
    }

    private fun waitCardText(text: String) =
        waitMatcher(hasTestTag(cardTag) and hasText(text, substring = true))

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
            // The card repeats the sheet's status under it.
            val inSheet = hasText(label) and hasAnyAncestor(isDialog())
            compose.onNode(inSheet).assertIsDisplayed()
            compose.onNode(inSheet, useUnmergedTree = true).assertTextColor(role(colors))
        }
    }

    private fun assertFollowupRevoked() {
        waitText("Follow-up revoked")
        compose.onNodeWithText("Follow-up revoked").assertIsDisplayed()
        compose.onNodeWithText("Check status").assertDoesNotExist()
        compose.onNodeWithText("Continue").assertDoesNotExist()
    }

    private fun triggerReadFailure(
        api: BrowserUserActionTestFixture,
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
        showOverlay: MutableState<Boolean>,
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
    ) = SelectOption(index, label, disabled, selected, empty)

    private fun BrowserUserActionTestFixture.assertNoApply() =
        assertTrue(requests.none { it.path.orEmpty().endsWith("/apply") })

    private fun render(
        api: BrowserUserActionTestFixture,
        changes: Flow<ChatChanges> = emptyFlow(),
        showOverlay: () -> Boolean = { true },
        content: @Composable (BrowserUserActionModel) -> Unit,
    ) {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val model = BrowserUserActionModel(api.service, api.continuation, {}, { throw it }, scope)
        scope.launch { changes.collect(model::onChatChanges) }
        compose.activity.lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_DESTROY) {
                    model.clear()
                    job.cancel()
                }
            },
        )
        compose.setContent {
            OkouTheme(dark = dark.value) {
                content(model)
                if (showOverlay()) {
                    val entry = model.activeEntry(browserInputRequest)
                    entry?.editor?.let { editor ->
                        BrowserUserActionSheet(entry, editor, model) {
                            model.dismiss(browserInputRequest)
                        }
                    }
                }
            }
        }
    }

    private val authThreadId = "10000000-0000-7000-8000-000000000001"
    private val otherAuthThreadId = "10000000-0000-7000-8000-000000000002"
    private val authorizationId = "11111111-1111-4111-8111-111111111111"
    private val browserToken = "vm0_browser_authorization_request_${"A".repeat(43)}"
    private val otherToken = "vm0_browser_authorization_request_${"B".repeat(43)}"

    @Test
    fun browserAppliesAndRetriesFailedContinuationWithSameIdempotentId() {
        BrowserHttpFixture().use { fixture ->
            val approvals = AtomicInteger()
            val approved = AtomicBoolean()
            val attempts = AtomicInteger()
            fixture.commandResponse = { request ->
                when {
                    request.path == "/api/browser/authorization-requests/$browserToken" ->
                        browserRequest(authThreadId, approved.get())
                    request.path == "/api/browser/authorization-requests/$browserToken/apply" -> {
                        assertEquals("POST", request.method)
                        assertEquals("{}", request.body.readUtf8())
                        approvals.incrementAndGet()
                        approved.set(true)
                        jsonResponse("""{"ok":true,"cloudBrowserEnabled":true}""")
                    }
                    else -> null
                }
            }
            val continuation =
                FakeBrowserContinuation(
                    onSend = {
                        if (attempts.incrementAndGet() == 1) {
                            throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
                        }
                        FollowupDelivery.Sent
                    },
                )
            renderAuthorization(
                fixture,
                listOf(BrowserAuthorizationTarget(browserToken, authThreadId, "Continue the task")),
                continuation,
            )
            compose.openAuthorization()
            compose.tapCardAction("Allow Cloud Browser", fromDialog = true)
            compose.waitForCardText("Access allowed. Couldn’t send the follow-up.")
            compose.onNodeWithText("Continue").assertIsEnabled()

            compose.tapCardAction("Continue", fromDialog = true)
            compose.waitForCardText("Follow-up sent")

            assertEquals(1, approvals.get())
            assertEquals(
                listOf(authorizationId, authorizationId),
                continuation.sends.map { it.actionId },
            )
            assertEquals(
                listOf(authorizationId, authorizationId),
                continuation.sends.map { it.sortEventId },
            )
            assertTrue(
                continuation.sends.all {
                    it.threadId == authThreadId && it.prompt == "Continue the task"
                },
            )
            compose.onNodeWithText("Allow Cloud Browser").assertDoesNotExist()
            compose.onNodeWithText("Continue").assertDoesNotExist()
        }
    }

    @Test
    fun browserChecksTheAuthoritativeChatAndCancellationDoesNotSubmit() {
        BrowserHttpFixture().use { fixture ->
            val writes = AtomicInteger()
            fixture.commandResponse = { request ->
                when {
                    request.method == "POST" &&
                        request.path?.startsWith("/api/browser/") == true -> {
                        writes.incrementAndGet()
                        httpStatusResponse(500)
                    }
                    request.path == "/api/browser/authorization-requests/$browserToken" ->
                        browserRequest(authThreadId, false)
                    request.path == "/api/browser/authorization-requests/$otherToken" ->
                        browserRequest(otherAuthThreadId, false)
                    else -> null
                }
            }
            renderAuthorization(
                fixture,
                listOf(
                    BrowserAuthorizationTarget(browserToken, authThreadId, null),
                    BrowserAuthorizationTarget(otherToken, authThreadId, null),
                ),
            )
            compose.waitForCardText("Action unavailable")
            compose.openAuthorization()
            compose.tapCardAction("Cancel request", fromDialog = true)
            compose.waitForCardText("Request canceled")
            compose.onNodeWithText("Allow Cloud Browser").assertDoesNotExist()
            assertEquals(0, writes.get())
        }
    }

    @Test
    fun failedBrowserReadRecoversOnForegroundAndReusesAllowForAFailedSubmission() {
        BrowserHttpFixture().use { fixture ->
            val reads = AtomicInteger()
            val writes = AtomicInteger()
            val approved = AtomicBoolean()
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            fixture.commandResponse = { request ->
                when (request.path) {
                    "/api/browser/authorization-requests/$browserToken" ->
                        if (reads.incrementAndGet() == 1) httpStatusResponse(400)
                        else browserRequest(authThreadId, approved.get())
                    "/api/browser/authorization-requests/$browserToken/apply" -> {
                        writes.incrementAndGet()
                        httpStatusResponse(400)
                    }
                    else -> null
                }
            }
            renderAuthorization(
                fixture,
                listOf(BrowserAuthorizationTarget(browserToken, authThreadId, null)),
                invalidations = changes,
            )
            compose.waitForCardText("Couldn’t check this Cloud Browser request.")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose.assertStatusColor(
                "Couldn’t check this Cloud Browser request.",
                colors.onSurfaceVariant,
            )
            compose.onNodeWithText("Try again").assertDoesNotExist()
            compose.reenterForeground()
            compose.waitForCardText("Waiting for your confirmation")
            compose.openAuthorization()
            compose.tapCardAction("Allow Cloud Browser", fromDialog = true)
            compose.waitForCardText("Couldn’t allow Cloud Browser access.")
            compose
                .onNode(
                    hasText("Couldn’t allow Cloud Browser access.") and hasAnyAncestor(isDialog()),
                    useUnmergedTree = true,
                )
                .assertTextColor(colors.error)
            compose.onNodeWithText("Check status").assertDoesNotExist()
            compose.onNodeWithText("Allow Cloud Browser").assertIsEnabled()

            compose.runOnIdle {
                approved.set(true)
                check(changes.tryEmit(ChatChanges(resync = true)))
            }
            compose.waitForCardText("Cloud Browser access allowed")
            compose.onNodeWithText("Allow Cloud Browser").assertDoesNotExist()
            assertEquals(1, writes.get())
        }
    }

    @Test
    fun browserResyncRecoversAnUnreadRequestAndOffersOnlyContinueAfterExternalApproval() {
        BrowserHttpFixture().use { fixture ->
            val readable = AtomicBoolean()
            val approved = AtomicBoolean()
            val writes = AtomicInteger()
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val continuation = FakeBrowserContinuation()
            fixture.commandResponse = { request ->
                when (request.path) {
                    "/api/browser/authorization-requests/$browserToken" ->
                        if (readable.get()) browserRequest(authThreadId, approved.get())
                        else httpStatusResponse(400)
                    "/api/browser/authorization-requests/$browserToken/apply" -> {
                        writes.incrementAndGet()
                        httpStatusResponse(400)
                    }
                    else -> null
                }
            }
            renderAuthorization(
                fixture,
                listOf(BrowserAuthorizationTarget(browserToken, authThreadId, "Continue the task")),
                continuation,
                invalidations = changes,
            )
            compose.waitForCardText("Couldn’t check this Cloud Browser request.")

            compose.runOnIdle {
                readable.set(true)
                check(changes.tryEmit(ChatChanges(resync = true)))
            }
            compose.waitForCardText("Waiting for your confirmation")
            compose.openAuthorization()
            compose.waitForCardText("Allow Cloud Browser")
            compose.onNodeWithText("Cancel request").assertIsEnabled()

            compose.runOnIdle {
                approved.set(true)
                check(changes.tryEmit(ChatChanges(resync = true)))
            }
            compose.waitForCardText("Cloud Browser access allowed")
            compose.onNodeWithText("Cancel request").assertDoesNotExist()
            assertTrue(continuation.sends.isEmpty())
            compose.tapCardAction("Continue", fromDialog = true)
            compose.waitForCardText("Follow-up sent")
            assertEquals(listOf(authorizationId), continuation.sends.map { it.actionId })
            assertEquals(0, writes.get())
        }
    }

    @Test
    fun historyReceiptReconcilesBrowserCardWithoutCompositionLocalReceipts() {
        BrowserHttpFixture().use { fixture ->
            val continuation = FakeBrowserContinuation()
            fixture.commandResponse = { request ->
                if (request.path == "/api/browser/authorization-requests/$browserToken") {
                    browserRequest(authThreadId, approved = true)
                } else null
            }
            renderAuthorization(
                fixture,
                listOf(BrowserAuthorizationTarget(browserToken, authThreadId, "Continue the task")),
                continuation,
            )
            compose.waitForCardText("Cloud Browser access allowed")
            compose.openAuthorization()
            compose.waitForCardText("Continue")

            compose.runOnIdle {
                continuation.setReceipt(authThreadId, authorizationId, FollowupDelivery.Sent)
            }
            compose.waitForCardText("Follow-up sent")
            compose.onNodeWithText("Continue").assertDoesNotExist()
        }
    }

    private fun ComposeTestRule.openAuthorization() {
        val card = hasTestTag("conversation_browser_authorization") and hasClickAction()
        waitUntilAtLeastOneExists(card and isEnabled(), 10_000)
        onNode(card).performClick()
    }

    private fun renderAuthorization(
        fixture: BrowserHttpFixture,
        requests: List<BrowserAuthorizationTarget>,
        continuation: ConversationActionContinuation = FakeBrowserContinuation(),
        invalidations: Flow<ChatChanges> = emptyFlow(),
    ) {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val model = BrowserAuthorizationModel(fixture.authorizations, continuation, {}, {}, scope)
        scope.launch { invalidations.collect(model::onChatChanges) }
        compose.activity.lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_DESTROY) job.cancel()
            },
        )
        compose.setContent {
            OkouTheme(dark = false) {
                Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                    for (request in requests) {
                        BrowserAuthorizationCard(request, model, Modifier.conversationFrame())
                    }
                }
            }
        }
    }

    private fun browserRequest(chatId: String, approved: Boolean): MockResponse {
        val completion = if (approved) "\"2026-12-08T00:00:00Z\"" else "null"
        return jsonResponse(
            """{"id":"$authorizationId","chatThreadId":"$chatId","expiresAt":"2026-12-08T01:00:00Z","completedAt":$completion,"cloudBrowserEnabled":$approved}""",
        )
    }
}
