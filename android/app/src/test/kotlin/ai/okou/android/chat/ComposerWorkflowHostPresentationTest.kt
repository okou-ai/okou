package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.workflows.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ComposerWorkflowHostPresentationTest : ActivityFileFixture() {
    private val alpha = item("alpha")
    private val skill =
        ComposerMentionTarget.WorkspaceSkill(
            CHAT_PROJECT,
            "release-check",
            "release-check/SKILL.md",
            "workspace",
        )

    @Test
    fun firstSlashRestoresDiskCommandsWhileWorkspaceSearchIsPending() {
        val response = CompletableDeferred<Unit>()
        withComposer(
            prepare = { fixture, workflows, file ->
                val _ = file.parentFile?.mkdirs()
                val composerWorkflows =
                    listOf(ComposerWorkflow(alpha.id, alpha.name, alpha.displayName, null))
                val cached = ComposerWorkflowSnapshot(composerWorkflows, emptyList())
                file.writeText(Json.encodeToString(cached))
                fixture.chats.searchWorkflows = {
                    runBlocking { response.await() }
                    "[]".toJsonResponse()
                }
                compose.runOnUiThread {
                    workflows.foregroundChanged(true)
                    workflows.searchVisibilityChanged(true)
                }
            },
        ) { _, _, _ ->
            try {
                tag("message_input").performClick().performTextInput("/")
                waitExists(hasText("/deploy-alpha"), 5_000)
            } finally {
                val _ = response.complete(Unit)
            }
            waitExists(hasText("No workflows available"), 5_000)
            assertMissing("/deploy-alpha")
        }
    }

    @Test
    fun aRemoteSkillReplacingIdenticalPlainTextMovesTheCaretOutsideTheBinding() =
        verifySkillRefresh("composer-workflow-popup")

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h180dp")
    fun aRemoteSkillClosesTheFullScreenPickerAndReturnsFocusToTheEditor() =
        verifySkillRefresh("composer-workflow-search")

    private fun verifySkillRefresh(suggestionTag: String): Unit = withComposer { model, _, _ ->
        val target = ComposerTarget()
        val path = "/api/chat-drafts/composer"
        val text = skill.displayToken()
        drafts[path] = plainDraftDocument(text)
        onIdle { model.open(target) }
        waitMainIdle(5_000) { model.uiState.value.entry(target).text == text }
        val input = tag("message_input")
        input.performSemanticsAction(SemanticsActions.SetSelection) { assertTrue(it(3, 3, false)) }
        input.focus(assertSuccess = false)
        waitTag(suggestionTag, 5_000)
        fun selection() = input.selectionRange()
        assertEquals(TextRange(3), selection())
        val binding = ComposerInlineMention(0, text.length, skill)
        drafts[path] = plainDraftDocument(text, mentions = listOf(binding))
        onIdle { model.open(target) }
        waitMainIdle(5_000) { model.uiState.value.mentions(target).isNotEmpty() }
        waitGone(hasTestTag(suggestionTag), 5_000)
        input.assertIsFocused()
        assertEquals(TextRange(0), selection())
        input.performTextInput("Use ")
        input.assertTextContains("Skill", substring = true)
        input.assertRawDraft("Use $text")
        val expectedList = listOf(ComposerInlineMention(4, 4 + text.length, skill))
        assertEquals(expectedList, model.uiState.value.mentions(target))
    }

    private fun withComposer(
        prepare: (ComposerApiFixture, WorkflowModel, File) -> Unit = { _, _, _ -> },
        test: ComposerApiFixture.(ChatComposerModel, SnackbarHostState, WorkflowRepository) -> Unit,
    ) {
        ComposerApiFixture().use { fixture ->
            ComposerWorkflowApiFixture(fixture).apply { recent = emptyList() }
            val journal = ComposerJournalStore(compose.activity, temporary.root)
            val owners = ViewModelStore()
            var modelJob: Job? = null
            try {
                val file = journal.workflowCacheFile(fixture.identity)
                val workflows = compose.runOnUiThread {
                    owners.testModel {
                        WorkflowModel(
                            fixture.workspace.workflowService,
                            { true },
                            { throw it },
                            commandCache = file,
                        )
                    }
                }
                prepare(fixture, workflows, file)
                val model = compose.runOnUiThread {
                    owners
                        .testModel {
                            ChatComposerModel(
                                fixture.service,
                                journal,
                                fixture.identity,
                                { true },
                                {},
                                {},
                                workflowCatalog = workflows.repository.composerWorkflowCatalog(),
                                onWorkflowsAccepted = workflows.repository::recordUse,
                            )
                        }
                        .also { modelJob = it.viewModelScope.coroutineContext[Job] }
                }
                val target = ComposerTarget()
                val feedback = SnackbarHostState()
                compose.runOnUiThread { model.open(target) }
                compose.setOkouContent {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        ChatComposerField(model, target, conversationSnackbar = feedback)
                    }
                }
                waitMainIdle(5_000) { model.uiState.value.journal != null }
                fixture.test(model, feedback, workflows.repository)
            } finally {
                try {
                    compose.activityRule.scenario.close()
                } finally {
                    try {
                        compose.runOnUiThread { owners.clear() }
                        modelJob?.let { job -> waitMainIdle(5_000) { job.isCompleted } }
                    } finally {
                        runBlocking { journal.close() }
                    }
                }
            }
        }
    }

    private fun item(id: String) = ComposerWorkflowChoice(id, "deploy-$id")
}
