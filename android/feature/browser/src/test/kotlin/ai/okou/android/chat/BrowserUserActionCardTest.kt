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
import android.os.Looper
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
import androidx.compose.ui.test.SemanticsNodeInteraction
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
import java.io.Closeable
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
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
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
            desc("Show password").performClick()
            desc("Hide password").assertIsDisplayed()
            compose.runOnIdle { visible.value = true }
            closeSheet()
            openSheet("Site password (required)")
            desc("Show password").assertIsDisplayed()
            text("Fill & return").assertIsDisplayed().assertIsEnabled().performClick()
            text(validationError).assertIsDisplayed()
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
                            optionalNotes(0 until 7, "extra") +
                            checkboxField("agreement", "I agree"),
                )
            renderCard(api)
            openSheet("Display name (required)")
            val name = compose.onAllNodes(hasSetTextAction())[0]
            val agreement = text("I agree (required)")
            val fieldError =
                SemanticsMatcher.expectValue(SemanticsProperties.Error, validationError)
            name.performTextInput("A")
            assertAbsent(validationError)
            agreement.performScrollTo().assertIsOff()
            text("Fill & return").assertIsEnabled().performClick()
            compose.onNode(hasSetTextAction() and fieldError).assertIsDisplayed()
            api.assertNoApply()
            name.performTextInput("da")
            compose.onNode(hasSetTextAction() and fieldError).assertDoesNotExist()
            agreement.performScrollTo()
            text(validationError).performScrollTo().assertIsDisplayed()
            agreement.performClick().assertIsOn()
            click("Fill & return")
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
                                checkboxField("agree", "Confirm notes"),
                                selectField(
                                    "tags",
                                    "Tags",
                                    listOf(
                                        selectOption(0L, "", empty = true),
                                        selectOption(1L, "Priority"),
                                    ),
                                    multiple = true,
                                    fingerprint = "b".repeat(64),
                                ),
                            ),
                    )
                renderCard(api)
                openSheet("Notes (required)")
                val notes = compose.onNode(hasSetTextAction())
                assertTrue(notes.getUnclippedBoundsInRoot().height >= 112.dp)
                click("Fill & return")
                notes.assertIsFocused()
                notes.performTextInput("Ready")
                click("Fill & return")
                val agree = text("Confirm notes (required)")
                agree.assertIsFocused().performClick()
                click("Fill & return")
                text("Priority").assertIsFocused()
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
                                selectField(
                                    "plan",
                                    "Plan",
                                    listOf(
                                        selectOption(0L, "Current plan", selected = true),
                                        selectOption(1L, "Unavailable plan", disabled = true),
                                        selectOption(2L, "New plan"),
                                    ),
                                ),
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
                val trigger = desc("Plan (required)")
                trigger.requestFocusAndAssert().performClick()
                val inMenu = hasAnyAncestor(hasTestTag("workspace_popup"))
                compose.onNode(hasText("Current plan") and inMenu).assertIsSelected()
                compose.onNode(hasText("Unavailable plan") and inMenu).assertIsNotEnabled()
                compose.onNode(hasText("New plan") and inMenu).performClick()
                trigger.assertIsFocused().assert(hasText("New plan"))
                val black = desc("Set color to #000000")
                val white = desc("Set color to #ffffff")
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
                            selectField(
                                "plans",
                                "Plans",
                                listOf(
                                    selectOption(
                                        0L,
                                        "Legacy plan",
                                        disabled = true,
                                        selected = true,
                                    ),
                                    selectOption(1L, "Standard plan"),
                                ),
                                multiple = true,
                            ),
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
                text("Legacy plan").assertIsNotEnabled()
                click("Standard plan")
                text("Fill & return").assertIsEnabled().performClick()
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
                click("Continue")
                waitLatch(sending)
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
            waitLatch(settled)
            text("Follow-up revoked").assertIsDisplayed()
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
            click("Continue")
            waitText("Couldn’t send the follow-up.")
            assertEnabled("Continue")
            assertAbsent("Check status")
            compose.runOnIdle {
                api.continuation.setReceipt(
                    browserInputRequest.threadId,
                    action.callbackIds.cancellation.clientEventId,
                    FollowupDelivery.Revoked,
                )
            }
            text("Continue").assertIsDisplayed()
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
            assertAbsent("Check status", "Fill & return")
            click("Done")
            api.readFailure = null
            emitThreadChange(changes)
            waitCardText("Waiting for your confirmation")
            api.readFailure = MockResponse().setResponseCode(422)
            emitThreadChange(changes)
            waitCardText("Couldn’t check this request.")
            openSheet("Cancel request")
            waitEnabledText("Fill & return")
            assertAbsent("Check status")
            assertEnabled("Fill & return", "Cancel request")
            api.cancel = { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
            click("Cancel request")
            waitCardText("Couldn’t update this request. Try again.")
            openSheet("Cancel request")
            waitEnabledText("Fill & return")
            assertAbsent("Check status")
            assertEnabled("Fill & return", "Cancel request")
            closeSheet()
            api.readFailure = null
            api.response = api.response.copy(state = ActionState.APPLYING)
            emitThreadChange(changes)
            waitCardText("Filling form…")
            openDetails("Check status")
            val checkStatus = hasText("Check status") and isEnabled()
            waitMatcher(checkStatus)
            assertAbsent("Fill & return")
            api.readFailure = MockResponse().setResponseCode(422)
            compose.onNode(checkStatus).performClick()
            waitText("Couldn’t check this request.")
            assertEnabled("Check status")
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
            click("Done")
            api.readFailure = null
            api.cancel = { MockResponse().setResponseCode(429) }
            compose.runOnIdle { emitThreadChange(changes) }
            waitCardText("Waiting for your confirmation")
            openSheet("Cancel request")
            click("Cancel request")
            waitCardText("Couldn’t update this request. Try again.")
            // Opening the form again starts it without the failure, which the card keeps until
            // then.
            openSheet("Cancel request")
            api.cancel = { MockResponse().setResponseCode(410) }
            click("Cancel request")
            waitCardText("This browser input request expired.")
            openDetails("This browser input request expired.")
            assertThemeTextColor("This browser input request expired.") { it.onSurfaceVariant }
            assertAbsent("Check status")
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
            assertEnabled("Continue")
            // Refresh failure on SUCCEEDED (before followup) preserves "Values filled".
            api.readFailure = MockResponse().setResponseCode(422)
            triggerReadFailure(api, changes) { model }
            text("Values filled").assertIsDisplayed()
            assertAbsent("Couldn’t check this request.")
            text("Continue").assertIsEnabled()
            // Followup failure takes precedence over ReadFailed as well.
            click("Continue")
            waitText("Couldn’t send the follow-up.")
            triggerReadFailure(api, changes) { model }
            text("Couldn’t send the follow-up.").assertIsDisplayed()
            assertAbsent("Couldn’t check this request.")
            text("Continue").assertIsEnabled()
        }
    }

    @Test
    fun recreatedSheetScrollsToNextStillInvalidFieldAfterFirstIsFixed() {
        withApi { api ->
            api.response =
                browserInputResponse(
                    fields =
                        listOf(browserInputField("field-0", label = "First field")) +
                            optionalNotes(1..10, "filler-") +
                            browserInputField("field-last", label = "Final required field"),
                )
            val showOverlay = mutableStateOf(true)
            renderCard(api, showOverlay = { showOverlay.value })
            openSheet("First field (required)")
            text("Fill & return").assertIsEnabled().performClick()
            compose.waitForIdle()
            assertEquals(2, compose.onAllNodes(hasText(validationError)).fetchSemanticsNodes().size)
            api.assertNoApply()
            // Fix the first invalid field without resubmitting.
            compose.onAllNodes(hasSetTextAction())[0].performTextInput("valid value")
            compose.waitForIdle()
            assertEquals(1, compose.onAllNodes(hasText(validationError)).fetchSemanticsNodes().size)
            // Recreating the sheet keeps model-owned invalidFields visible without resubmitting
            // and scrolls to the remaining invalid last field.
            recreateOverlay(showOverlay) { assertAbsent(validationError) }
            compose.onNodeWithTag(sheetTag).assertIsDisplayed()
            text("Final required field (required)").assertIsDisplayed()
            text(validationError).assertIsDisplayed()
            api.assertNoApply()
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
                val checkButton = text("Check status").requestFocusAndAssert()
                api.beforeRead = {
                    checkEntered.countDown()
                    assertTrue(releaseCheck.await(5, TimeUnit.SECONDS))
                }
                checkButton.performClick()
                assertTrue(checkEntered.await(5, TimeUnit.SECONDS))
                assertDisabledFocused("Checking…")
                api.response = browserInputResponse(state = ActionState.SUCCEEDED)
                releaseCheck.countDown()
                waitEnabledText("Continue")
                text("Continue").assertIsFocused()
            }
        }
    }

    private inner class CardScope : Closeable {
        private val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        var actionModel: BrowserUserActionModel? = null

        override fun close() {
            try {
                compose.runOnUiThread { actionModel?.clear() }
            } finally {
                job.cancel()
                compose.waitUntil("browser card cancellation to complete", 5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    job.isCompleted
                }
            }
        }
    }

    private fun <T : Closeable> T.useForCard(block: CardScope.(T) -> Unit) {
        use { api ->
            CardScope().use { owner ->
                compose.activityRule.scenario.use { owner.block(api) }
            }
        }
    }

    private fun withApi(block: CardScope.(BrowserUserActionTestFixture) -> Unit) =
        BrowserUserActionTestFixture().useForCard(block)

    private fun text(label: String) = compose.onNodeWithText(label)

    private fun desc(label: String) = compose.onNodeWithContentDescription(label)

    private fun click(label: String) = text(label).performClick()

    private fun CardScope.renderCard(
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

    private fun waitText(text: String) = waitMatcher(hasText(text))

    private fun waitEnabledText(text: String) = waitMatcher(hasText(text) and isEnabled())

    private fun waitMatcher(matcher: SemanticsMatcher) =
        compose.waitUntilAtLeastOneExists(matcher, 5_000)

    private fun waitLatch(latch: CountDownLatch) =
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            latch.count == 0L
        }

    private fun emitThreadChange(changes: MutableSharedFlow<ChatChanges>) {
        assertTrue(
            changes.tryEmit(
                ChatChanges(browserUserActionThreads = setOf(browserInputRequest.threadId)),
            ),
        )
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

    private fun assertAbsent(vararg labels: String) = labels.forEach {
        text(it).assertDoesNotExist()
    }

    private fun assertEnabled(vararg labels: String) = labels.forEach {
        text(it).assertIsDisplayed().assertIsEnabled()
    }

    private fun SemanticsNodeInteraction.requestFocusAndAssert() = apply {
        performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        assertIsFocused()
    }

    private fun assertDisabledFocused(label: String) {
        waitText(label)
        text(label).assertIsNotEnabled().assertIsFocused()
    }

    private fun checkboxField(key: String, label: String) =
        browserInputField(key, FieldKind.CHECKBOX, InputType.CHECKBOX, label = label) {
            it.copy(checked = false)
        }

    private fun selectField(
        key: String,
        label: String,
        options: List<SelectOption>,
        multiple: Boolean = false,
        fingerprint: String = "a".repeat(64),
    ) =
        browserInputField(
            key,
            FieldKind.SELECT,
            if (multiple) InputType.SELECT_MULTIPLE else InputType.SELECT_ONE,
            label = label,
        ) {
            it.copy(
                multiple = if (multiple) true else it.multiple,
                optionSetFingerprint = fingerprint,
                options = options,
            )
        }

    private fun optionalNotes(range: IntRange, prefix: String) = range.map {
        browserInputField("$prefix$it", required = false, label = "Optional note $it")
    }

    private fun assertFollowupRevoked() {
        waitText("Follow-up revoked")
        text("Follow-up revoked").assertIsDisplayed()
        assertAbsent("Check status", "Continue")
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

    private fun recreateOverlay(showOverlay: MutableState<Boolean>, whileHidden: () -> Unit = {}) {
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

    private fun CardScope.render(
        api: BrowserUserActionTestFixture,
        changes: Flow<ChatChanges> = emptyFlow(),
        showOverlay: () -> Boolean = { true },
        content: @Composable (BrowserUserActionModel) -> Unit,
    ) {
        val model = BrowserUserActionModel(api.service, api.continuation, {}, { throw it }, scope)
        actionModel = model
        scope.launch { changes.collect(model::onChatChanges) }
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
    private val authPath = "/api/browser/authorization-requests/$browserToken"

    @Test
    fun browserAppliesAndRetriesFailedContinuationWithSameIdempotentId() {
        val approvals = AtomicInteger()
        val approved = AtomicBoolean()
        val attempts = AtomicInteger()
        val continuation =
            FakeBrowserContinuation(
                onSend = {
                    if (attempts.incrementAndGet() == 1) {
                        throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
                    }
                    FollowupDelivery.Sent
                },
            )
        withAuthCard(
            continuation = continuation,
            respond = { request ->
                when (request.path) {
                    authPath -> browserRequest(authThreadId, approved.get())
                    "$authPath/apply" -> {
                        assertEquals("POST", request.method)
                        assertEquals("{}", request.body.readUtf8())
                        approvals.incrementAndGet()
                        approved.set(true)
                        jsonResponse("""{"ok":true,"cloudBrowserEnabled":true}""")
                    }
                    else -> null
                }
            },
        ) {
            compose.openAuthorization()
            compose.tapCardAction("Allow Cloud Browser", fromDialog = true)
            compose.waitForCardText("Access allowed. Couldn’t send the follow-up.")
            text("Continue").assertIsEnabled()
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
            assertAbsent("Allow Cloud Browser", "Continue")
        }
    }

    @Test
    fun browserChecksTheAuthoritativeChatAndCancellationDoesNotSubmit() {
        val writes = AtomicInteger()
        withAuthCard(
            targets = listOf(authTarget(prompt = null), authTarget(otherToken, prompt = null)),
            respond = { request ->
                when {
                    request.method == "POST" &&
                        request.path?.startsWith("/api/browser/") == true -> {
                        writes.incrementAndGet()
                        httpStatusResponse(500)
                    }
                    request.path == authPath -> browserRequest(authThreadId, false)
                    request.path == "/api/browser/authorization-requests/$otherToken" ->
                        browserRequest(otherAuthThreadId, false)
                    else -> null
                }
            },
        ) {
            compose.waitForCardText("Action unavailable")
            compose.openAuthorization()
            compose.tapCardAction("Cancel request", fromDialog = true)
            compose.waitForCardText("Request canceled")
            assertAbsent("Allow Cloud Browser")
            assertEquals(0, writes.get())
        }
    }

    @Test
    fun failedBrowserReadRecoversOnForegroundAndReusesAllowForAFailedSubmission() {
        val reads = AtomicInteger()
        val writes = AtomicInteger()
        val approved = AtomicBoolean()
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        withAuthCard(
            targets = listOf(authTarget(prompt = null)),
            invalidations = changes,
            respond = { request ->
                when (request.path) {
                    authPath ->
                        if (reads.incrementAndGet() == 1) httpStatusResponse(400)
                        else browserRequest(authThreadId, approved.get())
                    "$authPath/apply" -> {
                        writes.incrementAndGet()
                        httpStatusResponse(400)
                    }
                    else -> null
                }
            },
        ) {
            compose.waitForCardText("Couldn’t check this Cloud Browser request.")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose.assertStatusColor(
                "Couldn’t check this Cloud Browser request.",
                colors.onSurfaceVariant,
            )
            assertAbsent("Try again")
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
            assertAbsent("Check status")
            text("Allow Cloud Browser").assertIsEnabled()
            emitResync(changes) { approved.set(true) }
            compose.waitForCardText("Cloud Browser access allowed")
            assertAbsent("Allow Cloud Browser")
            assertEquals(1, writes.get())
        }
    }

    @Test
    fun browserResyncRecoversAnUnreadRequestAndOffersOnlyContinueAfterExternalApproval() {
        val readable = AtomicBoolean()
        val approved = AtomicBoolean()
        val writes = AtomicInteger()
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        withAuthCard(
            invalidations = changes,
            respond = { request ->
                when (request.path) {
                    authPath ->
                        if (readable.get()) browserRequest(authThreadId, approved.get())
                        else httpStatusResponse(400)
                    "$authPath/apply" -> {
                        writes.incrementAndGet()
                        httpStatusResponse(400)
                    }
                    else -> null
                }
            },
        ) { continuation ->
            compose.waitForCardText("Couldn’t check this Cloud Browser request.")
            emitResync(changes) { readable.set(true) }
            compose.waitForCardText("Waiting for your confirmation")
            compose.openAuthorization()
            compose.waitForCardText("Allow Cloud Browser")
            text("Cancel request").assertIsEnabled()
            emitResync(changes) { approved.set(true) }
            compose.waitForCardText("Cloud Browser access allowed")
            assertAbsent("Cancel request")
            assertTrue(continuation.sends.isEmpty())
            compose.tapCardAction("Continue", fromDialog = true)
            compose.waitForCardText("Follow-up sent")
            assertEquals(listOf(authorizationId), continuation.sends.map { it.actionId })
            assertEquals(0, writes.get())
        }
    }

    @Test
    fun historyReceiptReconcilesBrowserCardWithoutCompositionLocalReceipts() {
        withAuthCard(
            respond = { request ->
                if (request.path == authPath) browserRequest(authThreadId, approved = true)
                else null
            },
        ) { continuation ->
            compose.waitForCardText("Cloud Browser access allowed")
            compose.openAuthorization()
            compose.waitForCardText("Continue")
            compose.runOnIdle {
                continuation.setReceipt(authThreadId, authorizationId, FollowupDelivery.Sent)
            }
            compose.waitForCardText("Follow-up sent")
            assertAbsent("Continue")
        }
    }

    private fun authTarget(token: String = browserToken, prompt: String? = "Continue the task") =
        BrowserAuthorizationTarget(token, authThreadId, prompt)

    private fun emitResync(changes: MutableSharedFlow<ChatChanges>, update: () -> Unit = {}) {
        compose.runOnIdle {
            update()
            check(changes.tryEmit(ChatChanges(resync = true)))
        }
    }

    private fun withAuthCard(
        targets: List<BrowserAuthorizationTarget> = listOf(authTarget()),
        continuation: FakeBrowserContinuation = FakeBrowserContinuation(),
        invalidations: Flow<ChatChanges> = emptyFlow(),
        respond: (RecordedRequest) -> MockResponse?,
        block: (FakeBrowserContinuation) -> Unit,
    ) {
        BrowserHttpFixture(respond).useForCard { fixture ->
            val model =
                BrowserAuthorizationModel(fixture.authorizations, continuation, {}, {}, scope)
            scope.launch { invalidations.collect(model::onChatChanges) }
            compose.setContent {
                OkouTheme(dark = false) {
                    Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                        for (request in targets) {
                            BrowserAuthorizationCard(request, model, Modifier.conversationFrame())
                        }
                    }
                }
            }
            block(continuation)
        }
    }

    private fun browserRequest(chatId: String, approved: Boolean): MockResponse {
        val completion = if (approved) "\"2026-12-08T00:00:00Z\"" else "null"
        return jsonResponse(
            """{"id":"$authorizationId","chatThreadId":"$chatId","expiresAt":"2026-12-08T01:00:00Z","completedAt":$completion,"cloudBrowserEnabled":$approved}""",
        )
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
                    browserInputResponse(fields = listOf(checkboxField("agreement", "I agree")))
                renderCard(api)
                waitCardText("Waiting for your confirmation")
                val card = compose.onNodeWithTag(cardTag)
                val initialHeight = card.getUnclippedBoundsInRoot().height
                openSheet("I agree (required)")
                assertEquals(initialHeight, card.getUnclippedBoundsInRoot().height)
                click("Fill & return")
                text(validationError).assertIsDisplayed()
                click("I agree (required)").assertIsOn()
                assertAbsent(validationError)
                closeSheet()
                card.assertIsEnabled()
                assertEquals(initialHeight, card.getUnclippedBoundsInRoot().height)
            }
        } finally {
            Settings.Global.putString(resolver, setting, savedScale)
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
                        click("Cancel request")
                        waitLatch(cancelEntered)
                        waitCardText("Canceling request…")
                        compose.onNodeWithTag(sheetTag).assertDoesNotExist()
                        releaseCancel.countDown()
                        waitLatch(firstSendEntered)
                        waitCardText("Sending…")
                        releaseFirstSend.complete(Unit)
                        waitCardText("Couldn’t send the follow-up.")
                        openDetails("Continue")
                        text("Continue").requestFocusAndAssert().performClick()
                        waitLatch(secondSendEntered)
                        assertDisabledFocused("Sending…")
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

    private fun openDetails(readyText: String) {
        openCard()
        waitMatcher(
            hasText(readyText) and hasAnyAncestor(hasTestTag("conversation_approval_sheet")),
        )
    }

    private fun openCard() {
        // A card that is still loading has no action, which also counts as enabled.
        waitMatcher(hasTestTag(cardTag) and hasClickAction() and isEnabled())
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

    private fun ComposeTestRule.openAuthorization() {
        val card = hasTestTag("conversation_browser_authorization") and hasClickAction()
        waitUntilAtLeastOneExists(card and isEnabled(), 10_000)
        onNode(card).performClick()
    }
}
