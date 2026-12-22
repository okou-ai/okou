package ai.okou.android.chat

import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ComposeRuleFixture
import ai.okou.android.ComposerApiFixture
import ai.okou.android.ComposerWorkflowApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.SettingsSheet
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.desc
import ai.okou.android.jsonResponse
import ai.okou.android.tag
import ai.okou.android.text
import ai.okou.android.waitExists
import ai.okou.android.waitGone
import ai.okou.android.waitTag
import ai.okou.android.withTestFontScale
import ai.okou.android.withTouchModeDisabled
import ai.okou.android.workflows.ComposerWorkflow
import ai.okou.android.workflows.ComposerWorkflowService
import ai.okou.android.workflows.ComposerWorkflowSnapshot
import ai.okou.android.workflows.WorkflowModel
import ai.okou.android.workflows.WorkflowRepository
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
internal class ComposerWorkflowPresentationTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private val alpha = item("alpha")
    private val beta = item("beta")
    private val skill =
        ComposerMentionTarget.WorkspaceSkill(
            CHAT_PROJECT,
            "release-check",
            "release-check/SKILL.md",
            "workspace",
        )
    private val queuePosition = LazyListState()
    private val queueWindowSize = mutableStateOf(IntSize(400, 800))

    @Test
    fun labelsAndOrderingStayStableButRenamesAndDeletionsRetireVisibleChoices() {
        Picker(listOf(alpha, beta)).use { picker ->
            picker.mount()
            picker.awaitIdle()
            val alphaBounds = text("/deploy-alpha").getUnclippedBoundsInRoot()
            val betaBounds = text("/deploy-beta").getUnclippedBoundsInRoot()
            val updated = alpha.copy(displayName = "New label")
            picker.refresh(listOf(updated, beta), listOf(beta.id))

            text("Recently used").assertDoesNotExist()
            text("New label").assertDoesNotExist()
            assertEquals(alphaBounds, text("/deploy-alpha").getUnclippedBoundsInRoot())
            assertEquals(betaBounds, text("/deploy-beta").getUnclippedBoundsInRoot())
            text("/deploy-alpha").performClick()
            assertEquals(alpha, picker.selected)

            val search = tag("composer-workflow-search")
            search.performClick().performTextInput("deploy")
            waitExists(hasText("New label"), 5_000)
            val renamed = updated.copy(name = "deploy-alpha-new")
            picker.refresh(listOf(renamed, beta), emptyList())
            text("/deploy-alpha").assertDoesNotExist()
            text("/deploy-alpha-new").assertIsDisplayed()
            picker.refresh(listOf(beta), emptyList())
            text("/deploy-alpha-new").assertDoesNotExist()
            text("/deploy-beta").assertIsDisplayed()

            search.performTextReplacement("")
            waitExists(hasText("/deploy-beta"), 5_000)
            text("/deploy-alpha-new").assertDoesNotExist()
            text("Recently used").assertDoesNotExist()
            text("/deploy-beta").performClick()
            assertEquals(beta, picker.selected)
        }
    }

    @Test
    fun deletingOneCommandRetainsOtherMatchesUntilTheNextQuery() {
        Picker(listOf(alpha, beta)).use { picker ->
            picker.mount()
            picker.awaitIdle()
            text("/deploy-alpha").assertIsDisplayed()
            text("/deploy-beta").assertIsDisplayed()

            val updated = beta.copy(displayName = "New title")
            picker.refresh(listOf(updated, item("gamma")), emptyList())
            text("/deploy-alpha").assertDoesNotExist()
            text("/deploy-beta").assertIsDisplayed()
            text("New title").assertDoesNotExist()
            text("/deploy-gamma").assertDoesNotExist()

            tag("composer-workflow-search").performClick().performTextInput("deploy")
            waitExists(hasText("/deploy-gamma"), 5_000)
            text("New title").assertIsDisplayed()
            text("/deploy-beta").performClick()
            assertEquals(updated, picker.selected)
        }
    }

    @Test
    fun theSameCommandWithANewIdReplacesTheVisibleRowWithoutTyping() {
        Picker(listOf(alpha, beta)).use { picker ->
            picker.mount()
            picker.awaitIdle()
            val replacement = alpha.copy(id = "private", displayName = "My deployment")
            picker.refresh(listOf(replacement, beta), emptyList())
            text("My deployment").assertIsDisplayed()
            text("/deploy-alpha").performClick()
            assertEquals(replacement, picker.selected)
            picker.refresh(listOf(alpha, beta), emptyList())
            text("My deployment").assertDoesNotExist()
            text("/deploy-alpha").performClick()
            assertEquals(alpha, picker.selected)
        }
    }

    @Test
    fun reopeningTheSameQueryAdoptsTheRefreshedCatalog() {
        Picker(listOf(alpha)).use { picker ->
            picker.mount()
            picker.awaitIdle()
            picker.refresh(listOf(alpha, beta), listOf(beta.id))
            text("/deploy-alpha").assertIsDisplayed()
            text("/deploy-beta").assertDoesNotExist()
            compose.runOnIdle { picker.visible = false }
            text("/deploy-alpha").assertDoesNotExist()
            compose.runOnIdle { picker.visible = true }
            picker.awaitIdle()
            text("/deploy-beta").assertIsDisplayed()
            text("/deploy-alpha").assertIsDisplayed()
        }
    }

    @Test
    fun firstResponsePopulatesLoadingWithoutAnotherKeystroke() {
        Picker(emptyList()).use { picker ->
            val response = CompletableDeferred<List<ComposerWorkflow>>()
            picker.read = { response.await() }
            picker.mount()
            text("Loading workflows").assertIsDisplayed()
            compose.runOnIdle { response.complete(listOf(alpha)) }
            picker.awaitIdle()
            text("/deploy-alpha").assertIsDisplayed()
        }
    }

    @Test
    fun confirmedEmptyIsRetainedUntilTheQueryChanges() {
        Picker(emptyList()).use { picker ->
            picker.mount()
            picker.awaitIdle()
            text("No workflows available").assertIsDisplayed()
            picker.refresh(listOf(alpha), emptyList())
            text("No workflows available").assertIsDisplayed()
            text("/deploy-alpha").assertDoesNotExist()
            tag("composer-workflow-search").performClick().performTextInput("deploy")
            waitExists(hasText("/deploy-alpha"), 5_000)
        }
    }

    @Test
    fun resumingAfterDenialAndRecoveryUsesOnlyTheNewlyAuthorizedRows() {
        Picker(listOf(alpha)).use { picker ->
            picker.mount()
            picker.awaitIdle()
            text("/deploy-alpha").assertIsDisplayed()
            val response = CompletableDeferred<List<ComposerWorkflow>>()
            compose.runOnIdle {
                picker.read = { response.await() }
                picker.catalog.refresh()
            }
            val scenario = compose.activityRule.scenario
            scenario.moveToState(Lifecycle.State.CREATED)
            response.completeExceptionally(ApiFailure.Http(403, null, null, null))
            picker.awaitCatalogIdle()
            assertNull(picker.catalog.state.value.snapshot)

            // A pending send can repopulate the catalog before UI collection resumes.
            compose.runOnUiThread {
                picker.read = { listOf(beta) }
                picker.catalog.accepted("/deploy-beta")
            }
            picker.awaitCatalogIdle()
            assertEquals(listOf(beta), picker.catalog.state.value.snapshot?.workflows)
            scenario.moveToState(Lifecycle.State.RESUMED)
            waitExists(hasText("/deploy-beta"), 5_000)
            text("/deploy-alpha").assertDoesNotExist()
            text("/deploy-beta").performClick()
            assertEquals(beta, picker.selected)
        }
    }

    @Test
    fun denialClearsTheRetainedPresentationAndReplacementOwnerUsesItsOwnData() {
        Picker(listOf(alpha)).use { picker ->
            picker.mount()
            picker.awaitIdle()
            compose.runOnIdle {
                picker.read = { throw ApiFailure.Http(403, null, null, null) }
                picker.catalog.refresh()
            }
            picker.awaitIdle()
            text("/deploy-alpha").assertDoesNotExist()
            text("Workflows are temporarily unavailable").assertIsDisplayed()
            compose.runOnIdle {
                picker.rows = listOf(beta)
                picker.read = { picker.rows }
                picker.catalog = picker.newCatalog()
            }
            picker.awaitIdle()
            text("/deploy-beta").assertIsDisplayed()
            text("/deploy-alpha").assertDoesNotExist()
            // Replace a usable owner too: the current query must not retain beta.
            compose.runOnIdle {
                picker.rows = listOf(alpha)
                picker.catalog = picker.newCatalog()
            }
            picker.awaitIdle()
            assertEquals(listOf(alpha), picker.catalog.state.value.snapshot?.workflows)
            text("/deploy-alpha").assertIsDisplayed()
            text("/deploy-beta").assertDoesNotExist()
        }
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
            text("/deploy-alpha").assertDoesNotExist()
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
                awaitMain { workflows.state.value.catalog?.singleOrNull()?.displayName == "After" }
                compose.runOnUiThread { workflows.searchVisibilityChanged(false) }
                val job = checkNotNull(workflows.viewModelScope.coroutineContext[Job])
                awaitMain { job.children.none { it.isActive } }
                val saved = Json.decodeFromString<ComposerWorkflowSnapshot>(file.readText())
                assertEquals(listOf(id), saved.recent)
                assertEquals("After", saved.workflows.single().displayName)
            },
        ) { model, _ ->
            tag("message_input").performClick().performTextInput("/")
            waitExists(hasText("After"), 5_000)
            // The ordinary background refresh must not change the first visible query.
            awaitMain {
                model.workflowCatalog?.state?.value?.snapshot?.workflows?.any {
                    it.displayName == "Review changes"
                } == true
            }
            text("After").assertIsDisplayed()
            text("Before").assertDoesNotExist()
            tag("message_input").performTextInput("review")
            waitExists(hasText("Review changes · Review the current changes"), 5_000)
        }
    }

    @Test
    fun firstVisibleSuggestionsUseUpdatesReceivedWhileSnackbarSuppressedThem() {
        withComposer { model, feedback ->
            showNotice(model, feedback)
            tag("message_input").performClick().performTextInput("/")
            awaitMain { model.workflowCatalog?.state?.value?.snapshot != null }
            tag("composer-workflow-popup").assertDoesNotExist()
            promoteReview(model)
            compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
            waitTag("composer-workflow-popup", 5_000)
            text("Recently used").assertIsDisplayed()
            text("/review-changes").assertIsDisplayed()
        }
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
            awaitMain { model.uiState.value.entry(target).text == text }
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
            awaitMain { model.uiState.value.mentions(target).isNotEmpty() }
            waitGone(hasTestTag(suggestionTag), 5_000)
            input.assertIsFocused()
            assertEquals(TextRange(0), selection())
            input.performTextInput("Use ")
            input.assertTextContains("Use $text")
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
                awaitMain { note()?.quote == quote }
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
    fun addingAQuoteWhileBrowsingWorkflowsFromPlusCancelsTheSelection() {
        withComposer { model, _ ->
            val target = ComposerTarget()
            fun notes() = model.uiState.value.draft(target)?.feedbackBlocks.orEmpty()
            fun refresh(vararg quotes: String) {
                drafts["/api/chat-drafts/composer"] =
                    EditableComposerDraft(
                            feedbackBlocks = quotes.map { ComposerFeedbackBlock(it, it, "note") },
                        )
                        .draftDocument()
                compose.runOnIdle { model.open(target) }
                awaitMain { notes().map { it.quote } == quotes.toList() }
            }

            refresh("A", "B")
            tag("composer_quote_note_${notes().first().id}").performClick().assertIsFocused()
            openWorkflowMenu()
            refresh("A", "B", "C")
            waitGone(hasTestTag("composer-workflow-search"), 5_000)
            assertEquals(listOf("note", "note", "note"), notes().map { it.noteText })
        }
    }

    @Test
    fun selectingAWorkflowFromPlusKeepsTheJustEmptiedEditorBetweenQuotes() {
        withComposer { model, _ ->
            val target = ComposerTarget()
            val label = skill.displayToken()
            val binding = ComposerInlineMention(0, label.length, skill)
            drafts["/api/chat-drafts/composer"] =
                EditableComposerDraft(
                        feedbackBlocks =
                            listOf(
                                ComposerFeedbackBlock("a", "A"),
                                ComposerFeedbackBlock("b", "B"),
                            ),
                        textGaps =
                            listOf(
                                ComposerTextGap("before"),
                                ComposerTextGap("middle", label, listOf(binding)),
                                ComposerTextGap("after"),
                            ),
                    )
                    .draftDocument()
            compose.runOnIdle { model.open(target) }
            fun draft() = model.uiState.value.draft(target)
            awaitMain { draft()?.feedbackBlocks?.size == 2 }
            val gap = checkNotNull(draft()).textGaps[1]
            val input = tag("composer_gap_${gap.id}")
            input.performClick().performTextReplacement("")
            awaitMain { draft()?.blockContent(gap.id)?.text == "" }
            openWorkflowMenu()
            text("/release-check").performClick()
            input.assertIsFocused().assertTextContains("/release-check ")
            assertEquals(ComposerInlineContent("/release-check "), draft()?.blockContent(gap.id))
            assertEquals(listOf("", ""), draft()?.feedbackBlocks?.map { it.noteText })
        }
    }

    private fun openWorkflowMenu() {
        tag("chat-options-button").performClick()
        tag("chat-options-workflows").performClick()
        waitTag("composer-workflow-search", 5_000)
        waitExists(hasText("/release-check"), 5_000)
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
            awaitMain { draft()?.hasFeedback == true }
            val initial = checkNotNull(draft())
            val noteId = initial.feedbackBlocks.single().id
            val gapId = initial.textGaps.first().id
            val input = tag("composer_quote_note_$noteId")
            input.performClick().performTextInputSelection(TextRange(3))
            waitTag("composer-workflow-popup", 5_000)

            drafts[path] = document(listOf(binding))
            compose.runOnIdle { model.open(target) }
            awaitMain { draft()?.feedbackBlocks?.single()?.noteMentions == listOf(binding) }
            tag("composer-workflow-popup").assertDoesNotExist()
            input.assertIsFocused()
            assertEquals(
                TextRange(0),
                input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
            )
            input.performTextInput("Use ")
            input.assertTextContains("Use $label")
            assertEquals(listOf(binding.shiftedBy(4)), draft()?.blockContent(noteId)?.mentions)
            assertEquals(listOf(binding), draft()?.blockContent(gapId)?.mentions)
        }
    }

    @Test
    fun enterKeepsTheHighlightedTargetDuringAVisibleRefresh() {
        withComposer { model, _ ->
            val input = tag("message_input")
            input.performClick().performTextInput("/")
            waitExists(hasText("/daily-digest"), 5_000)
            input.performKeyInput { pressKey(Key.DirectionDown) }
            promoteReview(model)
            input.performKeyInput { pressKey(Key.Enter) }
            input.assertTextContains("/daily-digest ")
        }
    }

    @Test
    fun enterCannotSelectAnOffscreenHighlightFromThePreviousPopup() {
        withComposer { model, feedback ->
            val input = tag("message_input")
            input.performClick().performTextInput("/")
            waitExists(hasText("/daily-digest"), 5_000)
            input.performKeyInput { pressKey(Key.DirectionUp) }
            text("/weekly-plan").assertIsDisplayed()
            showNotice(model, feedback)
            tag("composer-workflow-popup").assertDoesNotExist()
            promoteReview(model)
            compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
            text("Recently used").assertIsDisplayed()
            text("/weekly-plan").assertIsNotDisplayed()
            input.performKeyInput { pressKey(Key.Enter) }
            assertEquals(
                "/",
                input.fetchSemanticsNode().config[SemanticsProperties.EditableText].text.trimEnd(),
            )
        }
    }

    @Test
    fun queueRowGrowsWithItsTextAndKeepsTheSeparateSkipButton() {
        val multiline = "First line\nSecond line\nThird line"
        val rows =
            queueEntries(3).mapIndexed { index, entry ->
                val blocks =
                    when (index) {
                        0 -> emptyList()
                        2 -> listOf(HistoryBlock(HistoryBlockKind.Text, multiline))
                        else -> entry.message.blocks
                    }
                ConversationMessage(entry.message.copy(blocks = blocks))
            }
        showQueue(mutableStateOf(rows))

        queueItem(2).assertHasNoClickAction()
        val (single, supporting, wrapped) =
            (0..2).map { index ->
                val bounds = queueItem(index).assertIsDisplayed().getUnclippedBoundsInRoot()
                bounds.bottom - bounds.top
            }
        assertTrue(single < supporting)
        assertTrue(supporting < wrapped)

        val skip = compose.activity.getString(R.string.conversation_skip_automation)
        desc("$skip, $multiline")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .assertHeightIsEqualTo(48.dp)
            .assertWidthIsEqualTo(48.dp)
    }

    @Test
    fun keepsTheFirstVisibleRowWhenTheOpenPanelChangesLayout() {
        showQueue(mutableStateOf(queueEntries(40)))
        compose.runOnIdle { queuePosition.requestScrollToItem(16, scrollOffset = 13) }
        queueItem(16).assertIsDisplayed()

        listOf(IntSize(400, 440), IntSize(900, 800), IntSize(400, 800)).forEach { window ->
            compose.runOnIdle { queueWindowSize.value = window }
            queueItem(16).assertIsDisplayed()
            val header = tag("compact-panel-top-app-bar")
            if (window.height < 480) header.assertHeightIsEqualTo(64.dp)
            else header.assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(16, queuePosition.firstVisibleItemIndex)
                assertEquals(13, queuePosition.firstVisibleItemScrollOffset)
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w480dp-h280dp")
    fun shortQueueKeepsItsBackTargetAndCanScrollAtLargeTextSize() =
        withTestFontScale(2f, recreate = { compose.activityRule.scenario.recreate() }) {
            assertEquals(2f, compose.activity.resources.configuration.fontScale, 0f)
            queueWindowSize.value = IntSize(480, 280)
            showQueue(mutableStateOf(queueEntries(40)))
            val back = desc("Back")
            back.assertHeightIsEqualTo(48.dp)
            queue().performScrollToIndex(16)
            queueItem(16).assertIsDisplayed()
            text("Queue (40)").assertIsDisplayed()
            back.assertIsDisplayed()
        }

    @Test
    fun restoredPanelUsesTheLoadedQueueToChooseItsHeight() {
        val pendingEntries = mutableStateOf<List<ConversationMessage>>(emptyList())
        showQueue(pendingEntries)
        text("No queued items").assertIsDisplayed()

        compose.runOnIdle {
            queuePosition.requestScrollToItem(16, scrollOffset = 13)
            pendingEntries.value = queueEntries(40)
        }
        queueItem(16).assertIsDisplayed()
        queueItem(19).assertIsDisplayed()
        val openedTop = text("Queue (40)").getUnclippedBoundsInRoot().top

        compose.runOnIdle { pendingEntries.value = emptyList() }
        text("No queued items").assertIsDisplayed()
        assertEquals(openedTop, text("Queue (0)").getUnclippedBoundsInRoot().top)
    }

    @Test
    fun movesFocusToTheNextSurvivingRowOutsideTheViewportAfterABatchRemoval() =
        withTouchModeDisabled {
            val entries = mutableStateOf(queueEntries(40))
            showQueue(entries)
            queueItem(2).performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            queue().performScrollToIndex(16)
            queueItem(2).assertIsFocused()
            compose.runOnIdle {
                assertTrue(queuePosition.layoutInfo.visibleItemsInfo.none { it.key == "queued-3" })
                entries.value = entries.value.drop(1).filterNot { it.message.id == "queued-2" }
            }

            queueItem(3).assertIsDisplayed().assertIsFocused()
        }

    @Test
    fun movesFocusToThePreviousRowAndThenTheTitleWhenTheQueueEmpties() = withTouchModeDisabled {
        val entries = mutableStateOf(queueEntries(2))
        showQueue(entries)
        queueItem(1).performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        compose.runOnIdle { entries.value = entries.value.take(1) }
        queueItem(0).assertIsFocused()

        compose.runOnIdle { entries.value = emptyList() }
        text("Queue (0)").assertIsDisplayed().assertIsFocused()
        text("No queued items").assertIsDisplayed()
    }

    @Test
    fun skipFeedbackKeepsKeyboardFocusOnTheQueueRow() = withTouchModeDisabled {
        val feedback = SnackbarHostState()
        showQueue(mutableStateOf(queueEntries(3)), feedback)
        val row = queueItem(1)
        row.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val message = compose.activity.getString(R.string.conversation_skip_failed)
        compose.runOnIdle {
            compose.activity.lifecycleScope.launch {
                feedback.showSnackbar(message, duration = SnackbarDuration.Indefinite)
            }
        }
        text(message).assertIsDisplayed()
        row.assertIsFocused()
        queue().performScrollToIndex(2)
        val lastRowBounds = queueItem(2).assertIsDisplayed().getUnclippedBoundsInRoot()
        val noticeBounds =
            tag("queue_control_feedback").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(
            "Notice $noticeBounds covers the last queue row $lastRowBounds",
            lastRowBounds.bottom <= noticeBounds.top,
        )
        compose.runOnIdle { checkNotNull(feedback.currentSnackbarData).dismiss() }
        text(message).assertDoesNotExist()
        row.assertIsFocused()
    }

    private fun showQueue(
        entries: State<List<ConversationMessage>>,
        feedback: SnackbarHostState? = null,
    ) {
        compose.setContent {
            val window = LocalWindowInfo.current
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalWindowInfo provides
                    object : WindowInfo by window {
                        override val containerSize: IntSize
                            get() =
                                with(density) {
                                    IntSize(
                                        queueWindowSize.value.width.dp.roundToPx(),
                                        queueWindowSize.value.height.dp.roundToPx(),
                                    )
                                }
                    },
            ) {
                OkouTheme {
                    ConversationQueueModal(
                        entries.value,
                        null,
                        feedback?.takeIf { it.currentSnackbarData != null },
                        queuePosition,
                        onDismiss = {},
                    )
                }
            }
        }
    }

    private fun queueEntries(count: Int) =
        List(count) { index ->
            ConversationMessage(
                HistoryMessage(
                    id = "queued-$index",
                    runId = null,
                    role = HistoryRole.User,
                    blocks =
                        listOf(HistoryBlock(HistoryBlockKind.Text, "Waiting automation $index")),
                    queued = true,
                ),
            )
        }

    private fun queue() = tag("conversation_queue")

    private fun queueItem(index: Int) = tag("message_queued-$index")

    private fun showNotice(model: ChatComposerModel, feedback: SnackbarHostState) {
        compose.runOnIdle {
            model.viewModelScope.launch {
                feedback.showSnackbar("Notice", duration = SnackbarDuration.Indefinite)
            }
        }
        awaitMain { feedback.currentSnackbarData != null }
    }

    private fun promoteReview(model: ChatComposerModel) {
        // An earlier accepted send can change the recent ordering during this visit.
        val catalog = checkNotNull(model.workflowCatalog)
        compose.runOnIdle { catalog.accepted("/review-changes") }
        awaitMain {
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
                    ViewModelProvider.create(
                            owners,
                            viewModelFactory {
                                initializer {
                                    WorkflowModel(
                                        fixture.service.workflowService,
                                        { true },
                                        { throw it },
                                        commandCache = file,
                                    )
                                }
                            },
                        )[WorkflowModel::class.java]
                }
                prepare(fixture, workflows, file)
                val model = compose.runOnUiThread {
                    ViewModelProvider.create(
                            owners,
                            viewModelFactory {
                                initializer {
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
                            },
                        )[ChatComposerModel::class]
                        .also { modelJob = it.viewModelScope.coroutineContext[Job] }
                }
                val target = ComposerTarget()
                val feedback = SnackbarHostState()
                compose.runOnUiThread { model.open(target) }
                compose.setContent {
                    OkouTheme(false) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                            ChatComposerField(model, target, conversationSnackbar = feedback)
                        }
                    }
                }
                awaitMain { model.uiState.value.journal != null }
                fixture.test(model, feedback)
            } finally {
                try {
                    compose.activityRule.scenario.close()
                } finally {
                    try {
                        compose.runOnUiThread { owners.clear() }
                        modelJob?.let { job -> awaitMain { job.isCompleted } }
                    } finally {
                        runBlocking { journal.close() }
                    }
                }
            }
        }
    }

    private fun awaitMain(condition: () -> Boolean) {
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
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

        fun mount() {
            compose.setContent {
                OkouTheme(false) {
                    val state = rememberComposerSuggestionPickerState()
                    if (visible) {
                        SettingsSheet(
                            "Workflows",
                            onDismiss = { visible = false },
                            alwaysFullScreen = true,
                        ) {
                            ComposerWorkflowPickerContent(catalog, state) { selected = it }
                        }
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

        fun awaitCatalogIdle() = awaitMain { job.children.none { it.isActive } }

        override fun close() = scope.cancel()
    }

    private fun item(id: String) = ComposerWorkflow(id, "deploy-$id", null, null)
}
