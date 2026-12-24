package ai.okou.android.chat

import ai.okou.android.ActivityFileFixture
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ComposerApiFixture
import ai.okou.android.ComposerWorkflowApiFixture
import ai.okou.android.SettingsSheet
import ai.okou.android.api.httpError
import ai.okou.android.jsonResponse
import ai.okou.android.setOkouContent
import ai.okou.android.testModel
import ai.okou.android.waitMainIdle
import ai.okou.android.workflows.ComposerWorkflow
import ai.okou.android.workflows.ComposerWorkflowService
import ai.okou.android.workflows.ComposerWorkflowSnapshot
import ai.okou.android.workflows.WorkflowDirectoryState
import ai.okou.android.workflows.WorkflowModel
import ai.okou.android.workflows.WorkflowRepository
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ComposerWorkflowPresentationTest : ActivityFileFixture() {
    private val alpha = item("alpha")
    private val beta = item("beta")
    private val skill =
        ComposerMentionTarget.WorkspaceSkill(
            CHAT_PROJECT,
            "release-check",
            "release-check/SKILL.md",
            "workspace",
        )

    private fun withPicker(vararg commands: ComposerWorkflow, block: (Picker) -> Unit) =
        Picker(commands.toList()).use { picker ->
            picker.mount()
            picker.awaitIdle()
            block(picker)
        }

    @Test
    fun lateWorkflowRowsFollowVisibleSkillsAndRetainTheReadersAnchor() {
        val position = LazyListState()
        val presentation = WorkflowSuggestionPresentation("")
        var state by mutableStateOf(WorkflowDirectoryState())
        var skills by mutableStateOf<ComposerSkills>(ComposerSkills.Loading)
        compose.setOkouContent {
            val displayed = presentation.display(state, skills)
            SideEffect { presentation.commit(displayed, visible = true) }
            Box(Modifier.height(96.dp)) {
                ComposerWorkflowRows(
                    displayed.directory,
                    displayed.candidates,
                    position,
                    highlighted = null,
                    focusableRows = false,
                ) {}
            }
        }
        assertDisplayed("Loading skills")
        val rows = (1..5).map { ComposerSkill(skill.copy(name = "check-$it")) }
        compose.runOnIdle { skills = ComposerSkills.Loaded(rows) }
        assertDisplayed("/check-1")
        val bounds = text("/check-1").getUnclippedBoundsInRoot()
        compose.runOnIdle {
            state =
                WorkflowDirectoryState(
                    ComposerWorkflowSnapshot(listOf(alpha, beta), listOf(beta.id)),
                )
        }
        assertEquals(bounds, text("/check-1").getUnclippedBoundsInRoot())
        compose.runOnIdle {
            assertFalse(position.canScrollBackward)
            position.requestScrollToItem(1)
        }
        assertDisplayed("/check-2")
        compose.runOnIdle {
            skills = ComposerSkills.Loaded(rows.drop(1))
        }
        assertDisplayed("/check-2")
        compose.runOnIdle { assertEquals(0, position.firstVisibleItemIndex) }
        compose.runOnIdle { position.requestScrollToItem(4) }
        assertDisplayed("/deploy-beta")
    }

    @Test
    fun labelsAndOrderingStayStableButRenamesAndDeletionsRetireVisibleChoices() =
        withPicker(alpha, beta) { picker ->
            val alphaBounds = text("/deploy-alpha").getUnclippedBoundsInRoot()
            val betaBounds = text("/deploy-beta").getUnclippedBoundsInRoot()
            val updated = alpha.copy(displayName = "New label")
            picker.refresh(listOf(updated, beta), listOf(beta.id))
            assertMissing("Recently used", "New label")
            assertEquals(alphaBounds, text("/deploy-alpha").getUnclippedBoundsInRoot())
            assertEquals(betaBounds, text("/deploy-beta").getUnclippedBoundsInRoot())
            text("/deploy-alpha").performClick()
            assertEquals(alpha, picker.selected)
            val search = tag("composer-workflow-search")
            search.performClick().performTextInput("deploy")
            waitExists(hasText("New label"), 5_000)
            val renamed = updated.copy(name = "deploy-alpha-new")
            picker.refresh(listOf(renamed, beta), emptyList())
            assertMissing("/deploy-alpha")
            assertDisplayed("/deploy-alpha-new")
            picker.refresh(listOf(beta), emptyList())
            assertMissing("/deploy-alpha-new")
            assertDisplayed("/deploy-beta")
            search.performTextReplacement("")
            waitExists(hasText("/deploy-beta"), 5_000)
            assertMissing("/deploy-alpha-new", "Recently used")
            text("/deploy-beta").performClick()
            assertEquals(beta, picker.selected)
        }

    @Test
    fun deletingOneCommandRetainsOtherMatchesUntilTheNextQuery() =
        withPicker(alpha, beta) { picker ->
            assertDisplayed("/deploy-alpha", "/deploy-beta")
            val updated = beta.copy(displayName = "New title")
            picker.refresh(listOf(updated, item("gamma")), emptyList())
            assertMissing("/deploy-alpha")
            assertDisplayed("/deploy-beta")
            assertMissing("New title", "/deploy-gamma")
            tag("composer-workflow-search").performClick().performTextInput("deploy")
            waitExists(hasText("/deploy-gamma"), 5_000)
            assertDisplayed("New title")
            text("/deploy-beta").performClick()
            assertEquals(updated, picker.selected)
        }

    @Test
    fun theSameCommandWithANewIdReplacesTheVisibleRowWithoutTyping() =
        withPicker(alpha, beta) { picker ->
            val replacement = alpha.copy(id = "private", displayName = "My deployment")
            picker.refresh(listOf(replacement, beta), emptyList())
            assertDisplayed("My deployment")
            text("/deploy-alpha").performClick()
            assertEquals(replacement, picker.selected)
            picker.refresh(listOf(alpha, beta), emptyList())
            assertMissing("My deployment")
            text("/deploy-alpha").performClick()
            assertEquals(alpha, picker.selected)
        }

    @Test
    fun reopeningTheSameQueryAdoptsTheRefreshedCatalog() =
        withPicker(alpha) { picker ->
            picker.refresh(listOf(alpha, beta), listOf(beta.id))
            assertDisplayed("/deploy-alpha")
            assertMissing("/deploy-beta")
            compose.runOnIdle { picker.visible = false }
            assertMissing("/deploy-alpha")
            compose.runOnIdle { picker.visible = true }
            picker.awaitIdle()
            assertDisplayed("/deploy-beta", "/deploy-alpha")
        }

    @Test
    fun firstResponsePopulatesLoadingWithoutAnotherKeystroke(): Unit =
        Picker(emptyList()).use { picker ->
            val response = CompletableDeferred<List<ComposerWorkflow>>()
            picker.read = { response.await() }
            picker.mount()
            assertDisplayed("Loading workflows")
            compose.runOnIdle { response.complete(listOf(alpha)) }
            picker.awaitIdle()
            assertDisplayed("/deploy-alpha")
        }

    @Test
    fun confirmedEmptyIsRetainedUntilTheQueryChanges() =
        withPicker() { picker ->
            assertDisplayed("No workflows available")
            picker.refresh(listOf(alpha), emptyList())
            assertDisplayed("No workflows available")
            assertMissing("/deploy-alpha")
            tag("composer-workflow-search").performClick().performTextInput("deploy")
            waitExists(hasText("/deploy-alpha"), 5_000)
        }

    @Test
    fun resumingAfterDenialAndRecoveryUsesOnlyTheNewlyAuthorizedRows() =
        withPicker(alpha) { picker ->
            assertDisplayed("/deploy-alpha")
            val response = CompletableDeferred<List<ComposerWorkflow>>()
            compose.runOnIdle {
                picker.read = { response.await() }
                picker.catalog.refresh()
            }
            val scenario = compose.activityRule.scenario
            scenario.moveToState(Lifecycle.State.CREATED)
            response.completeExceptionally(httpError(403))
            picker.awaitCatalogIdle()
            assertNull(picker.catalog.state.value.snapshot)
            // A pending send can repopulate the catalog before UI collection resumes.
            compose.runOnUiThread {
                picker.read = { listOf(beta) }
                picker.catalog.accepted(wireMessage(listOf(textDraftPart("/deploy-beta"))))
            }
            picker.awaitCatalogIdle()
            assertEquals(listOf(beta), picker.catalog.state.value.snapshot?.workflows)
            scenario.moveToState(Lifecycle.State.RESUMED)
            waitExists(hasText("/deploy-beta"), 5_000)
            assertMissing("/deploy-alpha")
            text("/deploy-beta").performClick()
            assertEquals(beta, picker.selected)
        }

    @Test
    fun denialClearsTheRetainedPresentationAndReplacementOwnerUsesItsOwnData() =
        withPicker(alpha) { picker ->
            compose.runOnIdle {
                picker.read = { throw httpError(403) }
                picker.catalog.refresh()
            }
            picker.awaitIdle()
            assertMissing("/deploy-alpha")
            assertDisplayed("Workflows are temporarily unavailable")
            compose.runOnIdle {
                picker.rows = listOf(beta)
                picker.read = { picker.rows }
                picker.catalog = picker.newCatalog()
            }
            picker.awaitIdle()
            assertDisplayed("/deploy-beta")
            assertMissing("/deploy-alpha")
            // Replace a usable owner too: the current query must not retain beta.
            compose.runOnIdle {
                picker.rows = listOf(alpha)
                picker.catalog = picker.newCatalog()
            }
            picker.awaitIdle()
            assertEquals(listOf(alpha), picker.catalog.state.value.snapshot?.workflows)
            assertDisplayed("/deploy-alpha")
            assertMissing("/deploy-beta")
        }

    @Test
    fun firstSlashRestoresDiskCommandsWhileWorkspaceSearchIsPending() {
        val response = CompletableDeferred<Unit>()
        withComposer(
            prepare = { fixture, workflows, file ->
                val _ = file.parentFile?.mkdirs()
                val cached = ComposerWorkflowSnapshot(listOf(alpha), emptyList())
                file.writeText(Json.encodeToString(cached))
                fixture.chats.searchWorkflows = {
                    runBlocking { response.await() }
                    jsonResponse("[]")
                }
                compose.runOnUiThread {
                    workflows.foregroundChanged(true)
                    workflows.searchVisibilityChanged(true)
                }
            },
        ) { _, _ ->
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
                    jsonResponse(
                        """[{"id":"$id","name":"review-changes","displayName":"After","description":null,"visibility":"private","ownerUserId":"user-a","createdAt":"2026-04-01T12:00:00.000Z","canManage":true,"canPublish":true,"official":null,"shadowedBy":null,"importSource":null}]""",
                    )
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
        ) { model, _ ->
            tag("message_input").performClick().performTextInput("/")
            waitExists(hasText("After"), 5_000)
            // The ordinary background refresh must not change the first visible query.
            waitMainIdle(5_000) {
                model.workflowCatalog?.state?.value?.snapshot?.workflows?.any {
                    it.displayName == "Review changes"
                } == true
            }
            assertDisplayed("After")
            assertMissing("Before")
            tag("message_input").performTextInput("review")
            waitExists(hasText("Review changes") and hasText("Review the current changes"), 5_000)
        }
    }

    @Test
    fun firstVisibleSuggestionsUseUpdatesReceivedWhileSnackbarSuppressedThem() =
        withComposer { model, feedback ->
            showNotice(model, feedback)
            tag("message_input").performClick().performTextInput("/")
            waitMainIdle(5_000) { model.workflowCatalog?.state?.value?.snapshot != null }
            tag("composer-workflow-popup").assertDoesNotExist()
            promoteReview(model)
            compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
            waitTag("composer-workflow-popup", 5_000)
            assertDisplayed("Recently used", "/review-changes")
        }

    @Test
    fun enterKeepsTheHighlightedTargetDuringAVisibleRefresh() = withComposer { model, _ ->
        val input = tag("message_input")
        input.performClick().performTextInput("/")
        waitExists(hasText("/daily-digest"), 5_000)
        input.performKeyInput { pressKey(Key.DirectionDown) }
        promoteReview(model)
        input.performKeyInput { pressKey(Key.Enter) }
        input.assertTextContains("/daily-digest ")
    }

    @Test
    fun aRemoteSkillReplacingIdenticalPlainTextMovesTheCaretOutsideTheBinding() {
        verifySkillRefresh("composer-workflow-popup")
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h180dp")
    fun aRemoteSkillClosesTheFullScreenPickerAndReturnsFocusToTheEditor() {
        verifySkillRefresh("composer-workflow-search")
    }

    private fun verifySkillRefresh(suggestionTag: String) {
        withComposer { model, _ ->
            val target = ComposerTarget()
            val path = "/api/chat-drafts/composer"
            val text = skill.displayToken()
            drafts[path] = plainDraftDocument(text)
            compose.runOnIdle { model.open(target) }
            waitMainIdle(5_000) { model.uiState.value.entry(target).text == text }
            val input = tag("message_input")
            input.performSemanticsAction(SemanticsActions.SetSelection) {
                assertTrue(it(3, 3, false))
            }
            input.performSemanticsAction(SemanticsActions.RequestFocus)
            waitTag(suggestionTag, 5_000)
            fun selection() =
                input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]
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
            assertEquals(
                "Use $text",
                input.fetchSemanticsNode().config[SemanticsProperties.InputText].text,
            )
            assertEquals(
                listOf(ComposerInlineMention(4, 4 + text.length, skill)),
                model.uiState.value.mentions(target),
            )
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h180dp")
    fun replacingTheQuotedPassageClosesItsPickerEvenWithAnIdenticalNote() {
        withComposer { model, _ ->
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
            tag("composer_quote_note_${original.id}")
                .performSemanticsAction(SemanticsActions.RequestFocus)
            waitTag("composer-workflow-search", 5_000)
            val replacement = openQuote("Second")
            waitGone(hasTestTag("composer-workflow-search"), 5_000)
            tag("composer_quote_note_${replacement.id}").assertTextContains("/rel")
        }
    }

    @Test
    fun bindingAnExistingSkillLabelInAQuoteKeepsTheFocusedNoteAndSurroundingEditors() {
        withComposer { model, _ ->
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
            assertEquals(
                TextRange(0),
                input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
            )
            input.performTextInput("Use ")
            input.assertTextContains("Skill", substring = true)
            assertEquals(
                "Use $label",
                input.fetchSemanticsNode().config[SemanticsProperties.InputText].text,
            )
            assertEquals(listOf(binding.shiftedBy(4)), draft()?.blockContent(noteId)?.mentions)
            assertEquals(listOf(binding), draft()?.blockContent(gapId)?.mentions)
        }
    }

    @Test
    fun enterCannotSelectAnOffscreenHighlightFromThePreviousPopup() =
        withComposer { model, feedback ->
            val input = tag("message_input")
            input.performClick().performTextInput("/")
            waitExists(hasText("/daily-digest"), 5_000)
            input.performKeyInput { pressKey(Key.DirectionUp) }
            assertDisplayed("/weekly-plan")
            showNotice(model, feedback)
            tag("composer-workflow-popup").assertDoesNotExist()
            promoteReview(model)
            compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
            assertDisplayed("Recently used")
            text("/weekly-plan").assertIsNotDisplayed()
            input.performKeyInput { pressKey(Key.Enter) }
            assertEquals(
                "/",
                input.fetchSemanticsNode().config[SemanticsProperties.EditableText].text.trimEnd(),
            )
        }

    private fun showNotice(model: ChatComposerModel, feedback: SnackbarHostState) {
        compose.runOnIdle {
            model.viewModelScope.launch {
                feedback.showSnackbar("Notice", duration = SnackbarDuration.Indefinite)
            }
        }
        waitMainIdle(5_000) { feedback.currentSnackbarData != null }
    }

    private fun promoteReview(model: ChatComposerModel) {
        // An earlier accepted send can change the recent ordering during this visit.
        val catalog = checkNotNull(model.workflowCatalog)
        compose.runOnIdle {
            catalog.accepted(wireMessage(listOf(textDraftPart("/review-changes"))))
        }
        waitMainIdle(5_000) {
            catalog.state.value.snapshot?.recent?.firstOrNull() ==
                ComposerWorkflowApiFixture.ReviewId
        }
    }

    private fun withComposer(
        prepare: (ComposerApiFixture, WorkflowModel, File) -> Unit = { _, _, _ -> },
        test: ComposerApiFixture.(ChatComposerModel, SnackbarHostState) -> Unit,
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
                                workflowCatalog = workflows.repository,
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
                fixture.test(model, feedback)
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

    private inner class Picker(initial: List<ComposerWorkflow>) : AutoCloseable {
        private val job = SupervisorJob()
        private val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        var rows = initial
        var recent = emptyList<String>()
        var read: suspend () -> List<ComposerWorkflow> = { rows }
        var visible by mutableStateOf(true)
        var catalog by mutableStateOf(newCatalog())
        var selected: ComposerWorkflow? = null

        fun newCatalog() =
            WorkflowRepository(
                object : ComposerWorkflowService {
                    override suspend fun composerWorkflows() = read()

                    override suspend fun recentComposerWorkflows() = recent

                    override suspend fun recordComposerWorkflowUse(ids: List<String>) = ids
                },
                temporary.newFile(),
                scope,
                { true },
                { throw it },
            )

        fun mount() = compose.setOkouContent {
            val state = rememberComposerSuggestionPickerState()
            if (visible) {
                SettingsSheet(
                    "Workflows",
                    onDismiss = { visible = false },
                    alwaysFullScreen = true,
                ) {
                    ComposerWorkflowPickerContent(catalog, state) {
                        selected = (it as WorkflowMatch).workflow
                    }
                }
            }
        }

        fun refresh(updated: List<ComposerWorkflow>, recentIds: List<String>) {
            compose.runOnIdle {
                rows = updated
                recent = recentIds
                catalog.refresh()
            }
            awaitIdle()
            assertEquals(updated, catalog.state.value.snapshot?.workflows)
            assertEquals(recentIds, catalog.state.value.snapshot?.recent)
        }

        fun awaitIdle() {
            compose.waitForIdle()
            awaitCatalogIdle()
            compose.waitForIdle()
        }

        fun awaitCatalogIdle() = waitMainIdle(5_000) { job.children.none { it.isActive } }

        override fun close() = scope.cancel()
    }

    private fun item(id: String) = ComposerWorkflow(id, "deploy-$id", null, null)
}
