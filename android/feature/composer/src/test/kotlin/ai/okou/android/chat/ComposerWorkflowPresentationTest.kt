package ai.okou.android.chat

import ai.okou.android.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ComposerWorkflowPresentationTest : ActivityFileFixture() {
    private val alpha = item("alpha")
    private val beta = item("beta")

    private fun withPicker(vararg commands: ComposerWorkflowChoice, block: (Picker) -> Unit) {
        val picker = Picker(commands.toList())
        picker.mount()
        compose.waitForIdle()
        block(picker)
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
            updateAndSettle { picker.visible = true }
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
            updateAndSettle { catalog.publish(updated, recentIds) }
            assertEquals(updated, catalog.current().snapshot?.workflows)
            assertEquals(recentIds, catalog.current().snapshot?.recent)
        }

        fun select(expected: ComposerWorkflowChoice) {
            text("/${expected.name}").performClick()
            assertEquals(expected, selected)
        }

        fun deny() {
            updateAndSettle { catalog.deny() }
        }

        fun replaceCatalog(rows: List<ComposerWorkflowChoice>) {
            updateAndSettle { catalog = FakeCatalog(rows) }
        }
    }

    private fun item(id: String) = ComposerWorkflowChoice(id, "deploy-$id")
}
