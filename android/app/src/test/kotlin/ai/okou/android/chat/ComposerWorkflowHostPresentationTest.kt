package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.workflows.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.*
import androidx.compose.ui.input.key.Key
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
    fun firstSlashUsesTheDirectoryResultAndKeepsOnlyCommandFieldsOnDisk() {
        val id = ComposerWorkflowApiFixture.ReviewId
        withComposer(
            prepare = { fixture, workflows, file ->
                val _ = file.parentFile?.mkdirs()
                file.writeText(
                    """{"workflows":[{"id":"$id","name":"review-changes","displayName":"Before","description":null}],"recent":["$id"]}""",
                )
                fixture.chats.searchWorkflows = {
                    """[{"id":"$id","name":"review-changes","displayName":"After","description":null,"visibility":"private","ownerUserId":"user-a","createdAt":"2026-04-01T12:00:00.000Z","canManage":true,"canPublish":true,"official":null,"shadowedBy":null,"importSource":null}]"""
                        .toJsonResponse()
                }
                compose.runOnUiThread {
                    workflows.foregroundChanged(true)
                    workflows.searchVisibilityChanged(true)
                }
                waitMainIdle(5_000) {
                    workflows.state.value.catalog?.singleOrNull()?.displayName == "After"
                }
                compose.runOnUiThread { workflows.searchVisibilityChanged(false) }
                val job = checkNotNull(workflows.viewModelScope.coroutineContext[Job])
                waitMainIdle(5_000) { job.children.none { it.isActive } }
                val saved = Json.decodeFromString<ComposerWorkflowSnapshot>(file.readText())
                assertEquals(listOf(id), saved.recent)
                assertEquals("After", saved.workflows.single().displayName)
            },
        ) { model, _, _ ->
            tag("message_input").performClick().performTextInput("/")
            waitExists(hasText("After"), 5_000)
            // The ordinary background refresh must not change the first visible query.
            waitMainIdle(5_000) {
                model.workflowCatalog?.current()?.snapshot?.workflows?.any {
                    it.displayName == "Review changes"
                } == true
            }
            assertDisplayedWithout("After", "Before")
            tag("message_input").performTextInput("review")
            waitExists(hasText("Review changes") and hasText("Review the current changes"), 5_000)
        }
    }

    @Test
    fun firstVisibleSuggestionsUseUpdatesReceivedWhileSnackbarSuppressedThem() =
        withComposer { model, feedback, repository ->
            showNotice(model, feedback)
            tag("message_input").performClick().performTextInput("/")
            waitMainIdle(5_000) { model.workflowCatalog?.current()?.snapshot != null }
            tag("composer-workflow-popup").assertDoesNotExist()
            promoteReview(repository)
            compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
            waitTag("composer-workflow-popup", 5_000)
            assertDisplayed("Recently used", "/review-changes")
        }

    @Test
    fun enterKeepsTheHighlightedTargetDuringAVisibleRefresh() = withComposer { _, _, repository ->
        val input = tag("message_input")
        input.performClick().performTextInput("/")
        waitExists(hasText("/daily-digest"), 5_000)
        input.press(Key.DirectionDown)
        promoteReview(repository)
        input.press(Key.Enter)
        input.assertTextContains("/daily-digest ")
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
        compose.runOnIdle { model.open(target) }
        waitMainIdle(5_000) { model.uiState.value.entry(target).text == text }
        val input = tag("message_input")
        input.performSemanticsAction(SemanticsActions.SetSelection) { assertTrue(it(3, 3, false)) }
        input.focus(assertSuccess = false)
        waitTag(suggestionTag, 5_000)
        fun selection() = input.selectionRange()
        assertEquals(TextRange(3), selection())
        val binding = ComposerInlineMention(0, text.length, skill)
        drafts[path] = plainDraftDocument(text, mentions = listOf(binding))
        compose.runOnIdle { model.open(target) }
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

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h180dp")
    fun replacingTheQuotedPassageClosesItsPickerEvenWithAnIdenticalNote() {
        withComposer { model, _, _ ->
            val target = ComposerTarget()
            val path = "/api/chat-drafts/composer"
            fun openQuote(quote: String): ComposerFeedbackBlock {
                drafts[path] =
                    EditableComposerDraft(
                            feedbackBlocks = listOf(ComposerFeedbackBlock("q", quote, "/rel")),
                        )
                        .draftDocument()
                compose.runOnIdle { model.open(target) }
                fun note() = model.uiState.value.draft(target)?.feedbackBlocks?.singleOrNull()
                waitMainIdle(5_000) { note()?.quote == quote }
                return checkNotNull(note())
            }
            val original = openQuote("First")
            tag("composer_quote_note_${original.id}").focus(assertSuccess = false)
            waitTag("composer-workflow-search", 5_000)
            val replacement = openQuote("Second")
            waitGone(hasTestTag("composer-workflow-search"), 5_000)
            tag("composer_quote_note_${replacement.id}").assertTextContains("/rel")
        }
    }

    @Test
    fun bindingAnExistingSkillLabelInAQuoteKeepsTheFocusedNoteAndSurroundingEditors(): Unit =
        withComposer { model, _, _ ->
            val target = ComposerTarget()
            val path = "/api/chat-drafts/composer"
            val label = skill.displayToken()
            val binding = ComposerInlineMention(0, label.length, skill)
            fun document(mentions: List<ComposerInlineMention>) =
                EditableComposerDraft(
                        feedbackBlocks =
                            listOf(ComposerFeedbackBlock("q", "Review", label, mentions)),
                        textGaps =
                            listOf(ComposerTextGap("a", label, mentions), ComposerTextGap("b")),
                    )
                    .draftDocument()
            fun draft() = model.uiState.value.draft(target)
            drafts[path] = document(emptyList())
            compose.runOnIdle { model.open(target) }
            waitMainIdle(5_000) { draft()?.hasFeedback == true }
            val initial = checkNotNull(draft())
            val noteId = initial.feedbackBlocks.single().id
            val gapId = initial.textGaps.first().id
            val input = tag("composer_quote_note_$noteId")
            input.performClick().performTextInputSelection(TextRange(3))
            waitTag("composer-workflow-popup", 5_000)
            drafts[path] = document(listOf(binding))
            compose.runOnIdle { model.open(target) }
            waitMainIdle(5_000) {
                draft()?.feedbackBlocks?.single()?.noteMentions == listOf(binding)
            }
            tag("composer-workflow-popup").assertDoesNotExist()
            input.assertIsFocused()
            assertEquals(TextRange(0), input.selectionRange())
            input.performTextInput("Use ")
            input.assertTextContains("Skill", substring = true)
            input.assertRawDraft("Use $label")
            assertEquals(listOf(binding.shiftedBy(4)), draft()?.blockContent(noteId)?.mentions)
            assertEquals(listOf(binding), draft()?.blockContent(gapId)?.mentions)
        }

    @Test
    fun enterCannotSelectAnOffscreenHighlightFromThePreviousPopup() =
        withComposer { model, feedback, repository ->
            val input = tag("message_input")
            input.performClick().performTextInput("/")
            waitExists(hasText("/daily-digest"), 5_000)
            input.press(Key.DirectionUp)
            assertDisplayed("/weekly-plan")
            showNotice(model, feedback)
            tag("composer-workflow-popup").assertDoesNotExist()
            promoteReview(repository)
            compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
            assertDisplayed("Recently used")
            text("/weekly-plan").assertIsNotDisplayed()
            input.press(Key.Enter)
            val actual =
                input.fetchSemanticsNode().config[SemanticsProperties.EditableText].text.trimEnd()
            assertEquals("/", actual)
        }

    private fun showNotice(model: ChatComposerModel, feedback: SnackbarHostState) {
        compose.runOnIdle {
            model.viewModelScope.launch {
                feedback.showSnackbar("Notice", duration = SnackbarDuration.Indefinite)
            }
        }
        waitMainIdle(5_000) { feedback.currentSnackbarData != null }
    }

    private fun promoteReview(repository: WorkflowRepository) {
        // An earlier accepted send can change the recent ordering during this visit.
        onIdle {
            val commands = sentWorkflowNames(wireMessage(listOf(textDraftPart("/review-changes"))))
            repository.recordUse(commands)
        }
        waitMainIdle(5_000) {
            repository.state.value.snapshot?.recent?.firstOrNull() ==
                ComposerWorkflowApiFixture.ReviewId
        }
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
                            fixture.service.workflowService,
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

    private fun item(id: String) = ComposerWorkflowChoice(id, "deploy-$id", null, null)
}
