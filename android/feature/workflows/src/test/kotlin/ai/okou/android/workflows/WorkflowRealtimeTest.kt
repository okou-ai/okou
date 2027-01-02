package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.*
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

internal class WorkflowReadRetryTest : WorkflowModelTestFixture() {
    private class RateLimitedAttempt(private val now: () -> Long) {
        val times = mutableListOf<Long>()
        val releaseLast = CompletableDeferred<Unit>()

        suspend fun fail(): Nothing {
            times += now()
            if (times.size == 3) releaseLast.await()
            throw httpError(429, retryAfter = 9)
        }
    }

    private fun WorkflowTestScope.gmailChatRule() =
        service.gmailRule(null).copy(chatThreadId = "one", workflow = service.boundRule().workflow)

    private fun WorkflowTestScope.pauseAndResumeAtSecondTwo() {
        advance(1_000)
        act { model.foregroundChanged(false) }
        advance(1_000)
        act { model.foregroundChanged(true) }
    }

    @Test
    fun workflowResourcesKeepRetryDeadlinesAndAttemptLimitsAcrossPauseAndResync() = workflowTest {
        val catalog = RateLimitedAttempt { currentTime }
        val rules = RateLimitedAttempt { currentTime }
        val connections = RateLimitedAttempt { currentTime }
        val detail = RateLimitedAttempt { currentTime }
        service.catalogRead = { catalog.fail() }
        service.rulesRead = { rules.fail() }
        service.connectionsRead = { connections.fail() }
        service.detailRead = { detail.fail() }

        openWorkflow()
        assertEquals(listOf(0L), catalog.times)
        assertEquals(listOf(0L), rules.times)
        assertEquals(listOf(0L), connections.times)
        assertEquals(listOf(0L), detail.times)

        pauseAndResumeAtSecondTwo()
        assertEquals(listOf(0L), catalog.times)
        assertEquals(listOf(0L), rules.times)
        assertEquals(listOf(0L), connections.times)
        assertEquals(listOf(0L), detail.times)

        advance(16_000)
        val expected = listOf(0L, 9_000L, 18_000L)
        assertEquals(expected, catalog.times)
        assertEquals(expected, rules.times)
        assertEquals(expected, connections.times)
        assertEquals(expected, detail.times)
        assertNull(ui.catalogFailure)
        assertNull(ui.rulesFailure)
        assertNull(ui.connectionsFailure)
        assertNull(ui.detailFailure)
        assertNotNull(ui.catalogStartedAt)
        assertNotNull(ui.detailReadStart)

        act { model.realtimeChanged(resync = true) }
        val _ = catalog.releaseLast.complete(Unit)
        val _ = rules.releaseLast.complete(Unit)
        val _ = connections.releaseLast.complete(Unit)
        val _ = detail.releaseLast.complete(Unit)
        runCurrent()
        advance(20_000)

        assertEquals(expected, catalog.times)
        assertEquals(expected, rules.times)
        assertEquals(expected, connections.times)
        assertEquals(expected, detail.times)
        assertTrue(ui.catalogFailure is WorkflowReadFailure.Failed)
        assertTrue(ui.rulesFailure is WorkflowReadFailure.Failed)
        assertTrue(ui.connectionsFailure is WorkflowReadFailure.Failed)
        assertTrue(ui.detailFailure is WorkflowReadFailure.Failed)
        assertNull(ui.catalogStartedAt)
        assertNull(ui.detailReadStart)

        val rule = service.weeklyRule()
        service.catalogRead = { summaryList }
        service.setSingleRule(rule, setOf("gmail"))
        service.detailRead = { service.detail }
        act { model.realtimeChanged(resync = true) }
        assertEquals(catalogList, ui.catalog)
        assertEquals(listOf(rule), rulesFor())
        assertEquals(setOf("gmail"), ui.connections)
        assertEquals(service.detail, ui.detail)
        assertNull(ui.catalogFailure)
        assertNull(ui.rulesFailure)
        assertNull(ui.connectionsFailure)
        assertNull(ui.detailFailure)
    }

    private fun WorkflowTestScope.rateLimit(times: MutableList<Long>): Nothing {
        times += currentTime
        throw httpError(429, retryAfter = 9)
    }

    @Test
    fun workflowRetriesWaitForBothTheServerDeadlineAndTheToggleReceipt() {
        for (receiptAt in listOf(1_000L, 12_000L)) {
            for (rejected in listOf(false, true)) workflowTest {
                val active = openRule()
                val receipt = CompletableDeferred<WorkflowAutomation>()
                service.toggle = { _, _ -> receipt.await() }
                val catalog = mutableListOf<Long>()
                val rules = mutableListOf<Long>()
                val detail = mutableListOf<Long>()
                val connections = mutableListOf<Long>()
                service.catalogRead = { rateLimit(catalog) }
                service.rulesRead = { rateLimit(rules) }
                service.detailRead = { rateLimit(detail) }
                service.connectionsRead = { rateLimit(connections) }

                act { model.realtimeChanged(resync = true) }
                advance(1_000)
                toggleAndRun(active)
                repeat(2) { act { model.realtimeChanged(resync = true) } }
                advance(receiptAt - currentTime)
                if (rejected) failAndRun(receipt, httpError(400))
                else completeAndRun(receipt, active.paused())
                advance(30_000)

                val retryAt = maxOf(9_000L, receiptAt)
                val expected = listOf(0L, retryAt, retryAt + 9_000L)
                assertEquals(expected, catalog)
                assertEquals(expected, rules)
                assertEquals(expected, detail)
                assertEquals(listOf(0L, 9_000L, 18_000L), connections)
                assertSnapshots(present = true)
                assertRuleSettled(if (rejected) active else active.paused())
                assertTrue(ui.detailFailure is WorkflowReadFailure.Failed)
            }
        }
    }

    @Test
    fun overdueReadsWaitForForegroundAndSaveButConnectionsOnlyWaitForForeground() {
        for (saveFirst in listOf(true, false)) workflowTest(immediate = true) {
            openWorkflow()
            val receipt = service.holdSave()
            val catalog = mutableListOf<Long>()
            val rules = mutableListOf<Long>()
            val detail = mutableListOf<Long>()
            val chat = mutableListOf<Long>()
            val connections = mutableListOf<Long>()
            service.catalogRead = { rateLimit(catalog) }
            service.rulesRead = { rateLimit(rules) }
            service.detailRead = { rateLimit(detail) }
            service.chatRead = { rateLimit(chat) }
            service.connectionsRead = { rateLimit(connections) }
            act { model.realtimeChanged(resync = true) }
            showChat("one")

            advance(1_000)
            editAndSave(editableInstructions().withInstruction("Saved"))
            act { model.foregroundChanged(false) }
            advance(10_000)
            val saved = service.detail.copy(instruction = "Saved")
            if (saveFirst) completeAndRun(receipt, saved) else act { model.foregroundChanged(true) }
            advance(2_000)
            if (saveFirst) act { model.foregroundChanged(true) } else completeAndRun(receipt, saved)
            advance(30_000)

            val expected = listOf(0L, 13_000L, 22_000L)
            assertEquals(expected, catalog)
            assertEquals(expected, rules)
            assertEquals(expected, detail)
            assertEquals(expected, chat)
            assertEquals(if (saveFirst) expected else listOf(0L, 11_000L, 20_000L), connections)
            assertEquals("Saved", ui.detail?.instruction)
            assertEquals(1, service.workflowUpdates.size)
            assertTrue(ui.detailFailure is WorkflowReadFailure.Failed)
            assertTrue(chatState.failure is WorkflowReadFailure.Failed)
        }
    }

    @Test
    fun aPreSaveResponseCannotReplaceTheReceiptOrANewerDraft() = workflowTest {
        openWorkflow()
        val stale = CompletableDeferred<WorkflowDetail>()
        service.detailRead = { withContext(NonCancellable) { stale.await() } }
        val draft: WorkflowEdit.Instructions
        try {
            act { model.realtimeChanged(automationThreads = setOf("one")) }
            val receipt = service.holdSave()
            editAndSave(editableInstructions().withInstruction("Saved"))
            act { model.foregroundChanged(false) }
            val saved = service.detail.copy(instruction = "Saved")
            completeAndRun(receipt, saved)
            service.detailRead = { saved }
            act { model.foregroundChanged(true) }
            draft = editableInstructions().withInstruction("New edit")
            model.edit(draft)
        } finally {
            completeAndRun(stale, service.detail)
        }

        assertEquals(3, service.detailReads)
        assertEquals("Saved", ui.detail?.instruction)
        assertEquals(draft, ui.editor)
        assertEquals(1, service.workflowUpdates.size)
    }

    @Test
    fun aLostToggleReceiptStillGetsAFullReadDuringSharedAccessBackoff() = workflowTest {
        val active = service.weeklyRule()
        service.setSingleRule(active)
        service.detail = service.detail.copy(visibility = WorkflowDetailVisibility.PUBLIC)
        service.catalogRead = {
            listOf(service.summary.copy(visibility = WorkflowSummaryVisibility.PUBLIC))
        }
        val access = mutableListOf<Long>()
        service.access = {
            access += currentTime
            throw httpError(429, retryAfter = 9)
        }
        openWorkflow()
        advance(1_000)
        service.toggle = { _, _ ->
            service.setSingleRule(active.paused())
            throw networkError("Lost response")
        }
        toggleAndRun(active)
        advance(25_000)

        assertRuleSettled(active.paused())
        assertEquals(2, service.detailReads)
        assertEquals(listOf(0L, 9_000L, 18_000L), access)
        assertTrue(ui.detailFailure is WorkflowReadFailure.Failed)
    }

    @Test
    fun newSelectionDropsTheOldWaitAndLateRulesCannotUndoThePause() = workflowTest {
        val active = openRule()
        val other = service.detail.copy(id = "other", name = "other", automations = emptyList())
        val reads = mutableListOf<Pair<String, Long>>()
        val oldRules = CompletableDeferred<Unit>()
        service.detailRead = { id ->
            reads += id to currentTime
            if (id == workflowId) throw httpError(429, retryAfter = 9)
            other
        }
        service.rulesRead = {
            withContext(NonCancellable) { oldRules.await() }
            listOf(service.automationItem(active))
        }
        val receipt = CompletableDeferred<WorkflowAutomation>()
        service.toggle = { _, _ -> receipt.await() }
        act { model.realtimeChanged(automationThreads = setOf("one")) }
        advance(1_000)
        toggleAndRun(active)
        selectAndRun(other.id)
        val refreshed = active.paused().copy(lastRunAt = active.nextRunAt)
        service.setSingleRule(refreshed)
        completeAndRun(receipt, active.paused())
        release(oldRules)
        advance(10_000)

        assertEquals(listOf(workflowId to 0L, other.id to 1_000L), reads)
        assertEquals(other, ui.detail)
        assertEquals(listOf(refreshed), rulesFor())
    }

    @Test
    fun aRejectedSaveKeepsTheDraftUnlessTheWorkflowIsGone() {
        for (status in listOf(400, 404)) workflowTest {
            openWorkflow()
            val draft = editableInstructions().withInstruction("Unsaved")
            model.edit(draft)
            val reads = mutableListOf<Long>()
            service.detailRead = {
                reads += currentTime
                if (reads.size == 1) throw httpError(429, retryAfter = 9)
                service.detail.copy(description = "Updated")
            }
            service.updateInstructions = { _, _ -> throw httpError(status) }
            act { model.realtimeChanged(automationThreads = setOf("one")) }
            advance(1_000)
            saveAndRun(draft)
            advance(9_000)

            if (status == 404) {
                assertEquals(listOf(0L), reads)
                assertWriteEvicted()
                assertEquals(WorkflowReadFailure.Unavailable, ui.detailFailure)
            } else {
                assertEquals(listOf(0L, 9_000L), reads)
                assertEquals("Updated", ui.detail?.description)
                assertEquals("Unsaved", instructionDraft().value.instruction)
            }
        }
    }

    @Test
    fun chatAutomationsAndChatConnectionsKeepRetryBudgetAcrossPauseAndResync() {
        workflowTest {
            val chatReads = RateLimitedAttempt { currentTime }
            service.chatRead = { chatReads.fail() }
            showChat("one")
            val started = checkNotNull(chatState.startedAt)

            pauseAndResumeAtSecondTwo()
            assertEquals(listOf(0L), chatReads.times)
            assertSame(started, chatState.startedAt)

            advance(16_000)
            val expected = listOf(0L, 9_000L, 18_000L)
            assertEquals(expected, chatReads.times)
            assertNull(chatState.failure)

            act { model.realtimeChanged(resync = true) }
            release(chatReads.releaseLast)
            advance(20_000)
            assertEquals(expected, chatReads.times)
            assertTrue(chatState.failure is WorkflowReadFailure.Failed)
            assertNull(chatState.startedAt)

            val rule = service.boundRule()
            service.chatRead = { listOf(rule) }
            act { model.realtimeChanged(resync = true) }
            assertEquals(listOf(rule), chatState.rules)
            assertNull(chatState.failure)
        }
        workflowTest {
            val rule = gmailChatRule()
            val connections = RateLimitedAttempt { currentTime }
            service.chatRead = { listOf(rule) }
            service.connectionsRead = { connections.fail() }
            showChat("one")
            assertEquals(listOf(0L), connections.times)

            pauseAndResumeAtSecondTwo()
            assertEquals(listOf(0L), connections.times)

            advance(16_000)
            val expected = listOf(0L, 9_000L, 18_000L)
            assertEquals(expected, connections.times)
            assertNull(ui.connectionsFailure)

            act { model.realtimeChanged(resync = true) }
            release(connections.releaseLast)
            advance(20_000)
            assertEquals(expected, connections.times)
            assertTrue(ui.connectionsFailure is WorkflowReadFailure.Failed)

            service.connectionsRead = { setOf("gmail") }
            act { model.realtimeChanged(resync = true) }
            assertEquals(setOf("gmail"), ui.connections)
            assertNull(ui.connectionsFailure)
        }
    }

    @Test
    fun sharedAccessReadKeepsRetryDeadlinesAndAttemptLimitsAcrossPauseAndResync() = workflowTest {
        val access = RateLimitedAttempt { currentTime }
        service.detail = service.detail.copy(visibility = WorkflowDetailVisibility.PUBLIC)
        service.catalogRead = {
            listOf(service.summary.copy(visibility = WorkflowSummaryVisibility.PUBLIC))
        }
        service.access = { access.fail() }

        openWorkflow()
        assertEquals(1, service.detailReads)
        assertEquals(listOf(0L), access.times)
        assertNotNull(ui.detailReadStart)

        pauseAndResumeAtSecondTwo()
        assertEquals(listOf(0L), access.times)

        advance(16_000)
        val expected = listOf(0L, 9_000L, 18_000L)
        assertEquals(expected, access.times)
        assertEquals(1, service.detailReads)
        assertNull(ui.detailFailure)

        act { model.realtimeChanged(resync = true) }
        release(access.releaseLast)
        advance(20_000)
        assertEquals(expected, access.times)
        assertEquals(1, service.detailReads)
        assertTrue(ui.detailFailure is WorkflowReadFailure.Failed)
        assertNull(ui.detailReadStart)
        assertNull(ui.access)

        val confirmed =
            WorkflowAccess(
                WorkflowAccessVisibility.ORGANIZATION,
                WorkflowAccessOrganizationRole.VIEWER,
                canEdit = false,
                canManage = true,
            )
        service.access = { confirmed }
        act { model.realtimeChanged(resync = true) }
        assertEquals(confirmed, ui.access)
        assertNull(ui.detailFailure)
    }

    @Test
    fun pausedReadsKeepTheirRemainingAttemptsThroughFailure() {
        val cases =
            listOf(
                Triple(1_000L, 2_000L, listOf(0L, 9_000L, 18_000L)),
                Triple(1_000L, 11_000L, listOf(0L, 11_000L, 20_000L)),
                Triple(10_000L, 20_000L, listOf(0L, 9_000L, 20_000L)),
            )
        for ((pauseAt, resumeAt, expected) in cases) {
            fun WorkflowTestScope.exhaust(vararg reads: List<Long>) {
                val catalogStart = ui.catalogStartedAt
                val detailStart = ui.detailReadStart
                val chatStart = chatState.startedAt
                advance(pauseAt)
                act { model.foregroundChanged(false) }
                advance(resumeAt - pauseAt)
                assertSame(catalogStart, ui.catalogStartedAt)
                assertSame(detailStart, ui.detailReadStart)
                assertSame(chatStart, chatState.startedAt)
                for (read in reads) assertEquals(expected.filter { it < pauseAt }, read)
                act { model.foregroundChanged(true) }
                advance(30_000)
                for (read in reads) assertEquals(expected, read)
            }

            workflowTest {
                val catalog = mutableListOf<Long>()
                val rules = mutableListOf<Long>()
                val connections = mutableListOf<Long>()
                val detail = mutableListOf<Long>()
                service.catalogRead = { rateLimit(catalog) }
                service.rulesRead = { rateLimit(rules) }
                service.connectionsRead = { rateLimit(connections) }
                service.detailRead = { rateLimit(detail) }

                openWorkflow()
                exhaust(catalog, rules, connections, detail)
                assertTrue(ui.catalogFailure is WorkflowReadFailure.Failed)
                assertTrue(ui.rulesFailure is WorkflowReadFailure.Failed)
                assertTrue(ui.connectionsFailure is WorkflowReadFailure.Failed)
                assertTrue(ui.detailFailure is WorkflowReadFailure.Failed)
                assertNull(ui.catalogStartedAt)
                assertNull(ui.detailReadStart)
            }
            workflowTest {
                val search = mutableListOf<Long>()
                val chat = mutableListOf<Long>()
                service.catalogRead = { rateLimit(search) }
                service.chatRead = { rateLimit(chat) }

                openSearch()
                showChat("one")
                exhaust(search, chat)
                assertTrue(ui.catalogFailure is WorkflowReadFailure.Failed)
                assertTrue(chatState.failure is WorkflowReadFailure.Failed)
                assertNull(ui.catalogStartedAt)
                assertNull(chatState.startedAt)
            }
            workflowTest(immediate = true) {
                val access = mutableListOf<Long>()
                service.detail = service.detail.copy(visibility = WorkflowDetailVisibility.PUBLIC)
                service.catalogRead = {
                    listOf(service.summary.copy(visibility = WorkflowSummaryVisibility.PUBLIC))
                }
                service.access = { rateLimit(access) }

                openWorkflow()
                exhaust(access)
                assertEquals(1, service.detailReads)
                assertTrue(ui.detailFailure is WorkflowReadFailure.Failed)
                assertNull(ui.detailReadStart)
            }
        }
    }

    @Test
    fun interruptedInFlightReadsResetLoadingDeadlinesOnResume() = workflowTest {
        service.catalogRead = { awaitCancellation() }
        service.detailRead = { awaitCancellation() }
        service.chatRead = { awaitCancellation() }
        openWorkflow()
        showChat("one")
        val firstCatalog = checkNotNull(ui.catalogStartedAt)
        val firstDetail = checkNotNull(ui.detailReadStart)
        val firstChat = checkNotNull(chatState.startedAt)

        act { model.foregroundChanged(false) }
        assertNull(ui.catalogStartedAt)
        assertNull(ui.detailReadStart)
        assertNull(chatState.startedAt)

        advance(1_000)
        act { model.foregroundChanged(true) }
        assertNotSame(firstCatalog, checkNotNull(ui.catalogStartedAt))
        assertNotSame(firstDetail, checkNotNull(ui.detailReadStart))
        assertNotSame(firstChat, checkNotNull(chatState.startedAt))
    }

    @Test
    fun resyncDuringAttemptThreeRunsAfterSuccessAndPreservesConfirmedDataOnFailure() {
        workflowTest {
            val staleRule = service.weeklyRule()
            val freshRule = staleRule.paused()
            val catalogTimes = mutableListOf<Long>()
            val rulesTimes = mutableListOf<Long>()
            val connectionTimes = mutableListOf<Long>()
            val detailTimes = mutableListOf<Long>()
            val catalogLast = CompletableDeferred<Unit>()
            val rulesLast = CompletableDeferred<Unit>()
            val connectionsLast = CompletableDeferred<Unit>()
            val detailLast = CompletableDeferred<Unit>()
            service.catalogRead = {
                catalogTimes += currentTime
                when (catalogTimes.size) {
                    1,
                    2 -> throw httpError(429, retryAfter = 9)
                    3 -> {
                        catalogLast.await()
                        listOf(service.summary.copy(displayName = "Stale"))
                    }
                    else -> listOf(service.summary.copy(displayName = "Fresh"))
                }
            }
            service.rulesRead = {
                rulesTimes += currentTime
                when (rulesTimes.size) {
                    1,
                    2 -> throw httpError(429, retryAfter = 9)
                    3 -> {
                        rulesLast.await()
                        listOf(service.automationItem(staleRule))
                    }
                    else -> listOf(service.automationItem(freshRule))
                }
            }
            service.connectionsRead = {
                connectionTimes += currentTime
                when (connectionTimes.size) {
                    1,
                    2 -> throw httpError(429, retryAfter = 9)
                    3 -> {
                        connectionsLast.await()
                        setOf("slack")
                    }
                    else -> setOf("gmail")
                }
            }
            service.detailRead = {
                detailTimes += currentTime
                when (detailTimes.size) {
                    1,
                    2 -> throw httpError(429, retryAfter = 9)
                    3 -> {
                        detailLast.await()
                        service.detail.copy(displayName = "Stale", automations = listOf(staleRule))
                    }
                    else ->
                        service.detail.copy(displayName = "Fresh", automations = listOf(freshRule))
                }
            }

            openWorkflow()
            advance(18_000)
            act { model.realtimeChanged(resync = true) }
            val _ = catalogLast.complete(Unit)
            val _ = rulesLast.complete(Unit)
            val _ = connectionsLast.complete(Unit)
            val _ = detailLast.complete(Unit)
            runCurrent()

            val expected = listOf(0L, 9_000L, 18_000L, 18_000L)
            assertEquals(expected, catalogTimes)
            assertEquals(expected, rulesTimes)
            assertEquals(expected, connectionTimes)
            assertEquals(expected, detailTimes)
            assertEquals("Fresh", ui.catalog?.single()?.displayName)
            assertEquals(listOf(freshRule), rulesFor())
            assertEquals(setOf("gmail"), ui.connections)
            assertEquals("Fresh", ui.detail?.displayName)
        }
        workflowTest {
            val stale = service.boundRule()
            val fresh = stale.paused()
            val chatTimes = mutableListOf<Long>()
            val last = CompletableDeferred<Unit>()
            service.chatRead = {
                chatTimes += currentTime
                when (chatTimes.size) {
                    1,
                    2 -> throw httpError(429, retryAfter = 9)
                    3 -> {
                        last.await()
                        listOf(stale)
                    }
                    else -> listOf(fresh)
                }
            }
            showChat("one")
            advance(18_000)
            act { model.realtimeChanged(resync = true) }
            release(last)

            assertEquals(listOf(0L, 9_000L, 18_000L, 18_000L), chatTimes)
            assertEquals(listOf(fresh), chatState.rules)
            assertNull(chatState.failure)
        }
        workflowTest {
            val rule = service.weeklyRule()
            service.setSingleRule(rule, setOf("gmail"))
            openWorkflow()
            val catalog = RateLimitedAttempt { currentTime }
            val rules = RateLimitedAttempt { currentTime }
            val connections = RateLimitedAttempt { currentTime }
            val detail = RateLimitedAttempt { currentTime }
            service.catalogRead = { catalog.fail() }
            service.rulesRead = { rules.fail() }
            service.connectionsRead = { connections.fail() }
            service.detailRead = { detail.fail() }

            act { model.realtimeChanged(resync = true) }
            pauseAndResumeAtSecondTwo()
            advance(16_000)
            act { model.realtimeChanged(resync = true) }
            val _ = catalog.releaseLast.complete(Unit)
            val _ = rules.releaseLast.complete(Unit)
            val _ = connections.releaseLast.complete(Unit)
            val _ = detail.releaseLast.complete(Unit)
            runCurrent()
            advance(20_000)

            val expected = listOf(0L, 9_000L, 18_000L)
            assertEquals(expected, catalog.times)
            assertEquals(expected, rules.times)
            assertEquals(expected, connections.times)
            assertEquals(expected, detail.times)
            assertTrue(ui.catalogFailure is WorkflowReadFailure.Failed)
            assertTrue(ui.rulesFailure is WorkflowReadFailure.Failed)
            assertTrue(ui.connectionsFailure is WorkflowReadFailure.Failed)
            assertTrue(ui.detailFailure is WorkflowReadFailure.Failed)
            assertEquals(catalogList, ui.catalog)
            assertEquals(listOf(rule), rulesFor())
            assertEquals(setOf("gmail"), ui.connections)
            assertEquals(service.detail, ui.detail)
        }
        workflowTest {
            val rule = service.boundRule()
            service.chatRead = { listOf(rule) }
            showChat("one")
            val chatReads = RateLimitedAttempt { currentTime }
            service.chatRead = { chatReads.fail() }

            act { model.realtimeChanged(resync = true) }
            pauseAndResumeAtSecondTwo()
            advance(16_000)
            act { model.realtimeChanged(resync = true) }
            release(chatReads.releaseLast)
            advance(20_000)

            assertEquals(listOf(0L, 9_000L, 18_000L), chatReads.times)
            assertTrue(chatState.failure is WorkflowReadFailure.Failed)
            assertEquals(listOf(rule), chatState.rules)
        }
    }

    @Test
    fun newSelectionAndDifferentChatDoNotInheritRetryWaits() {
        for (paused in listOf(false, true)) workflowTest {
            val secondId = "b2222222-2222-4222-8222-222222222222"
            val secondDetail = service.detail.copy(id = secondId, name = "other")
            val reads = mutableListOf<Pair<String, Long>>()
            service.catalogRead = {
                listOf(service.summary, service.summary.copy(id = secondId, name = "other"))
            }
            service.detailRead = { id ->
                reads += id to currentTime
                if (id == workflowId) throw httpError(429, retryAfter = 9) else secondDetail
            }
            openWorkflow(workflowId)
            advance(1_000)
            if (paused) act { model.foregroundChanged(false) }
            advance(1_000)
            act { model.select(secondId) }
            if (paused) act { model.foregroundChanged(true) }
            advance(10_000)

            assertEquals(listOf(workflowId to 0L, secondId to 2_000L), reads)
            assertEquals(secondDetail, ui.detail)
        }
        for (paused in listOf(false, true)) workflowTest {
            val other = service.boundRule().copy(id = "other-rule", chatThreadId = "two")
            val reads = mutableListOf<Pair<String, Long>>()
            service.chatRead = { threadId ->
                reads += threadId to currentTime
                if (threadId == "one") throw httpError(429, retryAfter = 9) else listOf(other)
            }
            showChat("one")
            advance(1_000)
            if (paused) act { model.foregroundChanged(false) }
            advance(1_000)
            act { model.showChatAutomations("two") }
            if (paused) act { model.foregroundChanged(true) }
            advance(10_000)

            assertEquals(listOf("one" to 0L, "two" to 2_000L), reads)
            assertEquals(listOf(other), chatState.rules)
        }
    }

    @Test
    fun leavingScopeWhilePausedRetiresRetryWaitsBeforeReentry() {
        val expected = listOf(0L, 12_000L, 21_000L, 30_000L)
        workflowTest {
            val catalog = mutableListOf<Long>()
            val rules = mutableListOf<Long>()
            val connections = mutableListOf<Long>()
            val detail = mutableListOf<Long>()
            service.catalogRead = { rateLimit(catalog) }
            service.rulesRead = { rateLimit(rules) }
            service.connectionsRead = { rateLimit(connections) }
            service.detailRead = { rateLimit(detail) }
            openWorkflow()
            advance(1_000)
            act { model.foregroundChanged(false) }
            advance(10_000)
            act { model.visibilityChanged(false) }
            advance(1_000)
            act { model.foregroundChanged(true) }
            act { model.visibilityChanged(true) }

            advance(30_000)
            assertEquals(expected, catalog)
            assertEquals(expected, rules)
            assertEquals(expected, connections)
            assertEquals(expected, detail)
            assertTrue(ui.detailFailure is WorkflowReadFailure.Failed)
        }
        workflowTest {
            val search = mutableListOf<Long>()
            val chat = mutableListOf<Long>()
            service.catalogRead = { rateLimit(search) }
            service.chatRead = { rateLimit(chat) }
            openSearch()
            showChat("one")
            advance(1_000)
            act { model.foregroundChanged(false) }
            advance(10_000)
            act { model.searchVisibilityChanged(false) }
            showChat(null)
            advance(1_000)
            act { model.foregroundChanged(true) }
            openSearch()
            showChat("one")

            advance(30_000)
            assertEquals(expected, search)
            assertEquals(expected, chat)
            assertTrue(chatState.failure is WorkflowReadFailure.Failed)
        }
    }

    @Test
    fun accessDenialAndSessionLossRetireScheduledRetryWaits() {
        workflowTest {
            val catalog = service.holdCatalog()
            val rules = mutableListOf<Long>()
            val connections = mutableListOf<Long>()
            val detail = mutableListOf<Long>()
            val chat = mutableListOf<Long>()
            service.rulesRead = {
                rules += currentTime
                throw httpError(429, retryAfter = 9)
            }
            service.connectionsRead = {
                connections += currentTime
                throw httpError(429, retryAfter = 9)
            }
            service.detailRead = {
                detail += currentTime
                throw httpError(429, retryAfter = 9)
            }
            service.chatRead = {
                chat += currentTime
                throw httpError(429, retryAfter = 9)
            }
            openWorkflow()
            showChat("one")
            advance(1_000)
            failAndRun(catalog, httpError(403))
            advance(20_000)

            assertEquals(listOf(0L), rules)
            assertEquals(listOf(0L), connections)
            assertEquals(listOf(0L), detail)
            assertEquals(listOf(0L), chat)
            assertEquals(WorkflowReadFailure.Unavailable, ui.catalogFailure)
            assertEquals(WorkflowReadFailure.Unavailable, ui.detailFailure)
            assertEquals(WorkflowReadFailure.Unavailable, chatState.failure)
        }
        workflowTest {
            val rule = gmailChatRule()
            val connections = mutableListOf<Long>()
            service.chatRead = { listOf(rule) }
            service.connectionsRead = {
                connections += currentTime
                throw httpError(429, retryAfter = 9)
            }
            showChat("one")
            advance(1_000)
            service.chatRead = { throw httpError(404) }
            act { model.realtimeChanged(resync = true) }
            advance(20_000)

            assertEquals(listOf(0L), connections)
            assertEquals(WorkflowReadFailure.Unavailable, chatState.failure)
        }
        workflowTestWithAuth { auth ->
            val catalog = service.holdCatalog()
            val rules = mutableListOf<Long>()
            val connections = mutableListOf<Long>()
            val detail = mutableListOf<Long>()
            val chat = mutableListOf<Long>()
            service.rulesRead = {
                rules += currentTime
                throw httpError(429, retryAfter = 9)
            }
            service.connectionsRead = {
                connections += currentTime
                throw httpError(429, retryAfter = 9)
            }
            service.detailRead = {
                detail += currentTime
                throw httpError(429, retryAfter = 9)
            }
            service.chatRead = {
                chat += currentTime
                throw httpError(429, retryAfter = 9)
            }
            openWorkflow()
            showChat("one")
            advance(1_000)
            failAndRun(catalog, httpError(401))
            advance(20_000)

            assertEquals(listOf(0L), rules)
            assertEquals(listOf(0L), connections)
            assertEquals(listOf(0L), detail)
            assertEquals(listOf(0L), chat)
            assertFalse(auth.authorized)
            assertEquals(1, auth.failures.size)
        }
    }

    @Test
    fun sharedAccessPauseKeepsQueuedDetailResyncWithoutExpandingRetryBudget() {
        val confirmed =
            WorkflowAccess(
                WorkflowAccessVisibility.ORGANIZATION,
                WorkflowAccessOrganizationRole.VIEWER,
                canEdit = false,
                canManage = true,
            )
        for (resyncWhilePaused in listOf(false, true)) {
            workflowTest {
                val accessTimes = mutableListOf<Long>()
                service.detail =
                    service.detail.copy(
                        displayName = "Stale",
                        visibility = WorkflowDetailVisibility.PUBLIC,
                    )
                service.catalogRead = {
                    listOf(service.summary.copy(visibility = WorkflowSummaryVisibility.PUBLIC))
                }
                service.access = {
                    accessTimes += currentTime
                    if (accessTimes.size == 1) throw httpError(429, retryAfter = 9)
                    confirmed
                }

                openWorkflow()
                assertEquals(1, service.detailReads)
                service.detailRead = { service.detail.copy(displayName = "Fresh") }

                advance(1_000)
                if (!resyncWhilePaused) act { model.realtimeChanged(resync = true) }
                act { model.foregroundChanged(false) }
                if (resyncWhilePaused) act { model.realtimeChanged(resync = true) }
                advance(1_000)
                act { model.foregroundChanged(true) }
                advance(7_000)

                assertEquals(listOf(0L, 9_000L, 9_000L), accessTimes)
                assertEquals(2, service.detailReads)
                assertEquals("Fresh", ui.detail?.displayName)
                assertEquals(confirmed, ui.access)
                assertNull(ui.detailFailure)
            }
            workflowTest {
                val accessTimes = mutableListOf<Long>()
                service.detail = service.detail.copy(visibility = WorkflowDetailVisibility.PUBLIC)
                service.catalogRead = {
                    listOf(service.summary.copy(visibility = WorkflowSummaryVisibility.PUBLIC))
                }
                service.access = {
                    accessTimes += currentTime
                    throw httpError(429, retryAfter = 9)
                }

                openWorkflow()
                advance(1_000)
                if (!resyncWhilePaused) act { model.realtimeChanged(resync = true) }
                act { model.foregroundChanged(false) }
                if (resyncWhilePaused) act { model.realtimeChanged(resync = true) }
                advance(1_000)
                act { model.foregroundChanged(true) }
                advance(25_000)

                assertEquals(listOf(0L, 9_000L, 18_000L), accessTimes)
                assertEquals(1, service.detailReads)
                assertTrue(ui.detailFailure is WorkflowReadFailure.Failed)
            }
        }
    }

    @Test
    fun movedRunKeepsWorkflowDetailRetryDeadlineAndAttemptLimit() {
        for (recovers in listOf(false, true)) workflowTest {
            val target = service.boundRule()
            val moved = target.copy(workflow = null, chatThreadId = "two")
            val receipt = CompletableDeferred<WorkflowRunResponse>()
            service.chatRead = { listOf(target) }
            service.manualRun = { receipt.await() }
            showChat("one")
            act { model.runChatAutomation("one", target.id) }
            showChat(null)

            val detailTimes = mutableListOf<Long>()
            service.detailRead = {
                detailTimes += currentTime
                if (!recovers || detailTimes.size == 1) throw httpError(429, retryAfter = 9)
                service.detail.copy(automations = listOf(moved))
            }
            openWorkflow(workflowId)
            assertEquals(listOf(0L), detailTimes)

            advance(1_000)
            completeAndRun(receipt, WorkflowRunResponse("two", null))
            assertEquals(listOf(0L), detailTimes)

            advance(if (recovers) 8_000 else 26_000)
            if (recovers) {
                assertEquals(listOf(0L, 9_000L), detailTimes)
                assertEquals(listOf(moved), automations)
                assertNull(ui.detailFailure)
            } else {
                assertEquals(listOf(0L, 9_000L, 18_000L), detailTimes)
                assertTrue(ui.detailFailure is WorkflowReadFailure.Failed)
            }
        }
    }
}
