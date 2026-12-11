package ai.okou.android.workflows

import ai.okou.android.chat.ComposerPrefillResult
import ai.okou.android.state.WorkflowTab
import ai.okou.android.state.WorkspaceNavigation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class WorkflowDraftHandoffTest : WorkflowModelTestFixture() {
    @Test
    fun completionWaitsForAConsumerAndCanOnlyBeTakenOnce() = check { service, model ->
        val response = CompletableDeferred<ComposerPrefillResult>()
        assertTrue(model.startDraft(service.summary.id) { response.await() })
        val pending = checkNotNull(model.draftHandoff.value)
        assertNull(model.consumeDraftHandoff(pending.requestId))
        assertFalse(model.startDraft(service.summary.id) { error("Duplicate draft handoff") })

        model.foregroundChanged(false)
        response.complete(ComposerPrefillResult.Ready)
        runCurrent()
        model.foregroundChanged(true)

        val result = model.consumeDraftHandoff(pending.requestId)
        assertEquals(pending.copy(outcome = WorkflowDraftOutcome.Ready), result)
        assertNull(model.consumeDraftHandoff(pending.requestId))
    }

    @Test
    fun cancelledCompletionCannotReplaceTheNextHandoff() = check { service, model ->
        val response = CompletableDeferred<ComposerPrefillResult>()
        assertTrue(
            model.startDraft(service.summary.id) {
                withContext(NonCancellable) { response.await() }
            },
        )
        val cancelled = checkNotNull(model.draftHandoff.value)
        runCurrent()
        val failure =
            try {
                assertEquals(cancelled, model.cancelDraftHandoff())
                assertNull(model.draftHandoff.value)
                assertTrue(model.startDraft(null) { ComposerPrefillResult.NetworkFailed })
                runCurrent()
                checkNotNull(model.draftHandoff.value)
            } finally {
                response.complete(ComposerPrefillResult.Ready)
                runCurrent()
            }
        assertNotEquals(cancelled.requestId, failure.requestId)
        assertNull(model.consumeDraftHandoff(cancelled.requestId))
        assertEquals(
            WorkflowDraftOutcome.Failed,
            model.consumeDraftHandoff(failure.requestId)?.outcome,
        )
    }

    private fun WorkflowModel.startDraft(
        id: String?,
        prefill: suspend () -> ComposerPrefillResult,
    ) =
        startDraftHandoff(
            id,
            WorkspaceNavigation(),
            WorkflowTab.Automations,
            promoteManageConnectors = false,
            draftReturn = null,
            prefill = prefill,
        )
}
