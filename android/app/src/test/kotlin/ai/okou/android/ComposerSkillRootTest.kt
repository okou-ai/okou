package ai.okou.android

import ai.okou.android.chat.ComposerMentionTarget
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.DraftSendDestination
import ai.okou.android.chat.HistoryInlineReference
import ai.okou.android.chat.TextDisposition
import ai.okou.android.chat.messagePart
import ai.okou.android.chat.projectUserMessageBlocks
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import java.util.concurrent.CountDownLatch
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val SKILLS = "/api/workspaces/$CHAT_PROJECT/skills"
private const val CATALOG =
    """{"workspaceId":"$CHAT_PROJECT","revision":"1:2","skills":[
    {"name":"review","path":"team/SKILL.md","scope":"workspace","description":null,"argumentHint":null},
    {"name":"review","path":"mine/SKILL.md","scope":"personal","description":null,"argumentHint":null}
]}"""

class SkillComposerApplication : ComposerRootApplication() {
    internal lateinit var commands: ComposerWorkflowApiFixture

    override fun onCreate() {
        super.onCreate()
        commands = ComposerWorkflowApiFixture(fixture)
        fixture.chats.projects = {
            jsonResponse(
                """{"projects":[{"id":"$CHAT_PROJECT","name":"Research","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","connectionId":"$CHAT_EVENT","path":"/project"}],"latestEventId":null,"latestSeqId":0}""",
            )
        }
        fixture.chats.interceptCommandPath("/api/workflows/for-composer") {
            jsonResponse(
                """[{"id":"${ComposerWorkflowApiFixture.ReviewId}","name":"review","displayName":null,"description":null}]""",
            )
        }
        fixture.chats.interceptCommandPath(SKILLS, "GET") { jsonResponse(CATALOG) }
    }
}

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = SkillComposerApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ComposerSkillRootTest : ChatComposerRootTestFixture() {
    private val app
        get() = compose.activity.application as SkillComposerApplication

    private val target = ComposerTarget(CHAT_IN_PROJECT)
    private val personal =
        ComposerMentionTarget.WorkspaceSkill(CHAT_PROJECT, "review", "mine/SKILL.md", "personal")
    private val workspace =
        ComposerMentionTarget.WorkspaceSkill(CHAT_PROJECT, "review", "team/SKILL.md", "workspace")

    private fun openProjectChat() {
        app.contextGate.countDown()
        val row = hasTestTag("chat_$CHAT_IN_PROJECT")
        waitExists(hasText("Research"))
        if (!hasAny(row)) text("Research").performClick()
        waitExists(row)
        node(row).performClick()
        waitExists(hasTestTag("message_input") and isEnabled())
        captureOwners()
    }

    @Test
    fun personalSkillOnlyRetriesWithTheSelectedIdentityAndDoesNotRecordACommand() {
        val fixture = app.fixture
        fixture.rejectSend = true
        openProjectChat()
        val model = checkNotNull(editor)
        input().performClick().performTextInput("/review")
        val action = hasText("/review") and hasClickAction()
        waitExists(action and hasText("Personal skill"))
        waitExists(action and hasText("Workflow"))
        node(action and hasText("Workflow")).assertIsEnabled()
        node(action and hasText("Workspace skill")).assertIsEnabled()
        assertTrue(model.uiState.value.mentions(target).isEmpty())
        node(action and hasText("Personal skill")).performClick()
        input().assertIsFocused().assertTextContains("Skill", substring = true)
        tag("composer-workflow-popup").assertDoesNotExist()
        assertTrue(fixture.inputs.isEmpty())
        assertEquals(personal, model.uiState.value.mentions(target).single().target)
        sendButton().assertIsEnabled().performClick()
        app.sendGate.countDown()
        awaitConversation {
            model.uiState.value.entry(target).receipt?.disposition == TextDisposition.Rejected
        }
        fixture.rejectSend = false
        val retry = hasText(str(R.string.conversation_delivery_retry)) and hasClickAction()
        unmergedNode(retry).performClick()
        awaitConversation { fixture.inputs.isNotEmpty() }
        val document = fixture.inputs.values.single().getValue("userMessage").jsonObject
        assertEquals(personal.messagePart(), document.getValue("parts").jsonArray.first())
        assertEquals(
            HistoryInlineReference.Skill(CHAT_PROJECT, personal.path, "personal"),
            projectUserMessageBlocks(document).first().inlineReference,
        )
        assertTrue(app.commands.recentWrites.isEmpty())
    }

    @Test
    fun keyboardChoosesTheWorkspaceSkillAndDeletesItAsOneUnit() = withTouchMode(false) {
        openProjectChat()
        val model = checkNotNull(editor)
        input().performClick().performTextInput("请 /rev")
        waitExists(hasText("Workflow"))
        waitExists(hasText("Workspace skill"))
        input().performKeyInput {
            pressKey(Key.DirectionDown)
            pressKey(Key.DirectionDown)
            pressKey(Key.Enter)
        }
        awaitConversation {
            model.uiState.value.mentions(target).singleOrNull()?.target == workspace
        }
        input().performKeyInput {
            pressKey(Key.DirectionLeft)
            pressKey(Key.Backspace)
        }
        input().assertTextEquals("请  ")
        assertTrue(model.uiState.value.mentions(target).isEmpty())
    }

    @Test
    fun deniedSkillsLeaveTheWorkflowAndDraftEditable() {
        app.fixture.chats.interceptCommandPath(SKILLS) {
            jsonResponse("""{"error":{"code":"NOT_FOUND","message":"Unavailable"}}""")
                .setResponseCode(404)
        }
        openProjectChat()
        input().performClick().performTextInput("Use /rev")
        waitExists(hasText("Couldn’t load skills"))
        input().assertIsFocused().assertTextContains("Use /rev")
        waitExists(hasText("Workflow"))
        text("Workflow").performClick()
        input().assertTextContains("Use /review ")
        assertTrue(checkNotNull(editor).uiState.value.mentions(target).isEmpty())
    }

    @Test
    fun changingQueryAndLeavingTheProjectRetiresTheOutstandingSkillRead() {
        val request = LatchGate()
        val finished = CountDownLatch(1)
        app.fixture.chats.interceptCommandPath(SKILLS) {
            request.hold()
            finished.countDown()
            jsonResponse(CATALOG)
        }
        releaseLatches(request.release) {
            app.contextGate.countDown()
            text("New Message").performClick()
            captureOwners()
            val model = checkNotNull(editor)
            val newChat = ComposerTarget()
            awaitConversation {
                model.skillContext?.value?.projects?.isNotEmpty() == true &&
                    model.uiState.value.journal != null
            }
            compose.runOnIdle {
                model.selectDestination(newChat, DraftSendDestination(CHAT_PROJECT))
            }
            input().performClick().performTextInput("/rev")
            awaitConversation { request.started.count == 0L }
            input().performTextReplacement("/other")
            compose.runOnIdle { model.selectDestination(newChat, DraftSendDestination()) }
            request.release.countDown()
            awaitConversation { finished.count == 0L }
            waitExists(hasText("No matching workflows"))
            input().performTextReplacement("/review")
            waitExists(hasText("/review") and hasClickAction())
            text("Personal skill").assertDoesNotExist()
            text("Workspace skill").assertDoesNotExist()
            input().assertIsFocused().assertTextContains("/review")
        }
    }
}
