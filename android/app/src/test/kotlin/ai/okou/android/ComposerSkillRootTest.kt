package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.chat.ComposerMentionTarget as MentionTarget
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

private const val SKILLS = "/api/projects/$CHAT_PROJECT/skills"
private const val CATALOG =
    """{"projectId":"$CHAT_PROJECT","revision":"1:2","skills":[
    {"name":"review","path":"team/SKILL.md","scope":"workspace","description":null,"argumentHint":null},
    {"name":"review-mine","path":"~/mine/SKILL.md","scope":"personal","description":"Summarize changes","argumentHint":"[PR URL]"}
]}"""

open class SkillComposerApplication : ComposerRootApplication() {
    internal lateinit var commands: ComposerWorkflowApiFixture

    override fun onCreate() {
        super.onCreate()
        commands = ComposerWorkflowApiFixture(fixture)
        fixture.chats.projects = {
            """{"projects":[{"id":"$CHAT_PROJECT","name":"Research","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","connectionId":"$CHAT_EVENT","path":"/project"}],"latestEventId":null,"latestSeqId":0}"""
                .toJsonResponse()
        }
        fixture.chats.interceptCommandPath("/api/workflows/for-composer") {
            """[{"id":"${ComposerWorkflowApiFixture.ReviewId}","name":"review","displayName":null,"description":null}]"""
                .toJsonResponse()
        }
        fixture.chats.interceptCommandPath(SKILLS, "GET") { CATALOG.toJsonResponse() }
    }
}

class ProjectSkillComposerApplication : SkillComposerApplication() {
    override fun onCreate() {
        super.onCreate()
        fixture.chats.interceptCommandPath("/api/feature-switches/enabled", "GET") {
            """{"enabled":["workflowAsSkills"]}""".toJsonResponse()
        }
    }
}

@Config(application = SkillComposerApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ComposerSkillRootTest : ChatComposerRootTestFixture() {
    private val app
        get() = compose.activity.application as SkillComposerApplication

    private val target = ComposerTarget(CHAT_IN_PROJECT)
    private val personal =
        MentionTarget.WorkspaceSkill(CHAT_PROJECT, "review-mine", "~/mine/SKILL.md", "personal")
    private val workspace =
        MentionTarget.WorkspaceSkill(CHAT_PROJECT, "review", "team/SKILL.md", "workspace")

    private fun openProjectChat() {
        app.contextGate.countDown()
        val row = hasTestTag("chat_$CHAT_IN_PROJECT")
        waitExists(hasText("Research"))
        if (!hasAny(row)) text("Research").performClick()
        awaitMatch(row).clickAndExpect { waitExists(hasTestTag("message_input") and isEnabled()) }
        captureOwners()
    }

    private fun changeQueryAfterSkillsLoad(query: String, skill: String, next: String) {
        openProjectChat()
        input().performClick().performTextInput(query)
        waitExists(hasText("Workflow"))
        waitExists(hasText(skill))
        input().performTextReplacement(next)
    }

    private fun failSkillRefresh(code: String, status: Int) {
        app.fixture.chats.interceptCommandPath(SKILLS) {
            errorResponse(code, "Unavailable", status)
        }
        (app.realtimeService as TestRealtimeService).invalidate(ChatChanges(workspaceSkills = true))
        waitExists(hasText("Couldn’t load skills"))
    }

    @Test
    fun aFailedRefreshDoesNotMoveOrRemoveTheOnlyVisibleSkill() {
        changeQueryAfterSkillsLoad("/review", "Personal skill", "/review-m")
        val row = awaitLabel("Personal skill")
        val bounds = row.bounds()
        failSkillRefresh("BAD_REQUEST", 400)
        assertEquals(bounds, row.bounds())
        row.performClick()
        assertEquals(personal, checkNotNull(editor).uiState.value.mentions(target).single().target)
    }

    @Test
    fun aLiveAccessLossRetiresCachedSkillsButLeavesTheWorkflowUsable() {
        changeQueryAfterSkillsLoad("/rev", "Workspace skill", "/review")
        val popup = tag("composer-workflow-popup")
        val height = popup.bounds().height
        failSkillRefresh("FORBIDDEN", 403)
        text("Workspace skill").assertDoesNotExist()
        assertEquals(height, popup.bounds().height)
        awaitLabel("Workflow").clickAndExpect { input().assertTextContains("/review ") }
        assertTrue(checkNotNull(editor).uiState.value.mentions(target).isEmpty())
    }

    @Test
    @Config(application = ProjectSkillComposerApplication::class)
    fun sameNamedProjectAndOkouSkillsKeepDistinctSources() {
        openProjectChat()
        input().performClick().performTextInput("/review")
        waitExists(hasText("Okou skill"))
        waitExists(hasText("Personal skill"))
        awaitLabel("Project skill").clickAndExpect {
            assertEquals(
                workspace,
                checkNotNull(editor).uiState.value.mentions(target).single().target,
            )
        }
        assertTrue(app.fixture.inputs.isEmpty())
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
                input().press(Key.DirectionDown)
                catalog.release.signalAndAwait { waitExists(hasText(expectedLabel)) }
                input().press(Key.Enter)
                awaitConversation {
                    model.uiState.value.mentions(target).singleOrNull()?.target == workspace
                }
                assertTrue(app.fixture.inputs.isEmpty())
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
        awaitLabel("Workflow").clickAndExpect { input().assertTextContains("Use /review ") }
        assertTrue(checkNotNull(editor).uiState.value.mentions(target).isEmpty())
    }
}
