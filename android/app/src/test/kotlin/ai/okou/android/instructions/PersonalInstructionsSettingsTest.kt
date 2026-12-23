package ai.okou.android.instructions

import ai.okou.android.InstructionsApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.MainActivityComposeFixture
import ai.okou.android.OkouTypography
import ai.okou.android.TestOkouApplication
import ai.okou.android.TestRealtimeService
import ai.okou.android.advance
import ai.okou.android.assertMissing
import ai.okou.android.auth.SessionModel
import ai.okou.android.bounds
import ai.okou.android.chat.ChatChanges
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.desc
import ai.okou.android.designsystem.components.statusandfeedback.OkouEmptyStateDefaults
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.node
import ai.okou.android.openChatListSettings
import ai.okou.android.recreate
import ai.okou.android.releaseLatches
import ai.okou.android.runAllCleanups
import ai.okou.android.runWithCleanups
import ai.okou.android.selectionRange
import ai.okou.android.sessionModel
import ai.okou.android.str
import ai.okou.android.tag
import ai.okou.android.text
import ai.okou.android.textLayoutResult
import ai.okou.android.waitDesc
import ai.okou.android.waitIdle
import ai.okou.android.withLargeText
import ai.okou.android.withQualifiers
import android.content.Intent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = InstructionsApplication::class)
internal class PersonalInstructionsSettingsTest : MainActivityComposeFixture {
    @get:Rule override val compose = createAndroidComposeRule<MainActivity>()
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
            currentApp.readGate.countDown()
            awaitPhase(first, InstructionsPhase.Ready)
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
            assertEquals(
                "Keep editing after the other Activity closes",
                first.uiState.value.content,
            )
            assertEquals(null, restored.draft)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w240dp-h200dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortSettingsWindowAllowsEditingAndSavingAtLargeType() = assertShortEditor(208.dp)

    @Test
    @Config(qualifiers = "en-rUS-w820dp-h200dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortWideSettingsWindowUsesAvailableWidth() = assertShortEditor(788.dp)

    private fun assertShortEditor(editorWidth: Dp) =
        withLargeText(2f) {
            openInstructionsSettings(clickViaSemantics = true)
            text("Cancel").assertExists()
            val editor = currentModel()
            app.readGate.countDown()
            awaitState(editor) { !it.busy }
            assertEquals(InstructionsPhase.Ready, editor.uiState.value.phase)
            val input = tag("instructions_editor")
            input
                .performScrollTo()
                .assertIsDisplayed()
                .assertWidthIsEqualTo(editorWidth)
                .performTextReplacement("Short window draft")
            val save = text("Save")
            if (!save.isDisplayed()) save.performScrollTo()
            save.assertIsDisplayed().performClick()
            awaitState(editor) { it.draft == null }
            assertEquals("Short window draft", app.fixture.saved.content)
        }

    @Test
    fun loadingLeavesSettingsUsableAndBackgroundUpdatesPreserveSelectionAndSave() {
        openInstructionsSettings(verifyDisplayMode = true)
        waitDesc("Loading Instructions…")
        val model = currentModel()
        app.readGate.countDown()
        awaitPhase(model, InstructionsPhase.Ready)
        val input = tag("instructions_editor")
        val save = text("Save")
        val saved = checkNotNull(model.uiState.value.saved).content
        save.assertIsNotEnabled()
        input.performScrollTo().performClick()
        input.performTextReplacement(saved + " ")
        save.assertIsEnabled()
        input.performTextReplacement(saved)
        save.assertIsNotEnabled()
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
        discard.assertIsDisplayed().performClick()
        assertMissing(input)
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
        app.fixture.externalEdit(savedElsewhere)
        refresh(model)
        awaitState(model) { it.saved?.content == savedElsewhere }
        input.assertTextEquals(savedElsewhere)
        save.assertIsNotEnabled()
        val large = "Personal instructions 👋 ".repeat(5_000)
        input.performScrollTo().performClick().performTextReplacement(large)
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
        pressBack()
        discard.assertIsDisplayed()
        pressBack()
        assertMissing(discard)
        assertFocusedSelection(input, TextRange(13))
        text("Cancel").performClick()
        discard.assertIsDisplayed()
        text("Keep editing").performClick()
        assertMissing(discard)
        assertFocusedSelection(input, TextRange(13))
        pressBack()
        discard.performClick()
        assertMissing(input)
        text("Appearance").assertExists()
        desc("Back").performClick()
        desc("Chats").assertExists()
    }

    @Test
    fun aFailedColdReadUsesItsReservedSpaceAndABackgroundFailureKeepsTheEditor() {
        openInstructionsSettings()
        val placeholder = desc("Loading Instructions…")
        val save = text("Save")
        val cancel = text("Cancel")
        waitDesc("Loading Instructions…")
        val initialSave = save.bounds()
        val initialCancel = cancel.bounds()
        val model = currentModel()
        app.fixture.rejectRead = true
        app.readGate.countDown()
        awaitRead(model, InstructionsRead.Failed)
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
        assertTrue(
            "Refresh feedback $snackbarBounds stays above Save $initialSave",
            snackbarBounds.bottom <= initialSave.top,
        )
        input.assertTextEquals("Keep editing when the read fails")
        save.assertIsEnabled()
        assertEquals(initialEditor, input.bounds())
        assertEquals(initialSave, save.bounds())
        advance(5_500L)
        assertMissing(feedback)
        val reads = requestCount("GET")
        app.fixture.rejectSave = true
        holdSave {
            save.performClick()
            stringNode(UiR.string.settings_saving).assertExists()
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
        app.readGate.countDown()
        awaitRead(model, InstructionsRead.Ready)
        app.fixture.rejectRead = true
        refresh(model)
        awaitRead(model, InstructionsRead.RefreshFailed)
        val feedback = stringNode(SettingsR.string.instructions_refresh_failed)
        feedback.assertIsDisplayed()
        advance(5_500L)
        assertMissing(feedback)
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
            advance(5_500L)
            assertMissing(feedback)
            val backgroundGate = CountDownLatch(1)
            val reopenGate = CountDownLatch(1)
            try {
                releaseLatches(backgroundGate, reopenGate) {
                    app.fixture.beforeRead = { backgroundGate.await() }
                    refresh(model)
                    text("Cancel").performClick()
                    assertMissing(tag("instructions_editor"))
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
        val row = text("Personal Instructions").performScrollTo()
        if (viaSemantics) row.assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
        else row.performClick()
    }

    private fun openInstructionsSettings(
        verifyDisplayMode: Boolean = false,
        clickViaSemantics: Boolean = false,
    ) {
        desc("Chats").assertExists()
        compose.openChatListSettings()
        if (verifyDisplayMode) text("Display mode").assertExists()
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

    private fun pressBack() = compose.runOnIdle {
        compose.activity.onBackPressedDispatcher.onBackPressed()
    }

    private fun holdSave(block: () -> Unit) {
        val gate = CountDownLatch(1)
        app.fixture.beforeSave = { gate.await() }
        releaseLatches(gate, block = block)
    }

    private fun runCleanups(failures: MutableList<Throwable>, vararg cleanups: () -> Unit) {
        for (cleanup in cleanups) {
            try {
                cleanup()
            } catch (error: Throwable) {
                failures += error
            }
        }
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
