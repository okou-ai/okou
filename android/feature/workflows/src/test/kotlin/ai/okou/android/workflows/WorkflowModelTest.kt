@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.workflows

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequest
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequest
import ai.okou.android.api.generated.workflows.UpdateWorkflowRequest
import ai.okou.android.api.generated.workflows.WorkflowAutomation
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1Kind
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant1
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant1Type
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3EventConfig
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3EventConfigEvent
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3EventConfigMatch
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3EventConfigMatchSubject
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3EventConfigProvider
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3EventType
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3Kind
import ai.okou.android.api.generated.workflows.WorkflowDetail
import ai.okou.android.api.generated.workflows.WorkflowDetailVisibility
import ai.okou.android.api.generated.workflows.WorkflowSummary
import ai.okou.android.api.generated.workflows.WorkflowSummaryVisibility
import ai.okou.android.api.generated.workflows.WorkspaceWorkflowAutomations
import ai.okou.android.api.generated.workflows.WorkspaceWorkflowAutomationsItem
import ai.okou.android.state.WorkflowTab
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

private const val WORKFLOW_TEST_DATE = "2026-04-01T12:00:00.000Z"

internal abstract class WorkflowModelTestFixture {
    protected fun check(action: suspend TestScope.(Service, WorkflowModel) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val service = Service()
        val store = ViewModelStore()
        val model =
            ViewModelProvider(
                store,
                viewModelFactory {
                    initializer {
                        WorkflowModel(
                            WorkflowService(service),
                            { true },
                            { throw it },
                        ) {
                            testScheduler.currentTime
                        }
                    }
                },
            )[WorkflowModel::class.java]
        try {
            model.foregroundChanged(true)
            action(service, model)
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    protected fun TestScope.advance(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    protected fun TestScope.reforeground(model: WorkflowModel) {
        model.foregroundChanged(false)
        model.foregroundChanged(true)
        runCurrent()
    }

    protected fun TestScope.reopen(model: WorkflowModel) {
        model.visibilityChanged(false)
        model.visibilityChanged(true)
        runCurrent()
    }

    protected fun TestScope.openWorkflow(
        model: WorkflowModel,
        id: String,
        tab: WorkflowTab? = null,
    ) {
        if (tab != null) model.select(id, tab) else model.select(id)
        model.visibilityChanged(true)
        runCurrent()
    }

    protected fun TestScope.editAndSave(model: WorkflowModel, edit: WorkflowEdit) {
        model.edit(edit)
        model.save(edit)
        runCurrent()
    }

    protected fun WorkflowModel.editableInstructions() =
        checkNotNull(state.value.detail).editableInstructions()

    protected fun networkError(message: String = "Offline") =
        ApiFailure.Network(IOException(message))

    protected fun httpError(code: Int, retryAfter: Long? = null) =
        ApiFailure.Http(code, null, null, retryAfter)

    protected fun cronSchedule(cron: String = "0 9 * * 1-5") =
        WorkflowAutomationVariant1ScheduleVariant1(
            WorkflowAutomationVariant1ScheduleVariant1Type.CRON,
            cron,
            "UTC",
        )

    protected fun WorkflowAutomationVariant1.paused() = copy(enabled = false, nextRunAt = null)

    protected class Service : WorkflowOperations {
        val summary =
            WorkflowSummary(
                id = "a1111111-1111-4111-8111-111111111111",
                name = "release-review",
                displayName = "Release review",
                description = null,
                visibility = WorkflowSummaryVisibility.PRIVATE,
                ownerUserId = "user-a",
                createdAt = WORKFLOW_TEST_DATE,
                canManage = true,
                canPublish = true,
                official = null,
                importSource = null,
            )
        var detail =
            WorkflowDetail(
                id = summary.id,
                name = summary.name,
                displayName = summary.displayName,
                description = null,
                visibility = WorkflowDetailVisibility.PRIVATE,
                ownerUserId = summary.ownerUserId,
                createdAt = WORKFLOW_TEST_DATE,
                canManage = true,
                canPublish = true,
                official = null,
                importSource = null,
                createdByUserId = summary.ownerUserId,
                updatedByUserId = summary.ownerUserId,
                updatedAt = WORKFLOW_TEST_DATE,
                instruction = null,
                files = null,
                recap = null,
                fileContents = null,
                automations = emptyList(),
            )
        var catalogRead: suspend () -> List<WorkflowSummary> = { listOf(summary) }
        var detailRead: suspend (String) -> WorkflowDetail = { detail }
        var rulesRead: suspend () -> WorkspaceWorkflowAutomations = { emptyList() }
        var connectionsRead: suspend () -> Set<String> = { emptySet() }
        var toggle: suspend (String, Boolean) -> WorkflowAutomation = { _, _ ->
            error("Unexpected automation toggle")
        }
        var createRule: suspend (String, CreateWorkflowAutomationRequest) -> WorkflowAutomation =
            { _, _ ->
                throw ApiFailure.Network(IOException("Automation response was lost"))
            }
        var updateRule: suspend (String, UpdateWorkflowAutomationRequest) -> WorkflowAutomation =
            { _, _ ->
                error("Unexpected automation update")
            }
        var updateInstructions: (suspend (String, UpdateWorkflowRequest) -> WorkflowDetail)? = null
        val toggleRequests = mutableListOf<Pair<String, Boolean>>()
        val workflowUpdates = mutableListOf<UpdateWorkflowRequest>()
        var detailReads = 0
            private set

        var catalogReads = 0
            private set

        var ruleReads = 0
            private set

        var connectionReads = 0
            private set

        var createAttempts = 0
            private set

        fun weeklyRule() =
            WorkflowAutomationVariant1(
                id = "weekly",
                ownerUserId = summary.ownerUserId,
                enabled = true,
                chatThreadId = null,
                nextRunAt = WORKFLOW_TEST_DATE,
                lastRunAt = null,
                official = null,
                kind = WorkflowAutomationVariant1Kind.SCHEDULE,
                schedule =
                    WorkflowAutomationVariant1ScheduleVariant1(
                        WorkflowAutomationVariant1ScheduleVariant1Type.CRON,
                        "0 9 * * 1",
                        "UTC",
                    ),
                scheduleSummary = "Weekly at 09:00",
            )

        fun setSingleRule(rule: WorkflowAutomation) {
            detail = detail.copy(automations = listOf(rule))
            rulesRead = { listOf(WorkspaceWorkflowAutomationsItem(summary, rule)) }
        }

        override suspend fun workflows(): List<WorkflowSummary> {
            catalogReads++
            return catalogRead()
        }

        fun holdCatalog() =
            CompletableDeferred<List<WorkflowSummary>>().also { deferred ->
                catalogRead = { deferred.await() }
            }

        fun holdDetail() =
            CompletableDeferred<WorkflowDetail>().also { deferred ->
                detailRead = { deferred.await() }
            }

        fun holdConnections() =
            CompletableDeferred<Set<String>>().also { deferred ->
                connectionsRead = { deferred.await() }
            }

        override suspend fun workflow(id: String): WorkflowDetail {
            detailReads++
            return detailRead(id)
        }

        override suspend fun workflowAutomations(): WorkspaceWorkflowAutomations {
            ruleReads++
            return rulesRead()
        }

        override suspend fun workflowConnections(): Set<String> {
            connectionReads++
            return connectionsRead()
        }

        override suspend fun workflowAutomation(id: String): WorkflowAutomation =
            error("Unexpected automation read")

        override suspend fun updateWorkflow(
            id: String,
            request: UpdateWorkflowRequest,
        ): WorkflowDetail {
            workflowUpdates += request
            updateInstructions?.let {
                return it(id, request)
            }
            detail =
                detail.copy(instruction = (request.instruction as CanonicalOptional.Present).value)
            return detail
        }

        override suspend fun createAutomation(
            workflowId: String,
            request: CreateWorkflowAutomationRequest,
        ): WorkflowAutomation {
            createAttempts++
            return createRule(workflowId, request)
        }

        override suspend fun updateAutomation(
            id: String,
            request: UpdateWorkflowAutomationRequest,
        ): WorkflowAutomation = updateRule(id, request)

        override suspend fun setAutomationEnabled(
            id: String,
            enabled: Boolean,
        ): WorkflowAutomation {
            toggleRequests += id to enabled
            return toggle(id, enabled)
        }
    }
}

private val WorkflowModel.ui
    get() = state.value

private fun TestScope.showDirectory(model: WorkflowModel, visible: Boolean = true) {
    model.visibilityChanged(visible)
    runCurrent()
}

private fun TestScope.openSearch(model: WorkflowModel) {
    model.searchVisibilityChanged(true)
    runCurrent()
}

private fun TestScope.selectAndRun(model: WorkflowModel, id: String?, tab: WorkflowTab? = null) {
    if (tab != null) model.select(id, tab) else model.select(id)
    runCurrent()
}

private fun TestScope.saveAndRun(model: WorkflowModel, edit: WorkflowEdit) {
    model.save(edit)
    runCurrent()
}

private fun TestScope.toggleAndRun(model: WorkflowModel, rule: WorkflowAutomation) {
    model.toggle(rule)
    runCurrent()
}

private fun <T> TestScope.completeAndRun(deferred: CompletableDeferred<T>, value: T) {
    deferred.complete(value)
    runCurrent()
}

private fun TestScope.release(deferred: CompletableDeferred<Unit>) = completeAndRun(deferred, Unit)

private fun <T> gated(gate: CompletableDeferred<Unit>, value: () -> T): suspend () -> T = {
    gate.await()
    value()
}

private fun WorkflowEdit.Instructions.withInstruction(text: String) =
    copy(value = value.copy(instruction = text))

private fun WorkflowModel.instructionDraft() = ui.editor as WorkflowEdit.Instructions

private fun assertCatalogState(
    model: WorkflowModel,
    catalog: List<WorkflowSummary>?,
    refreshing: Boolean,
    failed: Boolean = false,
) {
    assertEquals(catalog?.map(WorkflowSummary::toCatalogItem), model.ui.catalog)
    assertEquals(refreshing, model.ui.catalogRefreshing)
    if (failed) assertTrue(model.ui.catalogFailure is WorkflowReadFailure.Failed)
    else assertNull(model.ui.catalogFailure)
}

private fun assertDisablingToggle(model: WorkflowModel, id: String, phase: WorkflowTogglePhase) =
    assertEquals(WorkflowToggle(false, phase), model.ui.toggles[id])

private fun assertRuleSettled(model: WorkflowModel, rule: WorkflowAutomation) {
    assertEquals(listOf(rule), model.ui.detail?.automations)
    assertTrue(model.ui.toggles.isEmpty())
}

internal class WorkflowModelTest : WorkflowModelTestFixture() {
    @Test
    fun reopeningRevalidatesEachRangeAndOnlyShowsItsUnexpiredCache() = check { service, model ->
        val rules = CompletableDeferred<WorkspaceWorkflowAutomations>()
        service.rulesRead = { rules.await() }
        val connections = service.holdConnections()

        showDirectory(model)
        advanceTimeBy(1_000)
        completeAndRun(rules, emptyList())
        advanceTimeBy(1_000)
        completeAndRun(connections, setOf("gmail"))
        advanceTimeBy(1_000)
        selectAndRun(model, service.summary.id)

        val refresh = CompletableDeferred<Unit>()
        service.catalogRead = gated(refresh) { listOf(service.summary) }
        service.rulesRead = gated(refresh) { emptyList() }
        service.connectionsRead = gated(refresh) { setOf("gmail") }
        service.detailRead = {
            refresh.await()
            service.detail
        }

        reopen(model)
        assertEquals(listOf(service.summary.toCatalogItem()), model.ui.catalog)
        assertTrue(model.ui.rules?.isEmpty() == true)
        assertEquals(setOf("gmail"), model.ui.connections)
        assertEquals(service.detail, model.ui.detail)
        assertEquals(2, service.catalogReads)
        assertEquals(2, service.ruleReads)
        assertEquals(2, service.connectionReads)
        assertEquals(2, service.detailReads)

        advanceTimeBy(597_000)
        assertEquals(listOf(service.summary.toCatalogItem()), model.ui.catalog)
        reopen(model)
        assertNull(model.ui.catalog)
        assertTrue(model.ui.rules?.isEmpty() == true)
        assertEquals(setOf("gmail"), model.ui.connections)
        assertEquals(service.detail, model.ui.detail)

        advanceTimeBy(1_000)
        reopen(model)
        assertNull(model.ui.rules)
        assertEquals(setOf("gmail"), model.ui.connections)
        assertEquals(service.detail, model.ui.detail)

        advanceTimeBy(1_000)
        reopen(model)
        assertNull(model.ui.connections)
        assertEquals(service.detail, model.ui.detail)

        advanceTimeBy(1_000)
        reopen(model)
        assertNull(model.ui.detail)
        release(refresh)
        assertEquals(listOf(service.summary.toCatalogItem()), model.ui.catalog)
        assertEquals(service.detail, model.ui.detail)
    }

    @Test
    fun detailReadKeepsItsDispatchTimeThroughRetryAndResetsOnSelection() = check { service, model ->
        val firstId = service.summary.id
        val nextId = "a2222222-2222-4222-8222-222222222222"
        val finish = CompletableDeferred<Unit>()
        val attempts = mutableListOf<String>()
        service.detailRead = { id ->
            attempts += id
            if (attempts.size == 1) throw httpError(503)
            finish.await()
            service.detail.copy(id = id)
        }

        model.select(firstId)
        model.visibilityChanged(true)
        assertNull(model.ui.detailReadStart)
        runCurrent()
        val first = checkNotNull(model.ui.detailReadStart)
        advance(3_000)
        assertEquals(listOf(firstId, firstId), attempts)
        assertEquals(first, model.ui.detailReadStart)
        assertEquals(3_000L, first.startedAt.elapsedNow().inWholeMilliseconds)

        model.select(nextId)
        assertNull(model.ui.detailReadStart)
        runCurrent()
        val next = checkNotNull(model.ui.detailReadStart)
        assertEquals(listOf(firstId, firstId, nextId), attempts)
        assertEquals(nextId, next.workflowId)
        assertEquals(0L, next.startedAt.elapsedNow().inWholeMilliseconds)

        release(finish)
        assertEquals(nextId, model.ui.detail?.id)
        assertNull(model.ui.detailReadStart)
    }

    @Test
    fun workspaceSearchReusesTheUnexpiredCatalogAndSharesItsRefreshWithTheDirectory() =
        check { service, model ->
            showDirectory(model)
            model.visibilityChanged(false)
            val saved = listOf(service.summary)
            assertCatalogState(model, saved, refreshing = false)
            val refresh = CompletableDeferred<Unit>()
            service.catalogRead = {
                refresh.await()
                throw httpError(503)
            }

            openSearch(model)
            assertCatalogState(model, saved, refreshing = true)
            assertEquals(2, service.catalogReads)
            assertEquals(1, service.ruleReads)
            assertEquals(1, service.connectionReads)

            showDirectory(model)
            assertEquals(2, service.catalogReads)
            model.visibilityChanged(false)
            release(refresh)
            assertCatalogState(model, saved, refreshing = true)

            model.searchVisibilityChanged(false)
            assertCatalogState(model, saved, refreshing = false)
            advanceTimeBy(600_000)
            val newCatalog = service.holdCatalog()
            openSearch(model)
            assertCatalogState(model, null, refreshing = true)
            completeAndRun(newCatalog, saved)
            assertCatalogState(model, saved, refreshing = false)
        }

    @Test
    fun searchReplacesAFailedInitialCatalogWithLoadingOnResume() = check { service, model ->
        service.catalogRead = { throw networkError("Connection failed") }
        openSearch(model)

        advance(3_000)
        assertCatalogState(model, null, refreshing = true)
        advance(3_000)
        assertCatalogState(model, null, refreshing = false, failed = true)

        val recovered = service.holdCatalog()
        reforeground(model)
        assertCatalogState(model, null, refreshing = true)
        completeAndRun(recovered, emptyList())
        assertCatalogState(model, emptyList(), refreshing = false)
    }

    @Test
    fun switchingBackShowsCachedDetailAndReadsTheLatestWhileItIsVisible() =
        check { service, model ->
            val first = service.detail
            val second = first.copy(id = "b2222222-2222-4222-8222-222222222222", name = "other")
            service.catalogRead = { listOf(service.summary, service.summary.copy(id = second.id)) }
            service.detailRead = { if (it == first.id) first else second }
            openWorkflow(model, first.id)
            selectAndRun(model, second.id)
            assertEquals(second, model.ui.detail)

            val updated = service.holdDetail()
            model.select(first.id)
            assertEquals(first, model.ui.detail)
            runCurrent()
            assertEquals(3, service.detailReads)
            assertEquals(first, model.ui.detail)

            selectAndRun(model, first.id, WorkflowTab.Automations)
            assertEquals(3, service.detailReads)

            val refreshed = first.copy(displayName = "Refreshed")
            completeAndRun(updated, refreshed)
            assertEquals(refreshed, model.ui.detail)
        }

    @Test
    fun failedCatalogReadRecoversWhenTheAppReturnsToTheForeground() = check { service, model ->
        service.catalogRead = { throw networkError() }
        showDirectory(model)

        assertEquals(1, service.catalogReads)
        assertNull(model.ui.catalogFailure)
        assertNull(model.ui.catalog)
        advance(6_000)
        assertEquals(3, service.catalogReads)
        assertTrue(model.ui.catalogFailure is WorkflowReadFailure.Failed)

        val response = service.holdCatalog()
        reforeground(model)
        assertEquals(4, service.catalogReads)
        assertCatalogState(model, null, refreshing = true)

        completeAndRun(response, listOf(service.summary))
        assertEquals(listOf(service.summary.toCatalogItem()), model.ui.catalog)
        assertNull(model.ui.catalogFailure)
    }

    @Test
    fun foregroundingRefreshesTheFailedCatalogWhileOnlySearchIsOpen() = check { service, model ->
        openSearch(model)
        val saved = listOf(service.summary.toCatalogItem())
        assertEquals(saved, model.ui.catalog)
        model.searchVisibilityChanged(false)

        service.catalogRead = { throw networkError() }
        openSearch(model)
        advance(6_000)
        assertEquals(4, service.catalogReads)
        assertEquals(saved, model.ui.catalog)
        val first = model.ui.catalogFailure as WorkflowReadFailure.Failed

        reforeground(model)
        advance(6_000)
        assertEquals(7, service.catalogReads)
        assertEquals(saved, model.ui.catalog)
        val second = model.ui.catalogFailure as WorkflowReadFailure.Failed
        assertTrue(second.sequence > first.sequence)

        val refreshed = listOf(service.summary.copy(displayName = "Refreshed"))
        service.catalogRead = { refreshed }
        reforeground(model)
        assertEquals(8, service.catalogReads)
        assertEquals(refreshed.map(WorkflowSummary::toCatalogItem), model.ui.catalog)
        assertNull(model.ui.catalogFailure)
        assertEquals(0, service.ruleReads)
        assertEquals(0, service.connectionReads)

        model.searchVisibilityChanged(false)
        advanceTimeBy(600_000)
        reforeground(model)
        assertEquals(8, service.catalogReads)
    }

    @Test
    fun foregroundingRestartsTheFailedDetailWhileConnectionsArePending() = check { service, model ->
        service.holdConnections()
        service.detailRead = {
            if (service.detailReads <= 3) throw networkError()
            service.detail
        }
        model.select(service.summary.id)
        model.visibilityChanged(true)
        advance(6_000)
        assertTrue(model.ui.detailFailure is WorkflowReadFailure.Failed)

        reforeground(model)
        assertEquals(service.detail, model.ui.detail)
        assertNull(model.ui.detailFailure)
        assertNull(model.ui.connections)
    }

    @Test
    fun cachedReadsWaitForTwoRetriesAndRetainTheEditorOnTerminalFailure() =
        check { service, model ->
            openWorkflow(model, service.summary.id)
            assertNotNull(model.ui.catalog)
            val editing = model.editableInstructions().withInstruction("Unsaved edit")
            model.edit(editing)

            val catalogAttempts = mutableListOf<Long>()
            val start = testScheduler.currentTime
            service.catalogRead = {
                catalogAttempts += testScheduler.currentTime - start
                if (catalogAttempts.size <= 3) throw networkError()
                listOf(service.summary)
            }
            reforeground(model)

            advance(5_999)
            assertEquals(listOf(0L, 3_000L), catalogAttempts)
            assertEquals(listOf(service.summary.toCatalogItem()), model.ui.catalog)
            assertNull(model.ui.catalogFailure)
            assertNull(model.ui.detailFailure)
            assertEquals(editing, model.ui.editor)
            assertEquals(2, service.detailReads)

            advance(1)
            assertTrue(model.ui.catalogFailure is WorkflowReadFailure.Failed)
            assertEquals(listOf(service.summary.toCatalogItem()), model.ui.catalog)
            assertEquals(editing, model.ui.editor)
            advance(60_000)
            assertEquals(listOf(0L, 3_000L, 6_000L), catalogAttempts)

            reforeground(model)
            assertEquals(listOf(0L, 3_000L, 6_000L, 66_000L), catalogAttempts)
            assertNull(model.ui.catalogFailure)
            assertEquals(3, service.detailReads)
        }

    @Test
    fun leavingTheDirectoryCancelsScheduledReadRetries() = check { service, model ->
        service.catalogRead = { throw httpError(503) }
        showDirectory(model)
        assertEquals(1, service.catalogReads)

        model.visibilityChanged(false)
        advance(6_000)
        assertEquals(1, service.catalogReads)

        service.catalogRead = { listOf(service.summary) }
        showDirectory(model)
        assertEquals(2, service.catalogReads)
        assertEquals(listOf(service.summary.toCatalogItem()), model.ui.catalog)
    }

    @Test
    fun olderDetailCannotReplaceNewerCatalogAndRules() = check { service, model ->
        val olderDetail = service.holdDetail()
        val latestSummary = service.summary.copy(displayName = "Renamed on another device")
        val active = service.weeklyRule()
        service.catalogRead = { listOf(latestSummary) }
        service.rulesRead = { listOf(WorkspaceWorkflowAutomationsItem(latestSummary, active)) }

        openWorkflow(model, service.summary.id)
        assertNull(model.ui.detail)
        assertEquals(listOf(latestSummary.toCatalogItem()), model.ui.catalog)
        assertEquals(listOf(active), model.ui.rules?.get(service.summary.id))

        completeAndRun(
            olderDetail,
            service.detail.copy(automations = listOf(active.copy(enabled = false))),
        )
        assertEquals(latestSummary.displayName, model.ui.detail?.displayName)
        assertEquals(listOf(latestSummary.toCatalogItem()), model.ui.catalog)
        assertEquals(listOf(active), model.ui.detail?.automations)
        assertEquals(listOf(active), model.ui.rules?.get(service.summary.id))
    }

    @Test
    fun directoryKeepsConfirmedRulesAfterLeavingDetail() = check { service, model ->
        val rules = CompletableDeferred<WorkspaceWorkflowAutomations>()
        val active = service.weeklyRule()
        service.detail = service.detail.copy(automations = listOf(active))
        service.rulesRead = { rules.await() }
        val connections = service.holdConnections()
        showDirectory(model)
        selectAndRun(model, service.summary.id)
        assertEquals(listOf(active), model.ui.detail?.automations)
        model.select(null)
        assertNull(model.ui.detail)

        val paused = active.copy(enabled = false)
        completeAndRun(rules, listOf(WorkspaceWorkflowAutomationsItem(service.summary, paused)))
        assertNull(model.ui.connections)
        assertEquals(listOf(active), model.ui.rules?.get(service.summary.id))

        completeAndRun(connections, emptySet())
        assertEquals(emptySet<String>(), model.ui.connections)
        assertEquals(listOf(active), model.ui.rules?.get(service.summary.id))

        selectAndRun(model, service.summary.id)
        assertEquals(listOf(active), model.ui.detail?.automations)
        assertEquals(2, service.detailReads)
        advanceTimeBy(600_000)
        val refreshedDetail = service.holdDetail()
        reforeground(model)
        assertEquals(listOf(paused), model.ui.rules?.get(service.summary.id))
        assertEquals(listOf(paused), model.ui.detail?.automations)

        completeAndRun(refreshedDetail, service.detail.copy(automations = listOf(paused)))
        assertEquals(listOf(paused), model.ui.detail?.automations)
    }

    @Test
    fun directoryKeepsConfirmedSummaryWhenOlderCatalogArrives() = check { service, model ->
        showDirectory(model)
        assertEquals(listOf(service.summary.toCatalogItem()), model.ui.catalog)

        val catalog = service.holdCatalog()
        advanceTimeBy(600_000)
        reforeground(model)

        val published =
            service.summary.copy(
                displayName = "Published release review",
                description = "Review the deployment",
                visibility = WorkflowSummaryVisibility.PUBLIC,
            )
        service.detail =
            service.detail.copy(
                displayName = published.displayName,
                description = published.description,
                visibility = WorkflowDetailVisibility.PUBLIC,
            )
        selectAndRun(model, service.summary.id)
        assertEquals(published.displayName, model.ui.detail?.displayName)
        model.select(null)
        completeAndRun(catalog, listOf(service.summary))
        assertEquals(listOf(published.toCatalogItem()), model.ui.catalog)

        model.visibilityChanged(false)
        advanceTimeBy(600_000)
        showDirectory(model)
        assertEquals(listOf(service.summary.toCatalogItem()), model.ui.catalog)
    }

    @Test
    fun lateCatalogLeavesUnavailableWorkflowRemoved() = check { service, model ->
        val other = service.summary.copy(id = "b2222222-2222-4222-8222-222222222222")
        val previous = listOf(service.summary, other)
        service.catalogRead = { previous }
        showDirectory(model)
        assertEquals(previous.map(WorkflowSummary::toCatalogItem), model.ui.catalog)

        val catalog = service.holdCatalog()
        advanceTimeBy(600_000)
        reforeground(model)

        service.detailRead = { throw httpError(404) }
        selectAndRun(model, service.summary.id)
        assertEquals(WorkflowReadFailure.Unavailable, model.ui.detailFailure)
        assertEquals(listOf(other.toCatalogItem()), model.ui.catalog)
        model.select(null)

        completeAndRun(catalog, previous)
        assertEquals(listOf(other.toCatalogItem()), model.ui.catalog)
    }

    @Test
    fun aRefreshedCatalogRemovesAStillFreshDetailThatIsNoLongerVisible() = check { service, model ->
        showDirectory(model)
        advanceTimeBy(60_000)
        selectAndRun(model, service.summary.id)
        assertEquals(service.detail, model.ui.detail)
        model.select(null)

        service.catalogRead = { emptyList() }
        model.visibilityChanged(false)
        advanceTimeBy(540_000)
        showDirectory(model)
        assertEquals(emptyList<WorkflowCatalogItem>(), model.ui.catalog)
        assertEquals(1, service.detailReads)

        service.detailRead = { throw httpError(404) }
        model.select(service.summary.id)
        assertNull(model.ui.detail)
        runCurrent()
        assertEquals(2, service.detailReads)
        assertNull(model.ui.detail)
        assertEquals(WorkflowReadFailure.Unavailable, model.ui.detailFailure)
    }
}

internal class WorkflowWriteModelTest : WorkflowModelTestFixture() {
    @Test
    fun successfulSaveRestartsCatalogWithoutRestartingAnIndependentConnectionRead() =
        check { service, model ->
            var holdCatalog = true
            service.catalogRead = {
                if (holdCatalog) awaitCancellation()
                listOf(service.summary)
            }
            val connections = service.holdConnections()
            openWorkflow(model, service.summary.id)
            assertNotNull(model.ui.detail)
            assertNull(model.ui.catalog)

            holdCatalog = false
            editAndSave(model, model.editableInstructions().withInstruction("Confirmed"))

            assertEquals("Confirmed", model.ui.detail?.instruction)
            assertEquals(listOf(service.summary.toCatalogItem()), model.ui.catalog)
            assertTrue(model.ui.rules?.isEmpty() == true)
            assertEquals(1, service.connectionReads)
            completeAndRun(connections, setOf("gmail"))
            assertEquals(setOf("gmail"), model.ui.connections)
        }

    @Test
    fun instructionSaveUsesTheCurrentEditor() = check { service, model ->
        openWorkflow(model, service.summary.id)
        val opened = model.editableInstructions()
        val previous = opened.withInstruction("Older edit")
        val current = opened.withInstruction("Current edit")
        model.edit(previous)
        model.edit(current)
        saveAndRun(model, previous)

        assertEquals(current, model.ui.editor)
        assertNull(model.ui.detail?.instruction)
        saveAndRun(model, current)
        assertEquals("Current edit", model.ui.detail?.instruction)
        assertNull(model.ui.editor)
    }

    @Test
    fun workflowRefreshFillsAPristineEditorAndSavesDifferencesFromTheLatestFields() =
        check { service, model ->
            openWorkflow(model, service.summary.id)
            model.edit(model.editableInstructions())
            val session = model.ui.editing as WorkflowEditSession.Instructions
            val summary = service.summary.copy(displayName = "New name")
            service.catalogRead = { listOf(summary) }
            val latestDetail = service.holdDetail()
            reforeground(model)

            val pristine = model.instructionDraft()
            assertSame(session, model.ui.editing)
            assertEquals("New name", pristine.value.title)
            assertFalse(pristine.canSave)
            val selection = TextRange(2, 5)
            session.purpose.edit {
                replace(0, length, "My purpose")
                this.selection = selection
            }
            val edited = session.draft
            service.detail =
                service.detail.copy(
                    displayName = summary.displayName,
                    description = "Updated purpose",
                    instruction = "Updated instruction",
                )
            completeAndRun(latestDetail, service.detail)

            val draft = model.instructionDraft()
            assertSame(session, model.ui.editing)
            assertEquals(selection, session.purpose.selection)
            assertEquals(edited.value, draft.value)
            assertEquals("Updated instruction", draft.original.instruction)
            assertTrue(draft.canSave)
            saveAndRun(model, draft)
            val sent = service.workflowUpdates.single()
            assertEquals(CanonicalOptional.Absent, sent.displayName)
            assertEquals(CanonicalOptional.Present("My purpose"), sent.description)
            assertEquals(CanonicalOptional.Present(""), sent.instruction)
            assertNull(model.ui.editor)
        }

    @Test
    fun instructionSaveKeepsTheConfirmedNameWhenTheCommandWasPrefilled() = check { service, model ->
        service.detail = service.detail.copy(displayName = "   ")
        service.catalogRead = {
            listOf(service.summary.copy(displayName = service.detail.displayName))
        }
        openWorkflow(model, service.summary.id)
        model.edit(model.editableInstructions())

        val editing = model.ui.editing as WorkflowEditSession.Instructions
        val instructions = "Review the final launch assets."
        editing.instruction.edit { replace(0, length, instructions) }
        val confirmedTitle = "Release review from another device"
        service.detail = service.detail.copy(displayName = confirmedTitle)
        reforeground(model)

        val draft = model.instructionDraft()
        assertEquals(confirmedTitle, draft.original.title)
        assertEquals(service.summary.name, editing.title.text.toString())
        saveAndRun(model, draft)

        val sent = service.workflowUpdates.single()
        assertEquals(CanonicalOptional.Absent, sent.displayName)
        assertEquals(CanonicalOptional.Present(instructions), sent.instruction)
        assertEquals(confirmedTitle, model.ui.detail?.displayName)
    }

    @Test
    fun workflowEditFromThePreviousFrameUsesTheLatestConfirmedValue() = check { service, model ->
        openWorkflow(model, service.summary.id)
        val opened = model.editableInstructions()
        val rendered = opened.withInstruction("Local edit")
        model.edit(rendered)
        service.detail = service.detail.copy(instruction = "Updated elsewhere")
        reforeground(model)

        val refreshed = model.instructionDraft()
        assertEquals("Updated elsewhere", refreshed.original.instruction)
        model.edit(rendered.withInstruction(opened.value.instruction))
        val current = model.instructionDraft()
        assertEquals(opened.value, current.value)
        assertEquals(refreshed.original, current.original)
        assertTrue(current.canSave)
    }

    @Test
    fun aConfirmedSaveRefreshesTheDetailCacheAge() = check { service, model ->
        openWorkflow(model, service.summary.id)
        advanceTimeBy(590_000)
        editAndSave(model, model.editableInstructions().withInstruction("Confirmed"))
        assertEquals(1, service.detailReads)

        model.visibilityChanged(false)
        advanceTimeBy(20_000)
        service.detailRead = { awaitCancellation() }
        model.visibilityChanged(true)
        assertNull(model.ui.catalog)
        assertEquals("Confirmed", model.ui.detail?.instruction)
        runCurrent()
        assertEquals(2, service.detailReads)
        assertEquals("Confirmed", model.ui.detail?.instruction)
    }

    @Test
    fun uncertainCreationIgnoresAnotherSaveFromTheSameEditor() = check { service, model ->
        openWorkflow(model, service.summary.id)
        val editor = WorkflowEdit.Rule(id = null, original = RuleFields(timezone = "UTC"))
        editAndSave(model, editor)

        assertEquals(WorkflowWriteFailure.UncertainCreate, model.ui.issue?.failure)
        assertEquals(editor, model.ui.editor)
        assertEquals(2, service.detailReads)
        assertEquals(1, service.catalogReads)
        assertEquals(1, service.ruleReads)
        assertEquals(1, service.connectionReads)
        saveAndRun(model, editor)
        assertEquals(1, service.createAttempts)
    }

    @Test
    fun savingEventRulesRecordsSavedRuleIdOnCreateAndUpdate() = check { service, model ->
        fun gmailRule(subject: String) =
            WorkflowAutomationVariant3(
                id = "gmail-created",
                ownerUserId = service.summary.ownerUserId,
                enabled = false,
                chatThreadId = null,
                nextRunAt = null,
                lastRunAt = null,
                official = null,
                kind = WorkflowAutomationVariant3Kind.EVENT,
                schedule = JsonNull,
                scheduleSummary = JsonNull,
                eventType = WorkflowAutomationVariant3EventType.GMAIL_NEW_MESSAGE,
                eventConfig =
                    WorkflowAutomationVariant3EventConfig(
                        provider = WorkflowAutomationVariant3EventConfigProvider.GMAIL,
                        event = WorkflowAutomationVariant3EventConfigEvent.NEW_MESSAGE,
                        match =
                            WorkflowAutomationVariant3EventConfigMatch(
                                subject =
                                    WorkflowAutomationVariant3EventConfigMatchSubject(
                                        contains = subject,
                                    ),
                            ),
                    ),
            )
        val created = gmailRule("Release")
        val updated = gmailRule("Launch")
        service.connectionsRead = { setOf("gmail") }
        service.createRule = { _, _ -> created }
        service.updateRule = { id, _ ->
            assertEquals(created.id, id)
            updated
        }

        openWorkflow(model, service.summary.id, WorkflowTab.Automations)

        fun assertRecordedAndRestored(edit: WorkflowEdit.Rule) {
            editAndSave(model, edit)
            assertEquals(created.id, model.ui.savedRuleId)
            model.ruleSaveFocusRestored(created.id)
            assertNull(model.ui.savedRuleId)
        }
        assertRecordedAndRestored(
            WorkflowEdit.Rule(
                id = null,
                original =
                    RuleFields(
                        trigger = EditableTrigger.Gmail,
                        timezone = "UTC",
                        subject = "Release",
                    ),
            ),
        )
        val opened = checkNotNull(created.editableRule("UTC"))
        assertRecordedAndRestored(opened.copy(value = opened.value.copy(subject = "Launch")))
    }
}

internal class WorkflowToggleModelTest : WorkflowModelTestFixture() {
    private fun TestScope.openRule(
        service: Service,
        model: WorkflowModel,
        rule: WorkflowAutomationVariant1 = service.weeklyRule(),
    ): WorkflowAutomationVariant1 {
        service.setSingleRule(rule)
        showDirectory(model)
        selectAndRun(model, service.summary.id, WorkflowTab.Automations)
        return rule
    }

    @Test
    fun confirmedToggleRetainsTheRuleUntilItsReceiptWithoutAnExtraRead() = check { service, model ->
        val active = openRule(service, model)
        val receipt = CompletableDeferred<WorkflowAutomation>()
        service.toggle = { _, _ -> receipt.await() }
        val originalReads = service.detailReads

        toggleAndRun(model, active)
        assertDisablingToggle(model, active.id, WorkflowTogglePhase.Submitting)
        assertEquals(listOf(active), model.ui.detail?.automations)
        toggleAndRun(model, active)

        val paused = active.paused()
        completeAndRun(receipt, paused)
        assertEquals(listOf(active.id to false), service.toggleRequests)
        assertRuleSettled(model, paused)
        assertEquals(originalReads, service.detailReads)
    }

    @Test
    fun lostToggleReceiptChecksTheSameRuleBeforePublishingSuccess() = check { service, model ->
        val active = openRule(service, model)
        val paused = active.paused()
        val readback = service.holdDetail()
        service.toggle = { _, _ -> throw networkError("Lost response") }

        toggleAndRun(model, active)
        assertDisablingToggle(model, active.id, WorkflowTogglePhase.Checking)
        assertEquals(listOf(active), model.ui.detail?.automations)
        assertNull(model.ui.issue)
        toggleAndRun(model, active)

        completeAndRun(readback, service.detail.copy(automations = listOf(paused)))
        assertEquals(listOf(active.id to false), service.toggleRequests)
        assertRuleSettled(model, paused)
        assertNull(model.ui.issue)
    }

    @Test
    fun leavingDuringAToggleRequiresAReadBeforeTheRuleCanBeChangedAgain() =
        check { service, model ->
            val active = openRule(service, model)
            val receipt = CompletableDeferred<WorkflowAutomation>()
            service.toggle = { _, _ -> receipt.await() }

            toggleAndRun(model, active)
            model.select(null)
            receipt.completeExceptionally(networkError("Lost response"))
            runCurrent()

            val readback = service.holdDetail()
            selectAndRun(model, service.summary.id, WorkflowTab.Automations)
            toggleAndRun(model, active)
            assertEquals(listOf(active.id to false), service.toggleRequests)

            val paused = active.paused()
            completeAndRun(readback, service.detail.copy(automations = listOf(paused)))
            assertEquals(listOf(paused), model.ui.detail?.automations)
        }

    @Test
    fun savingAnEditToTheRuleClearsItsPreviousToggleFailure() = check { service, model ->
        val schedule = cronSchedule()
        val active = openRule(service, model, service.weeklyRule().copy(schedule = schedule))
        service.toggle = { _, _ -> throw networkError("Lost response") }
        toggleAndRun(model, active)
        assertEquals(WorkflowTogglePhase.Failed, model.ui.toggles[active.id]?.phase)

        val original = checkNotNull(active.editableRule("UTC"))
        val changed = original.copy(value = original.value.copy(time = "09:30"))
        val confirmed = active.copy(schedule = schedule.copy(cronExpression = "30 9 * * 1-5"))
        service.updateRule = { id, request ->
            assertEquals(active.id, id)
            assertEquals(changed.value.updateRequest(), request)
            confirmed
        }
        editAndSave(model, changed)

        assertEquals(listOf(confirmed), model.ui.detail?.automations)
        assertNull(model.ui.editor)
        assertNull(model.ui.toggles[active.id])
    }

    @Test
    fun editingAnExistingRuleFollowsConfirmedFieldsWithoutReplacingAnEdit() =
        check { service, model ->
            val schedule = cronSchedule()
            val rule = openRule(service, model, service.weeklyRule().copy(schedule = schedule))
            model.edit(checkNotNull(rule.editableRule("UTC")))
            val editing = model.ui.editing as WorkflowEditSession.Rule
            val weeklyDays = setOf(1, 3)
            model.editRuleOptions(editing) {
                it.copy(value = it.value.copy(weeklyDays = weeklyDays, monthDay = 31))
            }
            assertFalse(editing.draft.canSave)
            fun update(cron: String): WorkflowEdit.Rule {
                service.setSingleRule(rule.copy(schedule = schedule.copy(cronExpression = cron)))
                reforeground(model)
                return model.ui.editor as WorkflowEdit.Rule
            }
            val pristine = update("30 9 * * 1-5")
            assertEquals("09:30", pristine.value.time)
            assertEquals(weeklyDays, pristine.value.weeklyDays)
            assertEquals(31, pristine.value.monthDay)
            assertFalse(pristine.canSave)
            val local = pristine.value.copy(time = "10:00")
            model.edit(pristine.copy(value = local))
            val draft = update("15 9 * * 1-5")
            assertEquals(local, draft.value)
            assertEquals("09:15", draft.original.time)
            assertTrue(draft.canSave)
            val matching = update("0 10 * * 1-5")
            assertEquals(local, matching.value)
            assertFalse(matching.canSave)

            val monthly = update("0 10 29 * *")
            assertEquals(RuleFrequency.Monthly, monthly.value.frequency)
            assertEquals(29, monthly.value.monthDay)
            assertEquals(weeklyDays, monthly.value.weeklyDays)
            assertFalse(monthly.canSave)
        }

    @Test
    fun unavailableReadbackKeepsTheActionUnconfirmedUntilAReadSettlesIt() =
        check { service, model ->
            val active = openRule(service, model)
            service.toggle = { _, _ -> throw networkError("Lost response") }
            val originalReads = service.detailReads
            service.detailRead = { throw networkError("Read unavailable") }

            model.toggle(active)
            advance(6_000)
            assertEquals(originalReads + 3, service.detailReads)
            assertDisablingToggle(model, active.id, WorkflowTogglePhase.Unconfirmed)
            assertEquals(listOf(active), model.ui.detail?.automations)
            toggleAndRun(model, active)
            assertEquals(listOf(active.id to false), service.toggleRequests)

            service.detailRead = { service.detail }
            reforeground(model)
            assertDisablingToggle(model, active.id, WorkflowTogglePhase.Failed)
            val paused = active.paused()
            service.toggle = { _, _ -> paused }
            toggleAndRun(model, active)
            assertEquals(listOf(active.id to false, active.id to false), service.toggleRequests)
            assertRuleSettled(model, paused)
        }

    @Test
    fun toggleRetriesUnexecuted429AndConnectionFailureAndStopsWhenLeavingWorkflow() =
        check { service, model ->
            val active = openRule(service, model)
            val paused = active.paused()
            val attemptTimes = mutableListOf<Long>()
            val started = testScheduler.currentTime
            service.toggle = { _, _ ->
                attemptTimes += testScheduler.currentTime - started
                when (attemptTimes.size) {
                    1 -> throw httpError(429, retryAfter = 2L)
                    2 -> throw ApiFailure.Network(ConnectException("Offline"))
                    else -> paused
                }
            }

            toggleAndRun(model, active)
            assertEquals(listOf(0L), attemptTimes)
            assertEquals(WorkflowTogglePhase.Submitting, model.ui.toggles[active.id]?.phase)
            advance(1_999)
            assertEquals(listOf(0L), attemptTimes)
            advance(1)
            assertEquals(listOf(0L, 2_000L), attemptTimes)
            advance(3_000)

            assertEquals(listOf(0L, 2_000L, 5_000L), attemptTimes)
            assertRuleSettled(model, paused)
            assertNull(model.ui.issue)

            fun assertPreempted429(preempt: () -> Unit, between: () -> Unit) {
                var attempts = 0
                service.toggle = { _, _ ->
                    attempts++
                    throw httpError(429, retryAfter = 60L)
                }
                toggleAndRun(model, paused)
                assertEquals(1, attempts)
                assertTrue(model.ui.writing)
                preempt()
                assertFalse(model.ui.writing)
                assertTrue(model.ui.toggles.isEmpty())
                between()
                advance(60_000)
                assertEquals(1, attempts)
            }

            // Leaving the workflow preempts retry backoff immediately (without blocking writing)
            // and never replays even when reentering before the Retry-After window elapses.
            service.detailRead = { service.detail.copy(automations = listOf(paused)) }
            service.rulesRead = {
                listOf(WorkspaceWorkflowAutomationsItem(service.summary, paused))
            }
            assertPreempted429(
                preempt = { selectAndRun(model, null) },
                between = {
                    advance(2_000)
                    selectAndRun(model, service.summary.id, WorkflowTab.Automations)
                    assertFalse(model.ui.writing)
                },
            )
            assertFalse(model.ui.writing)
            assertTrue(model.ui.toggles.isEmpty())

            // Closing Workflows directly (visibilityChanged(false) without select(null)) also
            // preempts retry backoff immediately so writing does not block catalog search or
            // replay in the background.
            assertPreempted429(
                preempt = {
                    val closedAt = testScheduler.currentTime
                    showDirectory(model, false)
                    assertEquals(closedAt, testScheduler.currentTime)
                },
                between = {
                    val catalogReadsBeforeSearch = service.catalogReads
                    openSearch(model)
                    assertEquals(catalogReadsBeforeSearch + 1, service.catalogReads)
                    model.searchVisibilityChanged(false)
                },
            )
            showDirectory(model)

            // Ambiguous timeout does not retry under retryUnexecutedWrite.
            var timeoutAttempts = 0
            service.toggle = { _, _ ->
                timeoutAttempts++
                throw ApiFailure.Network(SocketTimeoutException("Lost"))
            }
            toggleAndRun(model, paused)
            assertEquals(1, timeoutAttempts)
        }
}
