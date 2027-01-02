package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.chat.ComposerTarget as Target
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.hasText
import androidx.compose.ui.text.TextRange
import java.util.concurrent.CountDownLatch
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

private const val POPUP_TAG = "composer-workflow-popup"

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ComposerWorkflowRootTest : ChatComposerRootTestFixture() {
    private val mentionPopup = hasTestTag("composer-mention-popup")
    private val mentionProjectChat = hasContentDescription("Project chat, chat")
    private val mentionPersonal = hasContentDescription("Personal chat, chat")

    private fun absentTags(vararg names: String) = names.forEach { tag(it).assertDoesNotExist() }

    private fun await(label: String) = waitExists(hasText(label), 8_000)

    private fun awaitClick(label: String) {
        awaitLabel(label, 8_000).performClick()
    }

    private fun startWorkflows(
        releaseContext: Boolean = true,
        releaseSend: Boolean = false,
        configure: (ComposerWorkflowApiFixture) -> Unit = {},
    ): Pair<ComposerRootApplication, ComposerWorkflowApiFixture> {
        val app = compose.activity.application as ComposerRootApplication
        val workflows = ComposerWorkflowApiFixture(app.fixture)
        configure(workflows)
        if (releaseContext) app.contextGate.countDown()
        if (releaseSend) app.sendGate.countDown()
        return app to workflows
    }

    private fun openChat(personal: Boolean = false): SemanticsNodeInteraction {
        if (personal) awaitClick("Personal chat") else text("New Message").performClick()
        return awaitMatch(hasTestTag("message_input") and isEnabled(), 8_000)
    }

    @Test
    fun catalogFailureLeavesTheDraftAndNormalSendAvailable() {
        val (app, workflows) = startWorkflows(releaseSend = true) { it.catalogStatus = 403 }
        val input = openChat()
        input.performTextInput("/missing")
        await("Workflows are temporarily unavailable")
        input.assertTextContains("/missing").performTextReplacement("Ordinary message")
        absentTags(POPUP_TAG)
        desc("Send").clickAndExpect { awaitConversation { app.fixture.inputs.size == 1 } }
        val actual = app.fixture.inputs.values.single()["prompt"]?.jsonPrimitive?.content
        assertEquals("Ordinary message", actual)
        assertTrue(workflows.recentWrites.isEmpty())
    }

    @Test
    fun completionEditsTheDraftAndOnlyAcceptedSendChangesRecency() {
        val catalog = CountDownLatch(1)
        val (app, workflows) =
            startWorkflows(releaseContext = false) { it.beforeCatalog = { catalog.await() } }
        val sendStarted = CountDownLatch(1)
        val sendGate = app.sendGate
        app.fixture.beforeCreateReturn = {
            sendStarted.signalAndAwait { sendGate.await() }
        }
        releaseLatches(catalog) {
            app.contextGate.countDown()
            val input = openChat()
            input.performClick().performTextInput("Please run /release-c")
            await("Loading workflows")
            catalog.signalAndAwait { await("/release-check") }
            assertEquals(1, workflows.catalogReads.size)
            text("/release-check").performClick()
            input.assertIsFocused().assertTextContains("Please run /release-check ")
            absentTags(POPUP_TAG)
            assertAllTrue(app.fixture.inputs.isEmpty(), workflows.recentWrites.isEmpty())
            desc("Send").clickAndExpect { awaitConversation { sendStarted.count == 0L } }
            assertAllTrue(app.fixture.inputs.isEmpty(), workflows.recentWrites.isEmpty())
            app.sendGate.countDown()
            awaitConversation { workflows.recentWrites.isNotEmpty() }
            val actual = app.fixture.inputs.values.single()["prompt"]?.jsonPrimitive?.content
            assertEquals("Please run /release-check ", actual)
            val expected = listOf(listOf(ComposerWorkflowApiFixture.ReleaseId))
            assertEquals(expected, workflows.recentWrites)
        }
    }

    @Test
    fun aSlashRowCannotApplyAfterSelectionOrDismissalBeforeTheNextFrame() {
        val (app, workflows) = startWorkflows()
        val draft = "Use /release-c"
        val input = openChat()
        input.performClick().performTextInput(draft)
        fun chooseRelease() =
            checkNotNull(
                awaitLabel("/release-check")
                    .fetchSemanticsNode()
                    .config[SemanticsActions.OnClick]
                    .action,
            )
        val choose = chooseRelease()
        val select =
            checkNotNull(input.fetchSemanticsNode().config[SemanticsActions.SetSelection].action)
        onIdle {
            assertTrue(select(draft.indexOf('/'), draft.length, false))
            choose()
        }
        input.assertIsFocused().assertTextContains(draft)
        input.performTextInputSelection(TextRange(draft.length))
        val chooseAgain = chooseRelease()
        tag("dismiss-suggestions").performSemanticsAction(SemanticsActions.OnClick) { dismiss ->
            assertTrue(dismiss())
            chooseAgain()
        }
        input.assertTextContains(draft)
        absentTags(POPUP_TAG)
        input.performTextReplacement("@project")
        waitExists(mentionProjectChat, 8_000)
        onIdle { chooseAgain() }
        absentTags(POPUP_TAG)
        input.assertIsFocused().assertTextContains("@project")
        assertAllTrue(app.fixture.inputs.isEmpty(), workflows.recentWrites.isEmpty())
    }

    @Test
    fun newChatFiltersAndSendsAnInlineChatAsStructuredContent() {
        val app = compose.activity.application as ComposerRootApplication
        app.sendGate.countDown()
        val input = openMentionComposer()
        input.performClick().performTextInput("Read @project later")
        input.performTextInputSelection(TextRange(10))
        waitExists(mentionProjectChat, 8_000)
        assertDisplayedWithout(node(mentionPopup), node(mentionPersonal))
        node(mentionProjectChat).clickAndExpect { input.assertRawDraft("Read @Project chat later") }
        node(mentionPopup).assertDoesNotExist()
        sendButton().clickAndExpect { awaitConversation { app.fixture.inputs.size == 1 } }
        val document = app.fixture.inputs.values.single().getValue("userMessage").jsonObject
        val parts = document.getValue("parts").jsonArray.map { it.jsonObject }
        assertEquals(listOf("text", "chat_thread", "text"), parts.map { it.str("type") })
        assertEquals(CHAT_IN_PROJECT, parts[1].str("threadId"))
    }

    @Test
    fun selectionFromThePreviousFramePreservesAReplacedDraft() {
        text("New Message").performClick()
        val input = input()
        input.performTextReplacement("Earlier text")
        captureOwners()
        val select =
            checkNotNull(input.fetchSemanticsNode().config[SemanticsActions.SetSelection].action)
        val target = Target()
        val composer = checkNotNull(editor)
        onIdle {
            composer.edit(target, "Restored draft")
            assertTrue(select(1, 1, false))
            assertEquals("Restored draft", composer.uiState.value.entry(target).text)
        }
        input.assertTextContains("Restored draft")
    }

    private fun openMentionComposer(name: String = "New Message"): SemanticsNodeInteraction {
        val app = compose.activity.application as ComposerRootApplication
        app.contextGate.countDown()
        awaitClick(name)
        return awaitMatch(hasTestTag("message_input") and isEnabled(), 8_000)
    }
}
