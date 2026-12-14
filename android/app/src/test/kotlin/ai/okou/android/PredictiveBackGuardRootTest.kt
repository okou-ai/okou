package ai.okou.android

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import java.util.concurrent.CountDownLatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
        val revealed = compose.onNodeWithTag("workflow_detail_title", useUnmergedTree = true)
        revealed.assertExists()
        compose.onNodeWithTag("workflow_detail_title").assertDoesNotExist()
        back.cancel()
        revealed.assertDoesNotExist()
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
        compose.onNodeWithTag("workflow_detail_title", useUnmergedTree = true).assertDoesNotExist()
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
    @Config(application = WorkflowTriggerRootApplication::class)
    fun directConnectorAndDraftReturnToTheDirectWorkflowBeforeItsSource() {
        app.gate.countDown()
        waitFor("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        val source = waitForWorkflowTrigger()
        source.performClick()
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
        source.assertIsDisplayed()
    }

    @Test
    fun cancelledSectionEditorBackDoesNotScrollUnderlayBeforeCommit() = withHardwareKeyboard {
        app.fixture.additionalRules =
            List(10) { index ->
                """{"id":"filler-$index","ownerUserId":"user-a","enabled":false,"chatThreadId":null,"nextRunAt":null,"lastRunAt":null,"official":null,"kind":"event","eventType":"github-pull-request","eventConfig":{"provider":"github","event":"pull_request","repository":"example/repo-$index","action":"opened","filters":{}},"schedule":null,"scheduleSummary":null}"""
            }
        openWorkflowDetail()
        val automationsTab = compose.onNodeWithTag("workflow_tab_automations")
        automationsTab.performClick()
        val detailList =
            compose.onNode(
                hasScrollToIndexAction() and hasAnyAncestor(hasTestTag("workflow_detail")),
            )
        val addAutomation = compose.onNodeWithText("Add automation")
        addAutomation.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        detailList.performScrollToKey("workflow_trigger_rules_heading")
        val tabsBottom = automationsTab.getUnclippedBoundsInRoot().bottom
        val heading = compose.onNodeWithText("Trigger rules")
        val beforeTop = heading.getUnclippedBoundsInRoot().top
        assertTrue(
            "Expected Trigger rules heading behind sticky tabs before opening editor " +
                "(top=$beforeTop, tabsBottom=$tabsBottom)",
            beforeTop < tabsBottom - 1.dp,
        )

        addAutomation.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        val editor = compose.onNodeWithTag("workflow_editor_fields").assertIsDisplayed()
        val back = PredictiveBackGesture(compose)
        val revealedHeading = compose.onNodeWithText("Trigger rules", useUnmergedTree = true)
        val revealedTabs = compose.onNodeWithTag("workflow_tab_automations", useUnmergedTree = true)

        back.assertShrinks(editor)
        assertTrue(
            "Expected underlay scroll to wait until Back commits",
            revealedHeading.getUnclippedBoundsInRoot().top <
                revealedTabs.getUnclippedBoundsInRoot().bottom - 1.dp,
        )
        back.cancel()
        editor.assertIsDisplayed()

        back.assertShrinks(editor)
        assertTrue(
            "Expected cancelled drag to leave underlay scroll unchanged",
            revealedHeading.getUnclippedBoundsInRoot().top <
                revealedTabs.getUnclippedBoundsInRoot().bottom - 1.dp,
        )
        back.commit()
        compose.onNodeWithText("Add automation").assertIsDisplayed().assertIsFocused()
        assertTrue(
            "Expected committed Back to scroll Trigger rules clear of sticky tabs",
            heading.getUnclippedBoundsInRoot().top >=
                automationsTab.getUnclippedBoundsInRoot().bottom - 1.dp,
        )
    }

    @Test
    fun phoneHubWorkflowKeepsDetailVisibleWhileExiting() {
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_detail_title").assertIsDisplayed()

        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithContentDescription("Back").performClick()
            compose.mainClock.advanceTimeBy(80)
            compose.onNodeWithTag("workflow_detail_title", useUnmergedTree = true).assertExists()
            compose.onNodeWithText("Select a workflow", useUnmergedTree = true).assertDoesNotExist()
            compose.mainClock.advanceTimeBy(250)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithTag("workflow_detail_title").assertDoesNotExist()
        compose.onNodeWithTag("workflow_row_$WORKFLOW_RELEASE").assertIsDisplayed()
    }
}
