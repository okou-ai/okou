package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.WorkflowAutomation
import ai.okou.android.api.httpError
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

internal class WorkflowRealtimeTest : WorkflowModelTestFixture() {
    private fun WorkflowTestScope.gmailChatRule() =
        service.gmailRule(null).copy(chatThreadId = "one", workflow = service.boundRule().workflow)

    @Test
    fun onlyTheOpenThreadQueuesOneReadAndAnOlderResponseCannotRestoreItsRule() = workflowTest {
        val rule = service.boundRule()
        val late = CompletableDeferred<Unit>()
        val latest = CompletableDeferred<Unit>()
        val reads = mutableListOf<String>()
        service.chatRead = { thread ->
            reads += thread
            when (reads.size) {
                1 ->
                    withContext(NonCancellable) {
                        late.await()
                        listOf(rule)
                    }
                2 -> {
                    latest.await()
                    listOf(rule.paused())
                }
                else -> emptyList()
            }
        }
        try {
            showChat("one")
            act { model.realtimeChanged(automationThreads = setOf("two")) }
            assertEquals(listOf("one"), reads)
            repeat(2) { act { model.realtimeChanged(automationThreads = setOf("one", "two")) } }
            assertEquals(listOf("one"), reads)
            release(late)
            assertEquals(listOf("one", "one"), reads)
            assertNull(chatState.rules)
        } finally {
            val _ = late.complete(Unit)
            release(latest)
        }
        assertEquals(listOf(rule.paused()), model.chatAutomations.value.rules)
        act { model.realtimeChanged(resync = true, automationThreads = setOf("one")) }
        assertEquals(emptyList<WorkflowAutomation>(), model.chatAutomations.value.rules)
        assertEquals(listOf("one", "one", "one"), reads)
    }

    @Test
    fun completingAPauseDoesNotReplayAResyncConsumedByConnectionRetries() = workflowTest {
        val attempts = mutableListOf<Long>()
        service.connectionsRead = {
            attempts += currentTime
            throw httpError(429, retryAfter = 8)
        }
        val rule = openRule()
        val receipt = CompletableDeferred<WorkflowAutomation>()
        service.toggle = { _, _ -> receipt.await() }
        toggleAndRun(rule)
        advance(1_000)
        act { model.realtimeChanged(resync = true) }
        advance(15_000)
        assertTrue(ui.connectionsFailure is WorkflowReadFailure.Failed)
        assertEquals(1, service.ruleReads)

        service.setSingleRule(rule.paused())
        completeAndRun(receipt, rule.paused())
        assertEquals(listOf(0L, 8_000L, 16_000L), attempts)
        assertEquals(2, service.ruleReads)
        assertRuleSettled(rule.paused())
    }

    @Test
    fun directoryResyncDiscardsAnOldResponseAndStopsOnDenial() = workflowTest {
        val old = service.holdConnections()
        showDirectory()
        val current = service.holdConnections()
        repeat(3) { act { model.realtimeChanged(resync = true) } }
        assertEquals(1, service.connectionReads)
        completeAndRun(old, setOf("gmail"))
        assertNull(ui.connections)
        assertEquals(2, service.connectionReads)
        act { model.realtimeChanged(accountAccessChanged = true) }
        failAndRun(current, httpError(403))
        assertEquals(WorkflowReadFailure.Unavailable, ui.connectionsFailure)
        assertNull(ui.connections)
        assertEquals(2, service.connectionReads)
    }

    @Test
    fun closingChatOrLosingAccessCancelsConnectionBackoffAndDropsTheInvalidatedCache() {
        for (denied in listOf(false, true)) workflowTest {
            val rule = gmailChatRule()
            service.chatRead = { listOf(rule) }
            service.connectionsRead = { setOf("gmail") }
            showChat("one")
            service.connectionsRead = { throw httpError(429, retryAfter = 8) }
            act { model.realtimeChanged(resync = true) }
            advance(1_000)
            if (denied) service.chatRead = { throw httpError(403) }
            act { model.realtimeChanged(resync = true) }
            if (!denied) showChat(null)
            advance(8_000)
            assertEquals(2, service.connectionReads)
            if (denied) assertEquals(WorkflowReadFailure.Unavailable, chatState.failure)
            showChat(null)
            act { model.realtimeChanged(resync = true) }
            assertEquals(2, service.connectionReads)
            model.showChatAutomations("one")
            assertNull(ui.connections)
        }
    }

    @Test
    fun signalsDuringAPauseWaitForTheReceiptAndRefreshOnce() = workflowTest {
        val rule = openRule()
        val receipt = CompletableDeferred<WorkflowAutomation>()
        service.toggle = { _, _ -> receipt.await() }
        toggleAndRun(rule)
        repeat(2) { model.realtimeChanged(automationThreads = setOf("one")) }
        runCurrent()
        assertEquals(1, service.ruleReads)
        assertEquals(1, service.detailReads)
        service.setSingleRule(rule.paused())
        completeAndRun(receipt, rule.paused())
        assertEquals(2, service.ruleReads)
        assertEquals(2, service.detailReads)
        assertRuleSettled(rule.paused())
    }

    @Test
    fun aSearchResultFromBeforeCreationCannotSettleAnAcceptedSend() {
        for (closeSearch in listOf(false, true)) workflowTest {
            val old = service.holdCatalog()
            openSearch()
            val current = service.holdCatalog()
            val command = catalogList.single().command
            service.commandRead = { listOf(command) }
            model.realtimeChanged(workflowThreads = setOf("one"))
            act { model.repository.recordUse(setOf(command.name)) }
            completeAndRun(old, emptyList())
            assertEquals(2, service.catalogReads)
            assertNull(commands)
            assertTrue(service.usageWrites.isEmpty())

            if (closeSearch) model.searchVisibilityChanged(false)
            else completeAndRun(current, summaryList)
            runCurrent()
            assertEquals(listOf(command), commands)
            assertEquals(listOf(listOf(command.id)), service.usageWrites)
            assertEquals(if (closeSearch) 1 else 0, service.commandReads)
        }
    }

    @Test
    fun resyncDuringTheLastCommandAttemptSurvivesNetworkFailureButStopsOnDenial() {
        for (denied in listOf(false, true)) workflowTest {
            val last = CompletableDeferred<List<ComposerWorkflow>>()
            val command = catalogList.single().command
            service.commandRead = {
                if (service.commandReads < 3) throw networkError()
                last.await()
            }
            val visit = scope.launch { model.repository.showSuggestions("one") }
            try {
                advance(6_000)
                assertEquals(3, service.commandReads)
                model.repository.recordUse(setOf(command.name))
                repeat(2) { model.realtimeChanged(resync = true) }
                runCurrent()
                service.commandRead = { listOf(command) }
                failAndRun(last, if (denied) httpError(403) else networkError())

                if (denied) {
                    assertNull(commands)
                    assertTrue(service.usageWrites.isEmpty())
                    assertEquals(3, service.commandReads)
                } else {
                    assertEquals(listOf(command), commands)
                    assertEquals(listOf(listOf(command.id)), service.usageWrites)
                    assertEquals(4, service.commandReads)
                }
            } finally {
                visit.cancelAndJoin()
            }
        }
    }
}
