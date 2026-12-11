package ai.okou.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import java.util.concurrent.CountDownLatch
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h840dp",
    application = WorkflowRootApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class PredictiveBackGuardRootTest : WorkflowRootTestFixture() {
    @Test
    fun cleanEditorPreviewsDetailsBeforeTheHubCanHandleBack() {
        openWorkflowDetail()
        compose.onNodeWithText("Edit instructions").performClick()
        val editor = compose.onNodeWithTag("workflow_editor_fields")
        val back = PredictiveBackGesture(compose)
        val original = editor.getUnclippedBoundsInRoot()
        back.assertShrinks(editor)
        back.cancel()
        assertEquals(original, editor.getUnclippedBoundsInRoot())
        back.assertShrinks(editor)
        back.commit()
        val detail = compose.onNodeWithTag("workflow_detail_title").assertIsDisplayed()
        back.assertShrinks(detail)
        back.commit()
        compose.onNodeWithTag("workflow_row_$WORKFLOW_RELEASE").assertIsDisplayed()
    }

    @Test
    fun dirtyEditorStaysStillAndAsksBeforeDiscarding() {
        openWorkflowDetail()
        compose.onNodeWithText("Edit instructions").performClick()
        val purpose = compose.onNodeWithContentDescription("Purpose")
        purpose.performTextReplacement("Keep the new purpose")
        val editor = compose.onNodeWithTag("workflow_editor_fields")
        val bounds = editor.getUnclippedBoundsInRoot()
        val back = PredictiveBackGesture(compose)
        back.start()
        assertEquals(bounds, editor.getUnclippedBoundsInRoot())
        compose.onNodeWithText("Discard unsaved changes?").assertDoesNotExist()
        back.commit()
        compose.onNodeWithText("Discard unsaved changes?").assertIsDisplayed()
        compose.onNodeWithText("Keep editing").performClick()
        editor.assertIsDisplayed()
    }

    @Test
    fun savingEditorNeitherPreviewsNorAsksToDiscard() {
        openWorkflowDetail()
        val saveStarted = CountDownLatch(1)
        val releaseSave = CountDownLatch(1)
        app.fixture.beforeInstructionSave = {
            saveStarted.countDown()
            releaseSave.await()
        }
        compose.onNodeWithText("Edit instructions").performClick()
        compose
            .onNodeWithContentDescription("Purpose")
            .performTextReplacement("Read the launch notes.")
        val editor = compose.onNodeWithTag("workflow_editor_fields")
        val save = compose.onNodeWithTag("workflow_save")
        try {
            save.performClick()
            compose.waitUntil(10_000) { saveStarted.count == 0L }
            val bounds = editor.getUnclippedBoundsInRoot()
            val back = PredictiveBackGesture(compose)
            back.start()
            assertEquals(bounds, editor.getUnclippedBoundsInRoot())
            back.commit()
            save.assertIsNotEnabled()
            compose.onNodeWithText("Discard unsaved changes?").assertDoesNotExist()
        } finally {
            releaseSave.countDown()
        }
        waitFor("Read the launch notes.")
    }

    @Test
    fun pendingWorkflowHandoffKeepsTheDetailPaneInPlace() {
        app.gate.countDown()
        waitFor("Personal chat")
        openWorkflowDetail()
        val requested = CountDownLatch(1)
        val releaseDraft = CountDownLatch(1)
        app.fixture.beforeDraftRead = {
            requested.countDown()
            releaseDraft.await()
        }
        try {
            compose.onNodeWithTag("workflow_use").assertIsEnabled().performClick()
            compose.waitUntil(10_000) { compose.runOnIdle { requested.count == 0L } }
            val title = compose.onNodeWithTag("workflow_detail_title")
            val bounds = title.getUnclippedBoundsInRoot()
            val back = PredictiveBackGesture(compose)
            back.start()
            assertEquals(bounds, title.getUnclippedBoundsInRoot())
            back.commit()
            title.assertIsDisplayed()
        } finally {
            releaseDraft.countDown()
        }
        waitForTag("message_input")
    }

    @Test
    fun connectorFromHubWorkflowPopsBackToTheOpenHubDetail() {
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        waitFor("View connections")
        compose.onNodeWithText("View connections").performScrollTo().performClick()
        waitForTag("connector-detail")
        val back = PredictiveBackGesture(compose)
        back.assertShrinks(compose.onNodeWithTag("connector-detail"))
        back.commit()
        compose.onNodeWithTag("workflow_detail_title").assertIsDisplayed()
        compose.onNodeWithText("View connections").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideWorkflowDeselectionWaitsForRelease() {
        openWorkflowDetail()
        val title = compose.onNodeWithTag("workflow_detail_title")
        val directory = compose.onNodeWithTag("workflow_directory")
        val titleBounds = title.getUnclippedBoundsInRoot()
        val directoryBounds = directory.getUnclippedBoundsInRoot()
        val back = PredictiveBackGesture(compose)
        back.start()
        assertEquals(titleBounds, title.getUnclippedBoundsInRoot())
        assertEquals(directoryBounds, directory.getUnclippedBoundsInRoot())
        back.commit()
        title.assertDoesNotExist()
        compose.onNodeWithTag("workflow_row_$WORKFLOW_RELEASE").assertIsDisplayed()
    }

    @Test
    fun directConnectorAndDraftReturnToTheDirectWorkflowBeforeItsSource() {
        val id = "a2251dc3-8888-4888-8888-888888888888"
        val payload =
            """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowName":"Release checklist","workflowId":"$WORKFLOW_RELEASE"},{"type":"text","text":"This workflow started on schedule."}]}}"""
        app.fixture.chats.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(historyEventWire(id, 1, type = "input.automation", payload = payload)),
        )
        app.gate.countDown()
        waitFor("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        val source = "trigger_source_$id"
        waitForTag(source)
        compose.onNodeWithTag(source).performClick()
        waitForTag("workflow_detail_title")
        waitFor("View connections")
        compose.onNodeWithText("View connections").performScrollTo().performClick()
        waitForTag("connector-detail")
        val back = PredictiveBackGesture(compose)
        back.assertShrinks(compose.onNodeWithTag("connector-detail"))
        back.commit()
        val workflow = compose.onNodeWithTag("workflow_detail_title").assertIsDisplayed()

        compose.onNodeWithTag("workflow_use").performClick()
        waitForTag("message_input")
        back.assertShrinks(compose.onNodeWithTag("message_input"))
        back.commit()
        workflow.assertIsDisplayed()
        back.assertShrinks(workflow)
        back.commit()
        compose.onNodeWithTag(source).assertIsDisplayed()
    }
}
