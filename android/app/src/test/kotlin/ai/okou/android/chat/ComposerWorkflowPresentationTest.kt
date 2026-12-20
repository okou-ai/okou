package ai.okou.android.chat

import ai.okou.android.ComposerApiFixture
import ai.okou.android.ComposerWorkflowApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.SettingsSheet
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.workflows.ComposerWorkflow
import ai.okou.android.workflows.ComposerWorkflowService
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerWorkflowPresentationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private val alpha = item("alpha")
    private val beta = item("beta")

    @Test
    fun cachedRowsKeepTheirContentAndBoundsUntilTypingAndDeletionUseTheLatestData() {
        Picker(listOf(alpha, beta)).use { picker ->
            picker.mount()
            picker.awaitIdle()
            val alphaBounds = compose.onNodeWithText("/deploy-alpha").getUnclippedBoundsInRoot()
            val betaBounds = compose.onNodeWithText("/deploy-beta").getUnclippedBoundsInRoot()
            val renamed = alpha.copy(name = "deploy-alpha-new")
            picker.refresh(listOf(renamed, beta), listOf(beta.id))

            compose.onNodeWithText("Recently used").assertDoesNotExist()
            compose.onNodeWithText("/deploy-alpha-new").assertDoesNotExist()
            assertEquals(
                alphaBounds,
                compose.onNodeWithText("/deploy-alpha").getUnclippedBoundsInRoot(),
            )
            assertEquals(
                betaBounds,
                compose.onNodeWithText("/deploy-beta").getUnclippedBoundsInRoot(),
            )
            compose.onNodeWithText("/deploy-alpha").performClick()
            assertEquals(alpha, picker.selected)

            val search = compose.onNodeWithTag("composer-workflow-search")
            search.performClick().performTextInput("deploy")
            compose.waitUntilExactlyOneExists(hasText("/deploy-alpha-new"), 5_000)
            compose.onNodeWithText("/deploy-alpha").assertDoesNotExist()
            picker.refresh(listOf(beta), emptyList())
            compose.onNodeWithText("/deploy-alpha-new").assertIsDisplayed()

            search.performTextReplacement("")
            compose.waitUntilExactlyOneExists(hasText("/deploy-beta"), 5_000)
            compose.onNodeWithText("/deploy-alpha-new").assertDoesNotExist()
            compose.onNodeWithText("Recently used").assertDoesNotExist()
            compose.onNodeWithText("/deploy-beta").performClick()
            assertEquals(beta, picker.selected)
        }
    }

    @Test
    fun reopeningTheSameQueryAdoptsTheRefreshedCatalog() {
        Picker(listOf(alpha)).use { picker ->
            picker.mount()
            picker.awaitIdle()
            picker.refresh(listOf(beta), listOf(beta.id))
            compose.onNodeWithText("/deploy-alpha").assertIsDisplayed()
            compose.runOnIdle { picker.visible = false }
            compose.onNodeWithText("/deploy-alpha").assertDoesNotExist()
            compose.runOnIdle { picker.visible = true }
            picker.awaitIdle()
            compose.onNodeWithText("/deploy-beta").assertIsDisplayed()
            compose.onNodeWithText("/deploy-alpha").assertDoesNotExist()
        }
    }

    @Test
    fun firstResponsePopulatesLoadingWithoutAnotherKeystroke() {
        Picker(emptyList()).use { picker ->
            val response = CompletableDeferred<List<ComposerWorkflow>>()
            picker.read = { response.await() }
            picker.mount()
            compose.onNodeWithText("Loading workflows").assertIsDisplayed()
            compose.runOnIdle { response.complete(listOf(alpha)) }
            picker.awaitIdle()
            compose.onNodeWithText("/deploy-alpha").assertIsDisplayed()
        }
    }

    @Test
    fun confirmedEmptyIsRetainedUntilTheQueryChanges() {
        Picker(emptyList()).use { picker ->
            picker.mount()
            picker.awaitIdle()
            compose.onNodeWithText("No workflows available").assertIsDisplayed()
            picker.refresh(listOf(alpha), emptyList())
            compose.onNodeWithText("No workflows available").assertIsDisplayed()
            compose.onNodeWithText("/deploy-alpha").assertDoesNotExist()
            compose
                .onNodeWithTag("composer-workflow-search")
                .performClick()
                .performTextInput("deploy")
            compose.waitUntilExactlyOneExists(hasText("/deploy-alpha"), 5_000)
        }
    }

    @Test
    fun resumingAfterDenialAndRecoveryUsesOnlyTheNewlyAuthorizedRows() {
        Picker(listOf(alpha)).use { picker ->
            picker.mount()
            picker.awaitIdle()
            compose.onNodeWithText("/deploy-alpha").assertIsDisplayed()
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
            compose.waitUntilExactlyOneExists(hasText("/deploy-beta"), 5_000)
            compose.onNodeWithText("/deploy-alpha").assertDoesNotExist()
            compose.onNodeWithText("/deploy-beta").performClick()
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
            compose.onNodeWithText("/deploy-alpha").assertDoesNotExist()
            compose.onNodeWithText("Workflows are temporarily unavailable").assertIsDisplayed()
            compose.runOnIdle {
                picker.rows = listOf(beta)
                picker.read = { picker.rows }
                picker.catalog = picker.newCatalog()
            }
            picker.awaitIdle()
            compose.onNodeWithText("/deploy-beta").assertIsDisplayed()
            compose.onNodeWithText("/deploy-alpha").assertDoesNotExist()
            // Replace a usable owner too: the current query must not retain beta.
            compose.runOnIdle {
                picker.rows = listOf(alpha)
                picker.catalog = picker.newCatalog()
            }
            picker.awaitIdle()
            assertEquals(listOf(alpha), picker.catalog.state.value.snapshot?.workflows)
            compose.onNodeWithText("/deploy-alpha").assertIsDisplayed()
            compose.onNodeWithText("/deploy-beta").assertDoesNotExist()
        }
    }

    @Test
    fun firstVisibleSuggestionsUseUpdatesReceivedWhileSnackbarSuppressedThem() {
        withComposer { model, feedback ->
            showNotice(model, feedback)
            compose.onNodeWithTag("message_input").performClick().performTextInput("/")
            awaitMain { model.workflowCatalog?.state?.value?.snapshot != null }
            compose.onNodeWithTag("composer-workflow-popup").assertDoesNotExist()
            promoteReview(model)
            compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
            compose.waitUntilExactlyOneExists(hasTestTag("composer-workflow-popup"), 5_000)
            compose.onNodeWithText("Recently used").assertIsDisplayed()
            compose.onNodeWithText("/review-changes").assertIsDisplayed()
        }
    }

    @Test
    fun enterKeepsTheHighlightedTargetDuringAVisibleRefresh() {
        withComposer { model, _ ->
            val input = compose.onNodeWithTag("message_input")
            input.performClick().performTextInput("/")
            compose.waitUntilExactlyOneExists(hasText("/daily-digest"), 5_000)
            input.performKeyInput { pressKey(Key.DirectionDown) }
            promoteReview(model)
            input.performKeyInput { pressKey(Key.Enter) }
            input.assertTextContains("/daily-digest ")
        }
    }

    @Test
    fun enterCannotSelectAnOffscreenHighlightFromThePreviousPopup() {
        withComposer { model, feedback ->
            val input = compose.onNodeWithTag("message_input")
            input.performClick().performTextInput("/")
            compose.waitUntilExactlyOneExists(hasText("/daily-digest"), 5_000)
            input.performKeyInput { pressKey(Key.DirectionUp) }
            compose.onNodeWithText("/weekly-plan").assertIsDisplayed()
            showNotice(model, feedback)
            compose.onNodeWithTag("composer-workflow-popup").assertDoesNotExist()
            promoteReview(model)
            compose.runOnIdle { feedback.currentSnackbarData?.dismiss() }
            compose.onNodeWithText("Recently used").assertIsDisplayed()
            compose.onNodeWithText("/weekly-plan").assertIsNotDisplayed()
            input.performKeyInput { pressKey(Key.Enter) }
            assertEquals(
                "/",
                input.fetchSemanticsNode().config[SemanticsProperties.EditableText].text.trimEnd(),
            )
        }
    }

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

    private fun withComposer(test: (ChatComposerModel, SnackbarHostState) -> Unit) {
        ComposerApiFixture().use { fixture ->
            ComposerWorkflowApiFixture(fixture).apply { recent = emptyList() }
            val journal = ComposerJournalStore(compose.activity, temporary.root)
            val owners = ViewModelStore()
            var modelJob: Job? = null
            try {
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
                test(model, feedback)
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
            ComposerWorkflowCatalog(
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
