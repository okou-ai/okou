package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.WorkflowAutomation
import ai.okou.android.api.httpError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

internal class WorkflowRealtimeTest : WorkflowModelTestFixture() {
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
        model.realtimeChanged(automationThreads = setOf("two"))
        runCurrent()
        assertEquals(listOf("one", "two"), reads)
        model.showChatAutomations("one")
        assertEquals(listOf(one), model.chatAutomations.value.rules)
        model.showChatAutomations("two")
        assertNull(model.chatAutomations.value.rules)
        runCurrent()
        assertEquals(emptyList<WorkflowAutomation>(), model.chatAutomations.value.rules)

        showChat(null)
        model.realtimeChanged(resync = true)
        runCurrent()
        assertEquals(listOf("one", "two", "two"), reads)
        model.showChatAutomations("one")
        assertNull(model.chatAutomations.value.rules)
        assertEquals(0, service.catalogReads + service.ruleReads + service.connectionReads)
    }

    @Test
    fun onlyTheOpenThreadRestartsAndAnOlderResponseCannotRestoreItsRule() = workflowTest {
        val rule = service.boundRule()
        val late = CompletableDeferred<Unit>()
        val reads = mutableListOf<String>()
        service.chatRead = { thread ->
            reads += thread
            when (reads.size) {
                1 ->
                    withContext(NonCancellable) {
                        late.await()
                        listOf(rule)
                    }
                2 -> listOf(rule.paused())
                else -> emptyList()
            }
        }
        try {
            showChat("one")
            model.realtimeChanged(automationThreads = setOf("two"))
            runCurrent()
            assertEquals(listOf("one"), reads)
            model.realtimeChanged(automationThreads = setOf("one", "two"))
            runCurrent()
            assertEquals(listOf(rule.paused()), model.chatAutomations.value.rules)
        } finally {
            release(late)
        }
        assertEquals(listOf(rule.paused()), model.chatAutomations.value.rules)
        model.realtimeChanged(resync = true, automationThreads = setOf("one"))
        runCurrent()
        assertEquals(emptyList<WorkflowAutomation>(), model.chatAutomations.value.rules)
        assertEquals(listOf("one", "one", "one"), reads)
    }

    @Test
    fun accountChangesRecheckOnlyAffectedChatRulesAndConnections() = workflowTest {
        val rule =
            service
                .gmailRule(null)
                .copy(
                    chatThreadId = "one",
                    workflow = service.boundRule().workflow,
                )
        var reads = 0
        service.chatRead = {
            reads++
            listOf(rule)
        }
        showChat("one")
        assertTrue(rule.needsConnection(ui.connections))
        service.connectionsRead = { setOf("gmail") }
        model.realtimeChanged(connectorSlugs = setOf("google-calendar"))
        runCurrent()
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
            model.realtimeChanged(connectorSlugs = setOf("gmail"))
            runCurrent()
            assertEquals(listOf(rule), model.chatAutomations.value.rules)
            assertTrue(rule.needsConnection(ui.connections))
        } finally {
            release(refresh)
        }
        assertEquals(listOf(rule.copy(enabled = true)), model.chatAutomations.value.rules)
        assertEquals(2, reads)
        assertEquals(3, service.connectionReads)
        showChat(null)
        model.realtimeChanged(accountAccessChanged = true)
        runCurrent()
        assertEquals(2, reads)
        assertEquals(3, service.connectionReads)
        model.showChatAutomations("one")
        assertNull(ui.connections)
        assertNull(model.chatAutomations.value.rules)
    }

    @Test
    fun remoteRuleEditRefreshesTheDirectoryAndDetailWhileKeepingTheLocalTime() = workflowTest {
        val rule = openRule(service.weeklyRule().copy(schedule = cronSchedule("0 9 * * 1")))
        model.edit(checkNotNull(rule.editableRule("UTC")))
        val editing = ui.editing as WorkflowEditSession.Rule
        editing.editSchedule { it.copy(time = "10:00") }
        val updated = rule.copy(schedule = cronSchedule("0 9 * * 2"))
        service.setSingleRule(updated)
        model.realtimeChanged(automationThreads = setOf("one"))
        runCurrent()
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
        model.realtimeChanged(workflowThreads = setOf("one", "two"), resync = true)
        runCurrent()
        assertEquals(2, service.catalogReads)
        auth.authorized = false
        completeAndRun(held, summaryList)
        assertTrue(checkNotNull(ui.catalog).isEmpty())
        model.realtimeChanged(resync = true)
        runCurrent()
        assertEquals(2, service.catalogReads)
        assertEquals(0, service.connectionReads + service.ruleReads + service.detailReads)
    }

    @Test
    fun aClosedPickerDefersAChangeUntilReopenedDuringItsPendingRead() {
        for (reopen in listOf(false, true)) {
            workflowTest {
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
    }

    @Test
    fun aSendRechecksTheOwnerOfACachedNameAfterThePickerCloses() {
        for (changeDuringRead in listOf(false, true)) {
            workflowTest {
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
    }

    @Test
    fun aFailedLookupAfterResyncKeepsTheDisplayButCannotRecordTheOldId() = workflowTest {
        val command = catalogList.single().command
        val previous = listOf(command.copy(id = "previous"))
        service.commandRead = { previous }
        model.repository.refresh()
        runCurrent()
        val search = service.holdCatalog()
        openSearch()
        model.repository.recordUse(setOf(command.name))
        runCurrent()
        model.realtimeChanged(resync = true)
        service.commandRead = { throw networkError() }
        model.searchVisibilityChanged(false)
        completeAndRun(search, emptyList())
        advance(6_001)
        assertEquals(previous, commands)
        assertTrue(service.usageWrites.isEmpty())
        assertEquals(4, service.commandReads)

        service.commandRead = { listOf(command) }
        model.repository.recordUse(setOf(command.name))
        runCurrent()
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
        model.repository.recordUse(setOf(command.name))
        runCurrent()
        model.realtimeChanged(resync = true)
        service.commandRead = { listOf(command) }
        completeAndRun(old, listOf(command.copy(id = "previous")))
        assertEquals(listOf(listOf(command.id)), service.usageWrites)
        assertEquals(2, service.commandReads)
    }

    @Test
    fun aSearchResultFromBeforeCreationCannotSettleAnAcceptedSend() {
        for (closeSearch in listOf(false, true)) {
            workflowTest {
                val old = service.holdCatalog()
                openSearch()
                val current = service.holdCatalog()
                val command = catalogList.single().command
                service.commandRead = { listOf(command) }
                model.realtimeChanged(workflowThreads = setOf("one"))
                model.repository.recordUse(setOf(command.name))
                runCurrent()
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
    }

    @Test
    fun resyncDuringTheLastCommandAttemptSurvivesNetworkFailureButStopsOnDenial() {
        for (denied in listOf(false, true)) {
            workflowTest {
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

    @Test
    fun matchingCreationDuringLookupKeepsAcceptedSendsWaitingForTheNewCommand() = workflowTest {
        val old = CompletableDeferred<List<ComposerWorkflow>>()
        val command = catalogList.single().command
        service.commandRead = { old.await() }
        val visit = scope.launch { model.repository.showSuggestions("one") }
        try {
            runCurrent()
            model.repository.recordUse(setOf(command.name))
            runCurrent()
            service.commandRead = { listOf(command) }
            repeat(2) { model.realtimeChanged(workflowThreads = setOf("one")) }
            completeAndRun(old, emptyList())
            assertEquals(listOf(command), commands)
            assertEquals(listOf(listOf(command.id)), service.usageWrites)
            assertEquals(2, service.commandReads)
            model.realtimeChanged(workflowThreads = setOf("two"))
            runCurrent()
            assertEquals(2, service.commandReads)
            service.commandRead = { emptyList() }
            model.realtimeChanged(resync = true)
            runCurrent()
            assertTrue(checkNotNull(commands).isEmpty())
        } finally {
            visit.cancelAndJoin()
        }
        model.realtimeChanged(workflowThreads = setOf("one"))
        runCurrent()
        assertEquals(3, service.commandReads)
    }
}
