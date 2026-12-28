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
    fun closedChatsLoseOnlyAffectedSnapshotsWithoutNetworkReads() = workflowTest {
        val one = service.boundRule()
        val reads = mutableListOf<String>()
        service.chatRead = {
            reads += it
            if (it == "one") listOf(one) else emptyList()
        }
        showChat("one")
        showChat("two")
        showChat(null)
        act { model.realtimeChanged(automationThreads = setOf("two")) }
        assertEquals(listOf("one", "two"), reads)
        model.showChatAutomations("one")
        assertEquals(listOf(one), model.chatAutomations.value.rules)
        model.showChatAutomations("two")
        assertNull(model.chatAutomations.value.rules)
        runCurrent()
        assertEquals(emptyList<WorkflowAutomation>(), model.chatAutomations.value.rules)

        showChat(null)
        act { model.realtimeChanged(resync = true) }
        assertEquals(listOf("one", "two", "two"), reads)
        model.showChatAutomations("one")
        assertNull(model.chatAutomations.value.rules)
        assertEquals(0, service.catalogReads + service.ruleReads + service.connectionReads)
    }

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
    fun accountChangesRecheckOnlyAffectedChatRulesAndConnections() = workflowTest {
        val rule = gmailChatRule()
        var reads = 0
        service.chatRead = {
            reads++
            listOf(rule)
        }
        showChat("one")
        assertTrue(rule.needsConnection(ui.connections))
        service.connectionsRead = { setOf("gmail") }
        act { model.realtimeChanged(connectorSlugs = setOf("google-calendar")) }
        assertFalse(rule.needsConnection(ui.connections))
        assertEquals(1, reads)
        assertEquals(2, service.connectionReads)
        val refresh = CompletableDeferred<Unit>()
        service.connectionsRead = { emptySet() }
        service.chatRead = {
            reads++
            refresh.await()
            listOf(rule.copy(enabled = true))
        }
        try {
            act { model.realtimeChanged(connectorSlugs = setOf("gmail")) }
            assertEquals(listOf(rule), model.chatAutomations.value.rules)
            assertTrue(rule.needsConnection(ui.connections))
        } finally {
            release(refresh)
        }
        assertEquals(listOf(rule.copy(enabled = true)), model.chatAutomations.value.rules)
        assertEquals(2, reads)
        assertEquals(3, service.connectionReads)
        showChat(null)
        act { model.realtimeChanged(accountAccessChanged = true) }
        assertEquals(2, reads)
        assertEquals(3, service.connectionReads)
        model.showChatAutomations("one")
        assertNull(ui.connections)
        assertNull(model.chatAutomations.value.rules)
    }

    @Test
    fun connectionChangesReachVisibleRulesDuringChatRetry() {
        for (pending in listOf(false, true)) workflowTest {
            val rule = gmailChatRule()
            val gmail = setOf("gmail")
            service.chatRead = { listOf(rule) }
            service.connectionsRead = { gmail }
            showChat("one")
            assertFalse(rule.needsConnection(ui.connections))

            val attempts = mutableListOf<Long>()
            service.chatRead = {
                attempts += currentTime
                if (attempts.size == 1) throw httpError(429, retryAfter = 8)
                listOf(rule)
            }
            val old = if (pending) service.holdConnections() else null
            act { model.realtimeChanged(automationThreads = setOf("one")) }
            advance(1_000)
            repeat(2) { act { model.realtimeChanged(automationThreads = setOf("one")) } }
            assertEquals(2, service.connectionReads)
            val disconnected = service.holdConnections()
            act { model.realtimeChanged(resync = true) }
            if (old != null) {
                repeat(2) { act { model.realtimeChanged(accountAccessChanged = true) } }
                assertEquals(2, service.connectionReads)
                completeAndRun(old, emptySet())
                assertEquals(gmail, ui.connections)
            }
            assertEquals(3, service.connectionReads)
            completeAndRun(disconnected, emptySet())
            assertTrue(rule.needsConnection(ui.connections))

            service.connectionsRead = { gmail }
            act { model.realtimeChanged(connectorSlugs = gmail) }
            assertEquals(gmail, ui.connections)
            assertFalse(rule.needsConnection(ui.connections))
            advance(7_000)
            assertEquals(listOf(0L, 8_000L), attempts)
            assertEquals(listOf(rule), chatState.rules)
            assertEquals(4, service.connectionReads)
        }
    }

    @Test
    fun resyncCannotRestartConnectionBackoffOrExhaustedAttempts() {
        for (inChat in listOf(false, true)) workflowTest {
            val attempts = mutableListOf<Long>()
            val last = CompletableDeferred<Set<String>>()
            service.connectionsRead = {
                attempts += currentTime
                if (attempts.size == 3) last.await() else throw httpError(429, retryAfter = 8)
            }
            if (inChat) {
                val rule = gmailChatRule()
                service.chatRead = { listOf(rule) }
                showChat("one")
            } else showDirectory()

            advance(1_000)
            repeat(2) { act { model.realtimeChanged(resync = true) } }
            advance(8_000)
            act { model.realtimeChanged(connectorSlugs = setOf("gmail")) }
            advance(7_000)
            assertEquals(listOf(0L, 8_000L, 16_000L), attempts)
            act { model.realtimeChanged(resync = true) }
            failAndRun(last, httpError(429, retryAfter = 8))
            advance(8_000)
            assertTrue(ui.connectionsFailure is WorkflowReadFailure.Failed)
            assertEquals(3, service.connectionReads)
        }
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
    fun remoteRuleEditRefreshesTheDirectoryAndDetailWhileKeepingTheLocalTime() = workflowTest {
        val rule = openRule(service.weeklyRule().copy(schedule = cronSchedule("0 9 * * 1")))
        model.edit(checkNotNull(rule.editableRule("UTC")))
        val editing = ui.editing as WorkflowEditSession.Rule
        editing.editSchedule { it.copy(time = "10:00") }
        val updated = rule.copy(schedule = cronSchedule("0 9 * * 2"))
        service.setSingleRule(updated)
        act { model.realtimeChanged(automationThreads = setOf("one")) }
        assertEquals(listOf(updated), rulesFor())
        assertEquals(listOf(updated), automations)
        assertSame(editing, ui.editing)
        assertEquals("10:00", editing.draft.value.schedule.time)
        assertEquals(setOf(2), editing.draft.value.schedule.weeklyDays)
        assertEquals(1, service.catalogReads)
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
    fun searchOnlyLoadsTheCatalogAndLosesAuthorityOverALateRead() = workflowTestWithAuth { auth ->
        service.catalogRead = { emptyList() }
        openSearch()
        val held = service.holdCatalog()
        act { model.realtimeChanged(workflowThreads = setOf("one", "two"), resync = true) }
        assertEquals(2, service.catalogReads)
        auth.authorized = false
        completeAndRun(held, summaryList)
        assertTrue(checkNotNull(ui.catalog).isEmpty())
        act { model.realtimeChanged(resync = true) }
        assertEquals(2, service.catalogReads)
        assertEquals(0, service.connectionReads + service.ruleReads + service.detailReads)
    }

    @Test
    fun aClosedPickerDefersAChangeUntilReopenedDuringItsPendingRead() {
        for (reopen in listOf(false, true)) workflowTest {
            val old = CompletableDeferred<List<ComposerWorkflow>>()
            val command = catalogList.single().command
            service.commandRead = { old.await() }
            val first = scope.launch { model.repository.showSuggestions("one") }
            runCurrent()
            first.cancelAndJoin()
            repeat(2) { model.realtimeChanged(workflowThreads = setOf("one")) }
            runCurrent()
            assertEquals(1, service.commandReads)

            val next =
                if (reopen) scope.launch { model.repository.showSuggestions("one") } else null
            try {
                runCurrent()
                service.commandRead = { listOf(command) }
                completeAndRun(old, emptyList())
                if (reopen) {
                    assertEquals(listOf(command), commands)
                    assertEquals(2, service.commandReads)
                } else {
                    assertEquals(1, service.commandReads)
                }
            } finally {
                next?.cancelAndJoin()
            }
        }
    }

    @Test
    fun aSendRechecksTheOwnerOfACachedNameAfterThePickerCloses() {
        for (changeDuringRead in listOf(false, true)) workflowTest {
            val command = catalogList.single().command
            val old = CompletableDeferred<List<ComposerWorkflow>>()
            service.commandRead = { old.await() }
            val visit = scope.launch { model.repository.showSuggestions("one") }
            runCurrent()
            visit.cancelAndJoin()
            val shared = listOf(command.copy(id = "shared"))
            if (!changeDuringRead) completeAndRun(old, shared)
            model.realtimeChanged(workflowThreads = setOf("one"))
            if (changeDuringRead) completeAndRun(old, shared)
            runCurrent()
            assertEquals(1, service.commandReads)

            service.commandRead = { listOf(command) }
            repeat(2) { model.repository.recordUse(setOf(command.name)) }
            runCurrent()
            assertEquals(listOf(command), commands)
            assertEquals(List(2) { listOf(command.id) }, service.usageWrites)
            assertEquals(2, service.commandReads)
        }
    }

    @Test
    fun aFailedLookupAfterResyncKeepsTheDisplayButCannotRecordTheOldId() = workflowTest {
        val command = catalogList.single().command
        val previous = listOf(command.copy(id = "previous"))
        service.commandRead = { previous }
        act { model.repository.refresh() }
        val search = service.holdCatalog()
        openSearch()
        act { model.repository.recordUse(setOf(command.name)) }
        model.realtimeChanged(resync = true)
        service.commandRead = { throw networkError() }
        model.searchVisibilityChanged(false)
        completeAndRun(search, emptyList())
        advance(6_001)
        assertEquals(previous, commands)
        assertTrue(service.usageWrites.isEmpty())
        assertEquals(4, service.commandReads)

        service.commandRead = { listOf(command) }
        act { model.repository.recordUse(setOf(command.name)) }
        assertEquals(listOf(listOf(command.id)), service.usageWrites)
    }

    @Test
    fun aSendStillNeedsCurrentCommandIdsAfterThePickerCloses() = workflowTest {
        val old = CompletableDeferred<List<ComposerWorkflow>>()
        val command = catalogList.single().command
        service.commandRead = { old.await() }
        val visit = scope.launch { model.repository.showSuggestions("one") }
        runCurrent()
        visit.cancelAndJoin()
        act { model.repository.recordUse(setOf(command.name)) }
        model.realtimeChanged(resync = true)
        service.commandRead = { listOf(command) }
        completeAndRun(old, listOf(command.copy(id = "previous")))
        assertEquals(listOf(listOf(command.id)), service.usageWrites)
        assertEquals(2, service.commandReads)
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

    @Test
    fun matchingCreationDuringLookupKeepsAcceptedSendsWaitingForTheNewCommand() = workflowTest {
        val old = CompletableDeferred<List<ComposerWorkflow>>()
        val command = catalogList.single().command
        service.commandRead = { old.await() }
        val visit = scope.launch { model.repository.showSuggestions("one") }
        try {
            runCurrent()
            act { model.repository.recordUse(setOf(command.name)) }
            service.commandRead = { listOf(command) }
            repeat(2) { model.realtimeChanged(workflowThreads = setOf("one")) }
            completeAndRun(old, emptyList())
            assertEquals(listOf(command), commands)
            assertEquals(listOf(listOf(command.id)), service.usageWrites)
            assertEquals(2, service.commandReads)
            act { model.realtimeChanged(workflowThreads = setOf("two")) }
            assertEquals(2, service.commandReads)
            service.commandRead = { emptyList() }
            act { model.realtimeChanged(resync = true) }
            assertTrue(checkNotNull(commands).isEmpty())
        } finally {
            visit.cancelAndJoin()
        }
        act { model.realtimeChanged(workflowThreads = setOf("one")) }
        assertEquals(3, service.commandReads)
    }
}
