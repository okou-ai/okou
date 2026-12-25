package ai.okou.android.chat

import ai.okou.android.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    private fun withPicker(vararg commands: ComposerWorkflowChoice, block: (Picker) -> Unit) {
        val picker = Picker(commands.toList())
        picker.mount()
        compose.waitForIdle()
        block(picker)
    }

    @Test
    fun lateWorkflowRowsFollowVisibleSkillsAndRetainTheReadersAnchor() {
        val position = LazyListState()
        val presentation = WorkflowSuggestionPresentation("")
        var state by mutableStateOf(ComposerWorkflowState())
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
        val bounds = text("/check-1").bounds()
        compose.runOnIdle {
            val snapshot = ComposerWorkflowCatalogSnapshot(listOf(alpha, beta), listOf(beta.id))
            state = ComposerWorkflowState(snapshot)
        }
        assertEquals(bounds, text("/check-1").bounds())
        compose.runOnIdle {
            assertFalse(position.canScrollBackward)
            position.requestScrollToItem(1)
        }
        assertDisplayed("/check-2")
        onIdle { skills = ComposerSkills.Loaded(rows.drop(1)) }
        assertDisplayed("/check-2")
        compose.runOnIdle { assertEquals(0, position.firstVisibleItemIndex) }
        compose.runOnIdle { position.requestScrollToItem(4) }
        assertDisplayed("/deploy-beta")
    }

    @Test
    fun labelsAndOrderingStayStableButRenamesAndDeletionsRetireVisibleChoices() =
        withPicker(alpha, beta) { picker ->
            val alphaBounds = text("/deploy-alpha").bounds()
            val betaBounds = text("/deploy-beta").bounds()
            val updated = alpha.copy(displayName = "New label")
            picker.publish(listOf(updated, beta), listOf(beta.id))
            assertMissing("Recently used", "New label")
            assertEquals(alphaBounds, text("/deploy-alpha").bounds())
            assertEquals(betaBounds, text("/deploy-beta").bounds())
            picker.select(alpha)
            val search = tag("composer-workflow-search")
            search.performClick().performTextInput("deploy")
            waitExists(hasText("New label"), 5_000)
            val renamed = updated.copy(name = "deploy-alpha-new")
            picker.publish(listOf(renamed, beta))
            assertMissing("/deploy-alpha")
            assertDisplayed("/deploy-alpha-new")
            picker.publish(listOf(beta))
            assertMissing("/deploy-alpha-new")
            assertDisplayed("/deploy-beta")
            search.performTextReplacement("")
            waitExists(hasText("/deploy-beta"), 5_000)
            assertMissing("/deploy-alpha-new", "Recently used")
            picker.select(beta)
        }

    @Test
    fun deletingOneCommandRetainsOtherMatchesUntilTheNextQuery() =
        withPicker(alpha, beta) { picker ->
            assertDisplayed("/deploy-alpha", "/deploy-beta")
            val updated = beta.copy(displayName = "New title")
            picker.publish(listOf(updated, item("gamma")))
            assertMissing("/deploy-alpha")
            assertDisplayedWithout("/deploy-beta", "New title", "/deploy-gamma")
            tag("composer-workflow-search").performClick().performTextInput("deploy")
            waitExists(hasText("/deploy-gamma"), 5_000)
            assertDisplayed("New title")
            picker.select(updated)
        }

    @Test
    fun theSameCommandWithANewIdReplacesTheVisibleRowWithoutTyping() =
        withPicker(alpha, beta) { picker ->
            val replacement = alpha.copy(id = "private", displayName = "My deployment")
            picker.publish(listOf(replacement, beta))
            assertDisplayed("My deployment")
            picker.select(replacement)
            picker.publish(listOf(alpha, beta))
            assertMissing("My deployment")
            picker.select(alpha)
        }

    @Test
    fun reopeningTheSameQueryAdoptsTheRefreshedCatalog() =
        withPicker(alpha) { picker ->
            picker.publish(listOf(alpha, beta), listOf(beta.id))
            assertDisplayedWithout("/deploy-alpha", "/deploy-beta")
            compose.runOnIdle { picker.visible = false }
            assertMissing("/deploy-alpha")
            compose.runOnIdle { picker.visible = true }
            compose.waitForIdle()
            assertDisplayed("/deploy-beta", "/deploy-alpha")
        }

    @Test
    fun firstResponsePopulatesLoadingWithoutAnotherKeystroke() {
        val picker = Picker(null)
        picker.mount()
        assertDisplayed("Loading workflows")
        picker.publish(listOf(alpha))
        assertDisplayed("/deploy-alpha")
    }

    @Test
    fun confirmedEmptyIsRetainedUntilTheQueryChanges() =
        withPicker() { picker ->
            assertDisplayed("No workflows available")
            picker.publish(listOf(alpha))
            assertDisplayedWithout("No workflows available", "/deploy-alpha")
            tag("composer-workflow-search").performClick().performTextInput("deploy")
            waitExists(hasText("/deploy-alpha"), 5_000)
        }

    @Test
    fun resumingAfterDenialAndRecoveryUsesOnlyTheNewlyAuthorizedRows() =
        withPicker(alpha) { picker ->
            assertDisplayed("/deploy-alpha")
            val scenario = compose.activityRule.scenario
            scenario.moveToState(Lifecycle.State.CREATED)
            compose.runOnUiThread { picker.catalog.deny() }
            assertNull(picker.catalog.current().snapshot)
            // A pending send can repopulate the catalog before UI collection resumes.
            compose.runOnUiThread { picker.catalog.publish(listOf(beta)) }
            assertEquals(listOf(beta), picker.catalog.current().snapshot?.workflows)
            scenario.moveToState(Lifecycle.State.RESUMED)
            waitExists(hasText("/deploy-beta"), 5_000)
            assertMissing("/deploy-alpha")
            picker.select(beta)
        }

    @Test
    fun denialClearsTheRetainedPresentationAndReplacementOwnerUsesItsOwnData() =
        withPicker(alpha) { picker ->
            picker.deny()
            assertMissing("/deploy-alpha")
            assertDisplayed("Workflows are temporarily unavailable")
            picker.replaceCatalog(listOf(beta))
            assertDisplayedWithout("/deploy-beta", "/deploy-alpha")
            // Replace a usable owner too: the current query must not retain beta.
            picker.replaceCatalog(listOf(alpha))
            assertEquals(listOf(alpha), picker.catalog.current().snapshot?.workflows)
            assertDisplayedWithout("/deploy-alpha", "/deploy-beta")
        }

    private class FakeCatalog(initial: List<ComposerWorkflowChoice>?) : ComposerWorkflowCatalog {
        private val state =
            MutableStateFlow(
                ComposerWorkflowState(
                    snapshot = initial?.let { ComposerWorkflowCatalogSnapshot(it, emptyList()) },
                ),
            )
        override val updates = state

        override fun current() = state.value

        override suspend fun showSuggestions(threadId: String?) = awaitCancellation()

        fun publish(workflows: List<ComposerWorkflowChoice>, recent: List<String> = emptyList()) {
            state.value =
                state.value.copy(
                    snapshot = ComposerWorkflowCatalogSnapshot(workflows, recent),
                    failed = false,
                )
        }

        fun deny() {
            state.value =
                ComposerWorkflowState(
                    snapshot = null,
                    failed = true,
                    accessGeneration = state.value.accessGeneration + 1,
                )
        }
    }

    private inner class Picker(initial: List<ComposerWorkflowChoice>?) {
        var visible by mutableStateOf(true)
        var catalog by mutableStateOf(FakeCatalog(initial))
        var selected: ComposerWorkflowChoice? = null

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

        fun publish(updated: List<ComposerWorkflowChoice>, recentIds: List<String> = emptyList()) {
            compose.runOnIdle { catalog.publish(updated, recentIds) }
            compose.waitForIdle()
            assertEquals(updated, catalog.current().snapshot?.workflows)
            assertEquals(recentIds, catalog.current().snapshot?.recent)
        }

        fun select(expected: ComposerWorkflowChoice) {
            text("/${expected.name}").performClick()
            assertEquals(expected, selected)
        }

        fun deny() {
            compose.runOnIdle { catalog.deny() }
            compose.waitForIdle()
        }

        fun replaceCatalog(rows: List<ComposerWorkflowChoice>) {
            compose.runOnIdle { catalog = FakeCatalog(rows) }
            compose.waitForIdle()
        }
    }

    private fun item(id: String) = ComposerWorkflowChoice(id, "deploy-$id")
}
