package ai.okou.android.instructions

import ai.okou.android.*
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatChanges
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.statusandfeedback.OkouEmptyStateDefaults
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.preferences.MemberTheme
import android.content.Intent
import android.util.TypedValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowDialog

class InstructionsApplication : TestOkouApplication() {
    lateinit var fixture: InstructionsApiFixture
    lateinit var draftDirectory: java.io.File
    val readGate = CountDownLatch(1)

    override fun onCreate() {
        fixture = InstructionsApiFixture()
        fixture.beforeRead = { readGate.await() }
        instructionsService = fixture.service
        draftDirectory = Files.createTempDirectory("instructions-ui-").toFile()
        instructionsStore = PersonalInstructionsDraftStore(this, draftDirectory)
        super.onCreate()
    }
}

@Config(sdk = [35], qualifiers = "en-rUS", application = InstructionsApplication::class)
internal class PersonalInstructionsSettingsTest : MainActivityFixture() {
    private var editorJob: Job? = null

    @Test
    fun twoAuthorizedActivitiesShareEditsAndTheFrozenSaveTransaction() {
        val currentApp = app
        var other: ActivityScenario<MainActivity>? = null
        var otherJob: Job? = null
        runWithCleanups(
            { other?.close() },
            { runBlocking { withTimeout(10_000) { otherJob?.join() } } },
        ) {
            desc("Chats").assertExists()
            val firstSession = compose.activity.sessionModel()
            val first = checkNotNull(firstSession.uiState.value.ready).instructions
            editorJob = first.viewModelScope.coroutineContext[Job]
            var secondSession: SessionModel? = null
            val launched =
                ActivityScenario.launch<MainActivity>(
                        Intent(currentApp, MainActivity::class.java)
                            .addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK,
                            ),
                    )
                    .also { other = it }
            compose.waitUntil(10_000) {
                launched.onActivity { secondSession = it.sessionModel() }
                secondSession?.uiState?.value?.ready != null
            }
            val session = checkNotNull(secondSession)
            val second = checkNotNull(session.uiState.value.ready).instructions
            otherJob = second.viewModelScope.coroutineContext[Job]
            assertNotSame(firstSession, session)
            assertTrue(firstSession.isPresentationCurrent(firstSession.uiState.value.generation))
            assertTrue(session.isPresentationCurrent(session.uiState.value.generation))
            compose.runOnIdle {
                first.open()
                second.open()
            }
            currentApp.readGate.signalAndAwait { awaitPhase(first, InstructionsPhase.Ready) }
            compose.runOnIdle {
                first.edit("Draft from first Activity")
                assertEquals("Draft from first Activity", second.uiState.value.content)
                second.edit("Latest accepted draft")
                first.save()
                second.edit("Cannot replace a frozen save")
                second.save()
                assertFalse(second.uiState.value.canEdit)
                assertEquals("Latest accepted draft", first.uiState.value.content)
            }
            awaitState(second) { it.phase == InstructionsPhase.Ready && it.draft == null }
            assertEquals("Latest accepted draft", currentApp.fixture.saved.content)
            assertEquals(1, requestCount("PUT"))
            launched.close()
            compose.runOnIdle {
                assertTrue(first.uiState.value.canEdit)
                first.edit("Keep editing after the other Activity closes")
            }
            awaitState(first) { !it.persisting }
            val restored = runBlocking {
                currentApp.instructionsDrafts.load(
                    checkNotNull(firstSession.uiState.value.ready).identity,
                )
            }
            val expectedText = "Keep editing after the other Activity closes"
            assertEquals(expectedText, first.uiState.value.content)
            assertEquals(null, restored.draft)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w240dp-h200dp", fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortSettingsWindowAllowsEditingAndSavingAtLargeType() = assertShortEditor(208.dp)

    @Test
    @Config(qualifiers = "en-rUS-w820dp-h200dp", fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortWideSettingsWindowUsesAvailableWidth() = assertShortEditor(788.dp)

    private fun assertShortEditor(editorWidth: Dp) {
        assertFontScale(2f)
        openInstructionsSettings(clickViaSemantics = true)
        text("Cancel").assertExists()
        val editor = currentModel()
        app.readGate.signalAndAwait { awaitState(editor) { !it.busy } }
        assertEquals(InstructionsPhase.Ready, editor.uiState.value.phase)
        tag("instructions_editor")
            .scrollAndAssertDisplayed()
            .assertWidthIsEqualTo(editorWidth)
            .performTextReplacement("Short window draft")
        val save = text("Save")
        if (!save.isDisplayed()) save.performScrollTo()
        save.assertIsDisplayed().clickAndExpect { awaitState(editor) { it.draft == null } }
        assertEquals("Short window draft", app.fixture.saved.content)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp-night")
    fun returningToSystemRestoresTheDarkEditorAndKeepsItsDraftAndSelection() {
        openInstructionsSettings()
        val model = currentModel()
        app.readGate.signalAndAwait { awaitPhase(model, InstructionsPhase.Ready) }
        val preferences = onIdle {
            checkNotNull(compose.activity.sessionModel().uiState.value.ready).preferences
        }
        val window = onIdle { checkNotNull(ShadowDialog.getLatestDialog().window) }
        fun assertEditorTheme(light: Boolean) = onIdle {
            assertSame(window, ShadowDialog.getLatestDialog().window)
            val value = TypedValue()
            assertTrue(
                window.context.theme.resolveAttribute(android.R.attr.isLightTheme, value, true),
            )
            assertEquals(light, value.data != 0)
        }

        assertEditorTheme(light = false)
        onIdle { preferences.selectTheme(MemberTheme.LIGHT) }
        assertEditorTheme(light = true)
        val input = tag("instructions_editor")
        val selection = TextRange(0, 4)
        input.scrollAndClick().performTextReplacement("Keep this draft")
        input.performTextInputSelection(selection)
        assertFocusedSelection(input, selection)

        // Robolectric shares Activity and Application resources. Restore the device night
        // mode that AppCompat reads from the Application when switching back to System.
        withQualifiers("+night") {
            assertEditorTheme(light = true)
            onIdle { preferences.selectTheme(MemberTheme.SYSTEM) }
            assertEditorTheme(light = false)
            assertEquals("Keep this draft", input.editableText())
            assertFocusedSelection(input, selection)
        }
    }

    @Test
    fun loadingLeavesSettingsUsableAndBackgroundUpdatesPreserveSelectionAndSave() {
        openInstructionsSettings(verifyDisplayMode = true)
        waitDesc("Loading Personal instructions…")
        val model = currentModel()
        app.readGate.signalAndAwait { awaitPhase(model, InstructionsPhase.Ready) }
        val input = tag("instructions_editor")
        val save = text("Save")
        val saved = checkNotNull(model.uiState.value.saved).content
        save.assertIsNotEnabled()
        input.scrollAndClick()
        input.replaceTextAndExpect(saved + " ") { save.assertIsEnabled() }
        input.replaceTextAndExpect(saved) { save.assertIsNotEnabled() }
        input.performTextInputSelection(TextRange.Zero)
        input.performSemanticsAction(SemanticsActions.SetText) { setText ->
            assertTrue(setText(AnnotatedString("Temporary input")))
            assertTrue(setText(AnnotatedString(saved)))
        }
        input.assertTextEquals(saved)
        save.assertIsNotEnabled()
        input.performTextReplacement("$saved\u0000")
        val invalidMessage = str(SettingsR.string.instructions_invalid)
        text(invalidMessage).assertExists()
        assertEquals(invalidMessage, input.fetchSemanticsNode().config[SemanticsProperties.Error])
        save.assertIsNotEnabled()
        input.performScrollTo().performTextReplacement("Keep **my** 中文 👋 draft")
        compose.waitUntil(10_000) {
            input.textLayoutResult().layoutInput.text.spanStyles.any {
                it.item.fontWeight == FontWeight.Bold
            }
        }
        input.performTextInputSelection(TextRange(5, 8))
        assertFocusedSelection(input, TextRange(5, 8))
        app.fixture.externalEdit("Changed on Web")
        (app.realtimeService as TestRealtimeService).invalidate(
            ChatChanges(personalInstructions = true),
        )
        awaitState(model) { !it.busy && it.saved?.content == "Changed on Web" }
        assertEquals("Keep **my** 中文 👋 draft", input.editableText())
        assertEquals(TextRange(5, 8), input.selectionRange())
        save.assertIsEnabled()
        assertEquals(0, requestCount("PUT"))
        val discard = node(hasText("Discard changes") and hasClickAction())
        text("Cancel").performClick()
        discard.assertIsDisplayed().clickAndExpect { assertMissing(input) }
        compose.runOnIdle { assertEquals("Changed on Web", model.uiState.value.content) }
        openInstructionsRow()
        awaitPhase(model, InstructionsPhase.Ready)
        input.assertTextEquals("Changed on Web")
        input.performScrollTo().performTextClearance()
        assertEquals("", input.editableText())
        app.fixture.disconnectSave = true
        val markdown = "**Accepted** despite lost response"
        input.performScrollTo().performTextReplacement(markdown)
        input.performTextInputSelection(TextRange(2, 9))
        val cancel = text("Cancel")
        save.performScrollTo()
        val idleSaveBounds = save.bounds()
        val idleCancelBounds = cancel.bounds()
        val idleEditorBounds = input.bounds()
        fun assertLayoutUnchanged(primary: SemanticsNodeInteraction) {
            assertEquals(idleSaveBounds, primary.bounds())
            assertEquals(idleCancelBounds, cancel.bounds())
            assertEquals(idleEditorBounds, input.bounds())
        }
        val readCount = requestCount("GET")
        holdSave {
            save.performClick()
            val pending = stringNode(UiR.string.settings_saving)
            pending.assertIsDisplayed().assertIsNotEnabled()
            assertLayoutUnchanged(pending)
            cancel.assertIsNotEnabled()
        }
        awaitState(model) { it.saveRejected }
        val failed = stringNode(UiR.string.chat_rename_save_failed, unmerged = true)
        failed.assertIsDisplayed()
        save.assertIsEnabled()
        cancel.assertIsEnabled()
        assertTrue(failed.bounds().bottom <= idleSaveBounds.top)
        assertLayoutUnchanged(save)
        assertEquals(markdown, input.editableText())
        assertEquals(TextRange(2, 9), input.selectionRange())
        assertEquals(readCount, requestCount("GET"))
        assertEquals(1, requestCount("PUT"))
        app.fixture.disconnectSave = false
        save.performClick()
        awaitState(model) { it.phase == InstructionsPhase.Ready && it.draft == null }
        assertEquals(markdown, app.fixture.saved.content)
        assertEquals(readCount + 1, requestCount("GET"))
        assertEquals(1, requestCount("PUT"))
        assertMissing(input)
        openInstructionsRow()
        awaitPhase(model, InstructionsPhase.Ready)
        val savedElsewhere = "Text written elsewhere after a rejected save"
        app.fixture.rejectSave = true
        input.performScrollTo().performTextReplacement(savedElsewhere)
        save.performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        awaitState(model) { it.saveRejected }
        cancel.clickAndExpect { discard.assertIsDisplayed() }
        app.fixture.externalEdit(savedElsewhere)
        refresh(model)
        awaitState(model) { it.saved?.content == savedElsewhere }
        assertMissing(discard)
        input.assertTextEquals(savedElsewhere)
        save.assertIsNotEnabled()
        val large = "Personal instructions 👋 ".repeat(5_000)
        input.scrollAndClick().performTextReplacement(large)
        input.performTextInputSelection(TextRange(13))
        save.performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        val rejected = stringNode(UiR.string.chat_rename_save_failed, unmerged = true)
        awaitState(model) { it.saveRejected }
        rejected.assertExists()
        assertTrue(rejected.bounds().bottom <= save.bounds().top)
        input.assertIsFocused()
        val requestCount = app.fixture.requests.size
        // Recreation also verifies the shared whole-Activity saved-state budget.
        recreate()
        awaitPhase(model, InstructionsPhase.Ready)
        assertFocusedSelection(input, TextRange(13))
        rejected.assertExists()
        assertEquals(requestCount, app.fixture.requests.size)
        assertEquals(large, input.editableText())
        compose.pressBackAndExpect { discard.assertIsDisplayed() }
        compose.pressBackAndExpect { assertMissing(discard) }
        assertFocusedSelection(input, TextRange(13))
        text("Cancel").clickAndExpect { discard.assertIsDisplayed() }
        text("Keep editing").clickAndExpect { assertMissing(discard) }
        assertFocusedSelection(input, TextRange(13))
        compose.pressSystemBack()
        discard.clickAndExpect { assertMissing(input) }
        text("Appearance").assertExists()
        clickBackAndExpect { desc("Chats").assertExists() }
    }

    @Test
    fun losingAccessRetiresDiscardAndLetsTheUnavailablePanelClose() {
        openInstructionsSettings()
        val model = currentModel()
        app.readGate.signalAndAwait { awaitPhase(model, InstructionsPhase.Ready) }
        val input = tag("instructions_editor")
        input.performScrollTo().performTextReplacement("Local draft")
        text("Cancel").clickAndExpect { text("Keep editing").assertIsDisplayed() }
        app.fixture.denied = true
        refresh(model)
        awaitRead(model, InstructionsRead.Unavailable)
        assertMissing(input, text("Keep editing"))
        stringNode(SettingsR.string.instructions_unavailable).assertIsDisplayed()
        compose.pressBackAndExpect {
            assertMissing(tag("personal_instructions"), text("Keep editing"))
        }
        text("Appearance").assertExists()
    }

    @Test
    fun aFailedColdReadUsesItsReservedSpaceAndABackgroundFailureKeepsTheEditor() {
        openInstructionsSettings()
        val placeholder = desc("Loading Personal instructions…")
        val save = text("Save")
        val cancel = text("Cancel")
        waitDesc("Loading Personal instructions…")
        val initialSave = save.bounds()
        val initialCancel = cancel.bounds()
        val model = currentModel()
        app.fixture.rejectRead = true
        app.readGate.signalAndAwait { awaitRead(model, InstructionsRead.Failed) }
        val failureNode =
            stringNode(UiR.string.chat_list_first_load_failed)
                .assertIsDisplayed()
                .assertTextEquals(str(UiR.string.chat_list_first_load_failed))
        val failureStyle = failureNode.textLayoutResult().layoutInput.style
        // A failed read titles itself as the shared empty state does (iOS Body, medium).
        val sharedTitle = readWithOkouType { OkouEmptyStateDefaults.titleStyle }
        assertEquals(sharedTitle.fontSize, failureStyle.fontSize)
        assertEquals(sharedTitle.lineHeight, failureStyle.lineHeight)
        assertEquals(sharedTitle.letterSpacing, failureStyle.letterSpacing)
        assertEquals(FontWeight.Medium, failureStyle.fontWeight)
        assertMissing(placeholder)
        save.assertIsNotEnabled()
        assertEquals(initialSave, save.bounds())
        assertEquals(initialCancel, cancel.bounds())
        assertEquals(3, requestCount("GET"))
        recreate()
        failureNode.assertIsDisplayed()
        assertEquals(3, requestCount("GET"))
        app.fixture.rejectRead = false
        refresh(model)
        awaitRead(model, InstructionsRead.Ready)
        val input = tag("instructions_editor")
        input.assertTextEquals(app.fixture.saved.content)
        assertEquals(initialSave, save.bounds())
        input.performTextReplacement("Keep editing when the read fails")
        val initialEditor = input.bounds()
        app.fixture.rejectRead = true
        refresh(model)
        awaitRead(model, InstructionsRead.RefreshFailed)
        val feedback = stringNode(SettingsR.string.instructions_refresh_failed)
        feedback.assertIsDisplayed()
        val snackbarBounds = feedback.bounds()
        val diagnostic = "Refresh feedback $snackbarBounds stays above Save $initialSave"
        assertTrue(diagnostic, snackbarBounds.bottom <= initialSave.top)
        input.assertTextEquals("Keep editing when the read fails")
        save.assertIsEnabled()
        assertEquals(initialEditor, input.bounds())
        assertEquals(initialSave, save.bounds())
        advanceAndExpect(5_500L) { assertMissing(feedback) }
        val reads = requestCount("GET")
        app.fixture.rejectSave = true
        holdSave {
            save.clickAndExpect { stringNode(UiR.string.settings_saving).assertExists() }
        }
        awaitState(model) { it.saveRejected }
        stringNode(UiR.string.chat_rename_save_failed).assertExists()
        assertMissing(feedback)
        assertEquals(reads, requestCount("GET"))
    }

    @Test
    fun refreshFailureAnnouncesOnceAcrossWindowTransitionsAndReannouncesOnNextRound() {
        openInstructionsSettings()
        val model = currentModel()
        app.readGate.signalAndAwait { awaitRead(model, InstructionsRead.Ready) }
        app.fixture.rejectRead = true
        refresh(model)
        awaitRead(model, InstructionsRead.RefreshFailed)
        val feedback = stringNode(SettingsR.string.instructions_refresh_failed)
        feedback.assertIsDisplayed()
        advanceAndExpect(5_500L) { assertMissing(feedback) }
        val readsBeforeResize = requestCount("GET")
        withQualifiers("en-rUS-w900dp-h800dp", recreate = { recreate() }) {
            awaitState(model) { it.read == InstructionsRead.RefreshFailed }
            tag("instructions_editor").assertIsDisplayed()
            assertMissing(feedback)
            assertEquals(readsBeforeResize, requestCount("GET"))
            refresh(model)
            waitIdle {
                requestCount("GET") > readsBeforeResize &&
                    !model.uiState.value.busy &&
                    model.uiState.value.read == InstructionsRead.RefreshFailed
            }
            feedback.assertIsDisplayed()
            advanceAndExpect(5_500L) { assertMissing(feedback) }
            val backgroundGate = CountDownLatch(1)
            val reopenGate = CountDownLatch(1)
            try {
                releaseLatches(backgroundGate, reopenGate) {
                    app.fixture.beforeRead = { backgroundGate.await() }
                    refresh(model)
                    text("Cancel").clickAndExpect { assertMissing(tag("instructions_editor")) }
                    backgroundGate.countDown()
                    awaitRead(model, InstructionsRead.RefreshFailed)
                    app.fixture.beforeRead = { reopenGate.await() }
                    openInstructionsRow()
                    tag("instructions_editor").assertIsDisplayed()
                    assertMissing(feedback)
                }
            } finally {
                app.fixture.beforeRead = {}
            }
        }
    }

    @After
    fun closeActualOwners() {
        val currentApp = app
        runAllCleanups(
            { currentApp.readGate.countDown() },
            { compose.activityRule.scenario.close() },
            { runBlocking { withTimeout(10_000) { editorJob?.join() } } },
            { runBlocking { checkNotNull(currentApp.instructionsStore).close() } },
            { currentApp.fixture.close() },
            { check(currentApp.draftDirectory.deleteRecursively()) },
        )
    }

    private val app
        get() = compose.activity.application as InstructionsApplication

    private fun currentModel(): PersonalInstructionsModel = compose.runOnIdle {
        checkNotNull(compose.activity.sessionModel().uiState.value.ready).instructions.also {
            editorJob = it.viewModelScope.coroutineContext[Job]
        }
    }

    private fun openInstructionsRow(viaSemantics: Boolean = false) {
        val row = text("Personal instructions").performScrollTo()
        if (viaSemantics) row.assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        else row.performClick()
    }

    private fun openInstructionsSettings(
        verifyDisplayMode: Boolean = false,
        clickViaSemantics: Boolean = false,
    ) {
        desc("Chats").assertExists()
        compose.openChatListSettings()
        if (verifyDisplayMode) text("Appearance").assertExists()
        openInstructionsRow(clickViaSemantics)
    }

    private fun refresh(model: PersonalInstructionsModel) = compose.runOnIdle { model.refresh() }

    private fun assertFocusedSelection(input: SemanticsNodeInteraction, expected: TextRange) {
        input.assertIsFocused()
        assertEquals(expected, input.selectionRange())
    }

    private fun awaitState(
        model: PersonalInstructionsModel,
        condition: (PersonalInstructionsState) -> Boolean,
    ) = waitIdle { condition(model.uiState.value) }

    private fun awaitPhase(model: PersonalInstructionsModel, phase: InstructionsPhase) =
        awaitState(model) { it.phase == phase }

    private fun awaitRead(model: PersonalInstructionsModel, read: InstructionsRead) =
        awaitState(model) { !it.busy && it.read == read }

    private fun requestCount(method: String) = app.fixture.requests.count { it.method == method }

    private fun stringNode(resId: Int, unmerged: Boolean = false) =
        text(str(resId), useUnmergedTree = unmerged)

    private fun SemanticsNodeInteraction.editableText() =
        fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun holdSave(block: () -> Unit) {
        val gate = CountDownLatch(1)
        app.fixture.beforeSave = { gate.await() }
        releaseLatches(gate, block = block)
    }

    /** Reads a theme-dependent value under the app's type, outside the activity's composition. */
    private fun <T> readWithOkouType(read: @Composable () -> T): T {
        var value: T? = null
        val recomposer = Recomposer(EmptyCoroutineContext)
        val composition = Composition(NoNodeApplier(), recomposer)
        try {
            composition.setContent { MaterialTheme(typography = OkouTypography) { value = read() } }
        } finally {
            composition.dispose()
            recomposer.cancel()
        }
        return checkNotNull(value)
    }

    private class NoNodeApplier : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit

        override fun insertBottomUp(index: Int, instance: Unit) = Unit

        override fun remove(index: Int, count: Int) = Unit

        override fun move(from: Int, to: Int, count: Int) = Unit

        override fun onClear() = Unit
    }
}
