package ai.okou.android

import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ComposerFeedbackSelection
import ai.okou.android.chat.ComposerMentionTarget
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.DraftSendDestination
import ai.okou.android.chat.HistoryInlineReference
import ai.okou.android.chat.MentionDestination
import ai.okou.android.chat.TextDisposition
import ai.okou.android.chat.messagePart
import ai.okou.android.chat.projectUserMessageBlocks
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import java.util.concurrent.CountDownLatch
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val SKILLS = "/api/projects/$CHAT_PROJECT/skills"
private const val CATALOG =
    """{"projectId":"$CHAT_PROJECT","revision":"1:2","skills":[
    {"name":"review","path":"team/SKILL.md","scope":"workspace","description":null,"argumentHint":null},
    {"name":"review-mine","path":"~/mine/SKILL.md","scope":"personal","description":"Summarize changes","argumentHint":"[PR URL]"}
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
        ComposerMentionTarget.WorkspaceSkill(
            CHAT_PROJECT,
            "review-mine",
            "~/mine/SKILL.md",
            "personal",
        )
    private val workspace =
        ComposerMentionTarget.WorkspaceSkill(CHAT_PROJECT, "review", "team/SKILL.md", "workspace")

    private fun openProjectChat() {
        app.contextGate.countDown()
        val row = hasTestTag("chat_$CHAT_IN_PROJECT")
        waitExists(hasText("Research"))
        if (!hasAny(row)) text("Research").performClick()
        awaitMatch(row).performClick()
        waitExists(hasTestTag("message_input") and isEnabled())
        captureOwners()
    }

    @Test
    fun workspaceSkillOnlyRetriesWithTheSelectedIdentityAndDoesNotRecordACommand() {
        val fixture = app.fixture
        fixture.rejectSend = true
        openProjectChat()
        val model = checkNotNull(editor)
        input().performClick().performTextInput("/review")
        val action = hasText("/review") and hasClickAction()
        waitExists(action and hasText("Workspace skill"))
        awaitMatch(action and hasText("Workflow")).assertIsEnabled()
        node(action and hasText("Personal skill")).assertDoesNotExist()
        node(hasText("/review-mine") and hasText("Personal skill")).assertIsEnabled()
        assertTrue(model.uiState.value.mentions(target).isEmpty())
        node(action and hasText("Workspace skill")).performClick()
        input().assertIsFocused().assertTextContains("Skill", substring = true)
        tag("composer-workflow-popup").assertDoesNotExist()
        assertTrue(fixture.inputs.isEmpty())
        // Delete the insert separator so the actual request contains only the reference.
        input().performKeyInput { pressKey(Key.Backspace) }
        assertEquals(workspace, model.uiState.value.mentions(target).single().target)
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
        assertEquals(workspace.messagePart(), document.getValue("parts").jsonArray.single())
        assertEquals(
            HistoryInlineReference.Skill(CHAT_PROJECT, workspace.path, "workspace"),
            projectUserMessageBlocks(document).first().inlineReference,
        )
        assertTrue(app.commands.recentWrites.isEmpty())
    }

    @Test
    fun keyboardChoosesTheWorkspaceSkillAndDeletesItAsOneUnit() =
        withTouchMode(false) {
            openProjectChat()
            val model = checkNotNull(editor)
            input().performClick().performTextInput("请 /re")
            waitExists(hasText("Workflow"))
            waitExists(hasText("Workspace skill"))
            // Both sources are now available. A new query applies their combined ranking.
            input().performTextReplacement("请 /rev")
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
    fun aLateExactSkillKeepsTheWorkflowUnderTheFingerUntilTheQueryChanges() {
        val gate = LatchGate()
        app.fixture.chats.interceptCommandPath(SKILLS) {
            gate.hold()
            jsonResponse(CATALOG.replace("\"review\"", "\"rev\""))
        }
        releaseLatches(gate.release) {
            openProjectChat()
            input().performClick().performTextInput("/rev")
            val row = awaitLabel("Workflow")
            val bounds = row.getUnclippedBoundsInRoot()
            gate.release.countDown()
            waitExists(hasText("Workspace skill"))
            assertEquals(bounds, row.getUnclippedBoundsInRoot())
            assertTrue(bounds.top < text("Workspace skill").getUnclippedBoundsInRoot().top)
            input().performTextReplacement("/re")
            input().performTextReplacement("/rev")
            assertTrue(
                text("Workspace skill").getUnclippedBoundsInRoot().top <
                    text("Workflow").getUnclippedBoundsInRoot().top,
            )
            text("Workflow").performClick()
            input().assertTextContains("/review ")
            assertTrue(checkNotNull(editor).uiState.value.mentions(target).isEmpty())
        }
    }

    @Test
    fun cachedSkillsSurviveReopeningAndRefreshWithoutReorderingOrRebinding() {
        openProjectChat()
        input().performClick().performTextInput("/rev")
        waitExists(hasText("Workflow"))
        waitExists(hasText("Personal skill"))
        input().performTextReplacement("")
        waitGone(hasText("Personal skill"))
        val gate = LatchGate()
        app.fixture.chats.interceptCommandPath(SKILLS) {
            gate.hold()
            jsonResponse(
                CATALOG.replace("team/SKILL.md", "updated/SKILL.md")
                    .replace("review-mine", "review-new"),
            )
        }
        releaseLatches(gate.release) {
            input().performTextInput("/rev")
            awaitConversation { gate.started.count == 0L }
            waitExists(hasText("Personal skill"))
            text("Loading skills").assertDoesNotExist()
            // The popup is anchored at its bottom. A shorter popup moves even the first row.
            val popup = tag("composer-workflow-popup")
            val workflow = awaitLabel("Workflow")
            val height = popup.getUnclippedBoundsInRoot().height
            val bounds = workflow.getUnclippedBoundsInRoot()
            gate.release.countDown()
            waitGone(hasText("Personal skill"))
            text("Workspace skill").assertDoesNotExist()
            text("/review-new").assertDoesNotExist()
            assertEquals(height, popup.getUnclippedBoundsInRoot().height)
            assertEquals(bounds, workflow.getUnclippedBoundsInRoot())
            input().performTextReplacement("/revi")
            awaitLabel("Workspace skill").performClick()
            assertEquals(
                workspace.copy(path = "updated/SKILL.md"),
                checkNotNull(editor).uiState.value.mentions(target).single().target,
            )
        }
    }

    @Test
    fun aFailedRefreshDoesNotMoveOrRemoveTheOnlyVisibleSkill() {
        openProjectChat()
        input().performClick().performTextInput("/review")
        waitExists(hasText("Workflow"))
        waitExists(hasText("Personal skill"))
        input().performTextReplacement("/review-m")
        val row = awaitLabel("Personal skill")
        val bounds = row.getUnclippedBoundsInRoot()
        app.fixture.chats.interceptCommandPath(SKILLS) {
            errorResponse("BAD_REQUEST", "Unavailable", 400)
        }
        (app.realtimeService as TestRealtimeService).invalidate(ChatChanges(workspaceSkills = true))
        waitExists(hasText("Couldn’t load skills"))
        assertEquals(bounds, row.getUnclippedBoundsInRoot())
        row.performClick()
        assertEquals(personal, checkNotNull(editor).uiState.value.mentions(target).single().target)
    }

    @Test
    fun aLiveAccessLossRetiresCachedSkillsButLeavesTheWorkflowUsable() {
        openProjectChat()
        input().performClick().performTextInput("/rev")
        waitExists(hasText("Workflow"))
        waitExists(hasText("Workspace skill"))
        input().performTextReplacement("/review")
        val popup = tag("composer-workflow-popup")
        val height = popup.getUnclippedBoundsInRoot().height
        app.fixture.chats.interceptCommandPath(SKILLS) {
            errorResponse("FORBIDDEN", "Unavailable", 403)
        }
        (app.realtimeService as TestRealtimeService).invalidate(ChatChanges(workspaceSkills = true))
        waitExists(hasText("Couldn’t load skills"))
        text("Workspace skill").assertDoesNotExist()
        assertEquals(height, popup.getUnclippedBoundsInRoot().height)
        awaitLabel("Workflow").performClick()
        input().assertTextContains("/review ")
        assertTrue(checkNotNull(editor).uiState.value.mentions(target).isEmpty())
    }

    @Test
    fun aLateWorkflowWithTheSameNameKeepsTheKeyboardSelectedSkill() =
        assertSkillSelectionSurvivesWorkflowRead("Workflow")

    @Test
    fun losingWorkflowAccessKeepsTheKeyboardSelectedSkill() =
        assertSkillSelectionSurvivesWorkflowRead(
            "Workflows are temporarily unavailable",
            errorResponse("FORBIDDEN", "Unavailable", 403),
        )

    private fun assertSkillSelectionSurvivesWorkflowRead(
        expectedLabel: String,
        response: MockResponse? = null,
    ) =
        withTouchMode(false) {
            val catalog = LatchGate()
            app.fixture.chats.interceptCommandPath("/api/workflows/for-composer") {
                catalog.hold()
                response
            }
            releaseLatches(catalog.release) {
                openProjectChat()
                val model = checkNotNull(editor)
                input().performClick().performTextInput("/review")
                awaitConversation { catalog.started.count == 0L }
                waitExists(hasText("Workspace skill"))
                input().performKeyInput { pressKey(Key.DirectionDown) }
                catalog.release.countDown()
                waitExists(hasText(expectedLabel))
                input().performKeyInput { pressKey(Key.Enter) }
                awaitConversation {
                    model.uiState.value.mentions(target).singleOrNull()?.target == workspace
                }
                assertTrue(app.fixture.inputs.isEmpty())
            }
        }

    @Test
    fun theActiveNoteAndGapKeepTheirOwnChoicesWhenSwitchingEditors() {
        openProjectChat()
        val model = checkNotNull(editor)
        input().performClick().performTextInput("Before ")
        compose.runOnIdle {
            assertTrue(model.addFeedback(target, ComposerFeedbackSelection("Quoted")))
        }
        val draft = checkNotNull(model.uiState.value.draft(target))
        val note = "composer_quote_note_${draft.feedbackBlocks.single().id}"
        val gap = "composer_gap_${draft.textGaps.first().id}"
        awaitTagNode(note).performClick().performTextInput("Note /summarize")
        waitExists(hasText("/review-mine") and hasText("[PR URL] · Summarize changes"))
        awaitLabel("Personal skill").performClick()
        tag(note).assertIsFocused()
        tag(gap).performClick().performTextReplacement("Before /rev")
        awaitLabel("Workspace skill").performClick()
        tag(gap).assertIsFocused()
        val edited = checkNotNull(model.uiState.value.draft(target))
        val block = edited.feedbackBlocks.single()
        assertEquals("Note /review-mine ", block.noteText)
        assertEquals(personal, block.noteMentions.single().target)
        assertEquals("Before /review ", edited.textGaps.first().text)
        assertEquals(workspace, edited.textGaps.first().mentions.single().target)
        assertTrue(app.fixture.inputs.isEmpty())
    }

    @Test
    fun compactSearchCanPickPersonalReviewWhenTheProjectHasNoOverride() {
        app.fixture.chats.interceptCommandPath(SKILLS, "GET") {
            jsonResponse(
                """{"projectId":"$CHAT_PROJECT","revision":"0:1","skills":[
                    {"name":"review","path":"~/mine/SKILL.md","scope":"personal","description":null,"argumentHint":null}
                ]}""",
            )
        }
        openProjectChat()
        input().performClick()
        compose.runOnIdle {
            val decor = compose.activity.window.decorView
            val height = decor.height - with(compose.density) { 200.dp.roundToPx() }
            dispatchImeInsets(decor, height, visible = true)
        }
        input().performTextInput("Use /rev")
        val search = "composer-workflow-search"
        awaitTagNode(search).performClick().performTextReplacement("missing")
        waitExists(hasText("No matching workflows or skills"))
        text("Workspace skill").assertDoesNotExist()
        tag(search).performTextReplacement("review")
        waitExists(hasText("Workflow"))
        val list = hasScrollToIndexAction() and hasAnyAncestor(isDialog())
        node(list).performScrollToNode(hasText("Personal skill"))
        text("Personal skill").performClick()
        tag(search).assertDoesNotExist()
        input().assertIsFocused()
        assertEquals(
            personal.copy(name = "review"),
            checkNotNull(editor).uiState.value.mentions(target).single().target,
        )
        assertTrue(app.fixture.inputs.isEmpty())
    }

    @Test
    fun aLate404KeepsWorkflowTapTargetsUntilTheNextQuery() {
        val gate = LatchGate()
        app.fixture.chats.interceptCommandPath("/api/workflows/for-composer") {
            jsonResponse(
                """[
                    {"id":"${ComposerWorkflowApiFixture.ReviewId}","name":"review","displayName":null,"description":null},
                    {"id":"${ComposerWorkflowApiFixture.ReleaseId}","name":"review-pr","displayName":null,"description":null}
                ]""",
            )
        }
        app.fixture.chats.interceptCommandPath(SKILLS) {
            gate.hold()
            errorResponse("NOT_FOUND", "Unavailable", 404)
        }
        releaseLatches(gate.release) {
            openProjectChat()
            input().performClick().performTextInput("Use /rev")
            val popup = hasAnyAncestor(hasTestTag("composer-workflow-popup"))
            waitExists(hasText("Workflows and skills") and popup)
            val rows =
                listOf("/review", "/review-pr").map { awaitMatch(hasText(it) and hasClickAction()) }
            val before = rows.map { it.getUnclippedBoundsInRoot() }
            gate.release.countDown()
            waitExists(hasText("Workflows") and popup)
            assertEquals(before, rows.map { it.getUnclippedBoundsInRoot() })
            input().performTextReplacement("Use /other")
            waitExists(hasText("No matching workflows"))
            input().performTextReplacement("Use /rev")
            awaitMatch(hasText("/review") and hasClickAction())
                .assertTextEquals("review", "/review")
                .performClick()
            input().assertIsFocused().assertTextContains("Use /review ")
            assertTrue(checkNotNull(editor).uiState.value.mentions(target).isEmpty())
        }
    }

    @Test
    fun deniedSkillsLeaveTheWorkflowAndDraftEditable() {
        app.fixture.chats.interceptCommandPath(SKILLS) {
            errorResponse("FORBIDDEN", "Unavailable", 403)
        }
        openProjectChat()
        input().performClick().performTextInput("Use /rev")
        waitExists(hasText("Couldn’t load skills"))
        input().assertIsFocused().assertTextContains("Use /rev")
        awaitLabel("Workflow").performClick()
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
            val projectDest = MentionDestination(null, DraftSendDestination(CHAT_PROJECT), false)
            awaitConversation {
                model.skillWorkspaces?.current(projectDest) != null &&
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
            input().performTextReplacement("/rev")
            waitExists(hasText("/review") and hasClickAction())
            assertMissing("Personal skill", "Workspace skill")
            input().assertIsFocused().assertTextContains("/rev")
        }
    }
}
