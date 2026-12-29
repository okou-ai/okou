package ai.okou.android

import ai.okou.android.chat.*
import android.os.Looper
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

internal class WorkflowReturnRootTest : WorkflowRootTestFixture() {
    @Test
    fun pendingDraftHandoffSurvivesRecreationAndReturnsToItsOriginatingTab() {
        app.gate.signalAndAwait { waitFor("Personal chat") }
        openWorkflowDetail()
        val instructions = tag("workflow_tab_instructions").assertIsSelected()
        val requestGate = LatchGate()
        app.fixture.beforeDraftRead = { requestGate.hold() }
        val scenario = compose.activityRule.scenario
        try {
            tag("workflow_use").assertEnabledAndClick()
            waitIdle { requestGate.started.count == 0L }
            tag("workflow_tab_automations").performClick().assertIsSelected()
            tag("workflow_toggle_weekday").assertIsNotEnabled()
            ruleNode("weekday", "Edit").assertIsNotEnabled()
            scenario.recreate()
            awaitTag("workflow_use").assertIsNotEnabled()
            val drafts = checkNotNull(readySession().entries.workflowDrafts)
            scenario.moveToState(Lifecycle.State.CREATED)
            requestGate.release.countDown()
            await {
                shadowOf(Looper.getMainLooper()).idle()
                drafts.handoff.value?.outcome == ComposerPrefillResult.Ready
            }
        } finally {
            requestGate.release.countDown()
            scenario.moveToState(Lifecycle.State.RESUMED)
        }
        awaitTag("message_input").assertTextContains("/release-review Keep my existing draft")
        compose.pressBackAndExpect { instructions.assertIsSelected() }
    }

    @Test
    @KeyboardInput
    fun cancellingDiscardRestoresFocusToEditedScheduleControl() {
        openAutomations()
        ruleNode("weekday", "Edit").performClick()
        val frequency = desc("Frequency")
        frequency.performClick()
        inMenu("Daily").clickAndExpect { frequency.assertTextContains("Daily") }
        text("Cancel").performClick()
        text("Keep editing").assertIsDisplayed().clickAndExpect { frequency.assertIsFocused() }
    }

    @Test
    @Config(
        qualifiers = "en-rUS-w1000dp-h800dp",
        application = WorkflowTriggerRootApplication::class,
    )
    fun catalogDenialMakesTheVisibleWorkflowTriggerStaticDuringSearch() {
        val gate = app.gate
        val requested = AtomicBoolean()
        interceptPath("/api/workflows") { _, _ ->
            requested.set(true)
            gate.await()
            httpStatusResponse(403)
        }
        awaitText("Personal chat").clickAndExpect { waitForWorkflowTrigger() }
        openSearch("Personal")
        await { requested.get() }
        node(hasTestTag(WorkflowTriggerTag) and hasClickAction()).assertIsDisplayed()
        gate.countDown()
        awaitMatch(hasTestTag(WorkflowTriggerTag) and !hasClickAction()).assertIsDisplayed()
    }
}
