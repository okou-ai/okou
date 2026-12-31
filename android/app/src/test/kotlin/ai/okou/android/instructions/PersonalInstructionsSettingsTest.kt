package ai.okou.android.instructions

import ai.okou.android.*
import ai.okou.android.chat.ChatChanges
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.lifecycle.viewModelScope
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

class InstructionsApplication : TestOkouApplication() {
    lateinit var fixture: InstructionsApiFixture
    lateinit var draftDirectory: java.io.File
    val readGate = CountDownLatch(1)

    override fun onCreate() {
        fixture = InstructionsApiFixture()
        fixture.beforeRead = { readGate.await() }
        instructionsService = fixture.service.personalInstructions
        draftDirectory = Files.createTempDirectory("instructions-ui-").toFile()
        instructionsStore = PersonalInstructionsDraftStore(this, draftDirectory)
        super.onCreate()
    }
}

@Config(sdk = [35], qualifiers = "en-rUS", application = InstructionsApplication::class)
internal class PersonalInstructionsSettingsTest : MainActivityFixture() {
    private var editorJob: Job? = null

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
}
