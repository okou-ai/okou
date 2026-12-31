package ai.okou.android

import ai.okou.android.auth.clearAndJoin
import ai.okou.android.auth.workspaceModel
import ai.okou.android.chat.ComposerPrefillResult
import ai.okou.android.state.WorkflowDraftAction
import ai.okou.android.state.WorkflowTab
import ai.okou.android.state.WorkspaceNavigation
import ai.okou.android.state.WorkspaceTarget
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal class WorkspaceWorkflowDraftsTest {
    private val store = ViewModelStore()
    private val origin = WorkspaceNavigation(target = WorkspaceTarget.Chat("source"))
    private var authorized = true

    private fun draftTest(block: suspend TestScope.(WorkspaceWorkflowDrafts) -> Unit) = runTest {
        withTestMain(StandardTestDispatcher(testScheduler)) {
            val drafts = store.workspaceModel { WorkspaceWorkflowDrafts { authorized } }
            try {
                block(drafts)
            } finally {
                withContext(NonCancellable) { store.clearAndJoin() }
            }
        }
    }

    private fun WorkspaceWorkflowDrafts.useWorkflow(prefill: suspend () -> ComposerPrefillResult) =
        start("release", origin, WorkflowTab.Automations, WorkflowDraftAction.Use, prefill)

    @Test
    fun handoffReservesTheOriginUntilConsumedOnce() = draftTest { drafts ->
        val response = CompletableDeferred<ComposerPrefillResult>()
        assertTrue(drafts.useWorkflow { response.await() })
        val pending = checkNotNull(drafts.handoff.value)
        assertNull(drafts.consume(pending.requestId))
        assertFalse(drafts.useWorkflow { error("Duplicate prefill") })

        runStep { response.complete(ComposerPrefillResult.Ready) }
        assertFalse(drafts.useWorkflow { error("Unconsumed prefill") })
        val result = checkNotNull(drafts.consume(pending.requestId))
        assertEquals(ComposerPrefillResult.Ready, result.outcome)
        assertEquals(origin, result.origin)
        assertEquals(WorkflowTab.Automations, result.useOriginTab)
        assertEquals(WorkflowDraftAction.Use, result.draftReturn)
        assertEquals("release", result.workflowId)
        assertNull(drafts.consume(pending.requestId))
        assertNull(drafts.handoff.value)
    }

    @Test
    fun cancelledCompletionCannotReplaceTheNextHandoff() = draftTest { drafts ->
        val gate = SuspendGate()
        completeOnExit(gate.release) {
            assertTrue(drafts.useWorkflow { gate.awaitLatePrefill() })
            gate.started.await()
            val cancelled = checkNotNull(drafts.cancel())
            assertNull(drafts.handoff.value)
            assertTrue(
                drafts.start(null, origin, WorkflowTab.Instructions, WorkflowDraftAction.Create) {
                    ComposerPrefillResult.NetworkFailed
                },
            )
            val retry = checkNotNull(drafts.handoff.value)
            runStep { gate.release.complete(Unit) }
            assertNull(drafts.consume(cancelled.requestId))
            val failure = checkNotNull(drafts.consume(retry.requestId))
            assertEquals(ComposerPrefillResult.NetworkFailed, failure.outcome)
            assertEquals(WorkflowDraftAction.Create, failure.draftReturn)
            assertNull(failure.useOriginTab)
            assertNull(drafts.handoff.value)
        }
    }

    @Test
    fun retirementDiscardsPendingWorkEvenIfPrefillFinishesLate() = draftTest { drafts ->
        val gate = SuspendGate()
        completeOnExit(gate.release) {
            assertTrue(drafts.useWorkflow { gate.awaitLatePrefill() })
            gate.started.await()
            store.clear()
            assertNull(drafts.handoff.value)
            runStep { gate.release.complete(Unit) }
            assertNull(drafts.handoff.value)
        }
    }

    @Test
    fun completedHandoffCannotNavigateAfterAuthorizationLoss() = draftTest { drafts ->
        runStep { assertTrue(drafts.useWorkflow { ComposerPrefillResult.Ready }) }
        val completed = checkNotNull(drafts.handoff.value)
        assertEquals(ComposerPrefillResult.Ready, completed.outcome)
        authorized = false
        assertNull(drafts.consume(completed.requestId))
        store.clear()
        assertNull(drafts.handoff.value)
    }

    private suspend fun SuspendGate.awaitLatePrefill() =
        withContext(NonCancellable) {
            hold()
            ComposerPrefillResult.Ready
        }
}
