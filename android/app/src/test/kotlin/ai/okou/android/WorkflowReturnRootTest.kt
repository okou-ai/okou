package ai.okou.android

import ai.okou.android.chat.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

internal class WorkflowReturnRootTest : WorkflowRootTestFixture() {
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
