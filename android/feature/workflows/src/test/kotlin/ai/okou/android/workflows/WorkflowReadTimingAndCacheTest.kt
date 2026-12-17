@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.workflows

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.state.WorkflowTab
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal class WorkflowReadTimingAndCacheTest : WorkflowModelTestFixture() {
    private class AuthState {
        var authorized = true
        val failures = mutableListOf<Exception>()
    }

    private val WorkflowModel.ui
        get() = state.value

    private fun Service.installWeeklyRule(
        connections: Set<String>? = null,
    ): WorkflowAutomationVariant1 {
        val rule = weeklyRule()
        detail = detail.copy(automations = listOf(rule))
        rulesRead = {
            listOf(WorkspaceWorkflowAutomationsItem(workflow = summary, automation = rule))
        }
        if (connections != null) connectionsRead = { connections }
        return rule
    }

    private fun Service.holdSave() =
        CompletableDeferred<WorkflowDetail>().also { d ->
            updateInstructions = { _, _ -> d.await() }
        }

    private fun TestScope.selectAndRun(
        model: WorkflowModel,
        id: String?,
        tab: WorkflowTab? = null,
    ) {
        if (tab != null) model.select(id, tab) else model.select(id)
        runCurrent()
    }

    private fun TestScope.openDetail(model: WorkflowModel, id: String, tab: WorkflowTab? = null) {
        model.visibilityChanged(true)
        selectAndRun(model, id, tab)
    }

    private fun TestScope.reauthReopen(model: WorkflowModel, auth: AuthState) {
        model.visibilityChanged(false)
        auth.authorized = true
        model.visibilityChanged(true)
        runCurrent()
    }

    private fun <T> TestScope.completeAndRun(d: CompletableDeferred<T>, value: T) {
        d.complete(value)
        runCurrent()
    }

    private fun TestScope.failAndRun(d: CompletableDeferred<*>, error: Throwable) {
        d.completeExceptionally(error)
        runCurrent()
    }

    private fun WorkflowModel.assertSnapshots(present: Boolean) {
        for ((name, value) in
            listOf(
                "catalog" to ui.catalog,
                "rules" to ui.rules,
                "connections" to ui.connections,
                "detail" to ui.detail,
            )) {
            if (present) assertNotNull(name, value) else assertNull(name, value)
        }
    }

    private fun WorkflowModel.assertColdDetail() {
        assertNull(ui.detail)
        assertNotNull(ui.detailReadStart)
    }

    private fun WorkflowModel.assertWriteEvicted() {
        assertFalse(ui.writing)
        assertNull(ui.editing)
        assertNull(ui.detail)
    }

    private suspend fun TestScope.runWithAuth(
        immediate: Boolean = false,
        service: Service = Service(),
        configure: (Service) -> Unit = {},
        afterClear: () -> Unit = {},
        action: suspend TestScope.(Service, WorkflowModel, AuthState) -> Unit,
    ) {
        Dispatchers.setMain(
            if (immediate) UnconfinedTestDispatcher(testScheduler)
            else StandardTestDispatcher(testScheduler),
        )
        configure(service)
        val store = ViewModelStore()
        val auth = AuthState()
        val model =
            ViewModelProvider(
                store,
                viewModelFactory {
                    initializer {
                        WorkflowModel(
                            service,
                            { auth.authorized },
                            {
                                auth.authorized = false
                                auth.failures += it
                            },
                        ) {
                            testScheduler.currentTime
                        }
                    }
                },
            )[WorkflowModel::class.java]
        try {
            model.foregroundChanged(true)
            action(service, model, auth)
        } finally {
            store.clear()
            afterClear()
            if (!immediate) runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun invalidatedOpenDetailUpdatesInPlaceAndColdReloadsOnReentry() = check { service, model ->
        val rule = service.installWeeklyRule()
        service.toggle = { _, _ -> throw networkError("response lost") }
        openDetail(model, service.summary.id, WorkflowTab.Automations)
        assertNotNull(model.ui.detail)
        assertEquals(1, service.detailReads)
        val heldDetail = service.holdDetail()
        model.toggle(rule)
        runCurrent()
        assertNotNull(model.ui.detail)
        val renamed = service.summary.copy(displayName = "Updated release review")
        val disabledRule = rule.copy(enabled = false)
        service.catalogRead = { listOf(renamed) }
        service.rulesRead = {
            listOf(WorkspaceWorkflowAutomationsItem(workflow = renamed, automation = disabledRule))
        }
        model.visibilityChanged(false, retainCurrentVisit = true)
        model.visibilityChanged(true, retainCurrentVisit = true)
        runCurrent()
        assertEquals("Updated release review", model.ui.detail?.displayName)
        assertFalse(model.ui.detail?.automations?.single()?.enabled ?: true)
        selectAndRun(model, null)
        selectAndRun(model, service.summary.id, WorkflowTab.Automations)
        model.assertColdDetail()
        completeAndRun(
            heldDetail,
            service.detail.copy(
                displayName = renamed.displayName,
                automations = listOf(disabledRule),
            ),
        )
        assertEquals("Updated release review", model.ui.detail?.displayName)
        assertNull(model.ui.detailReadStart)
    }

    @Test
    fun unauthorizedReadsAndWritesEvictWorkflowSnapshotsAndReportAfterDeselect() = runTest {
        lateinit var rule: WorkflowAutomationVariant1
        runWithAuth(configure = { rule = it.installWeeklyRule(connections = setOf("gmail")) }) {
            service,
            model,
            auth ->
            openDetail(model, service.summary.id, WorkflowTab.Automations)
            model.assertSnapshots(present = true)
            model.searchVisibilityChanged(true)
            service.rulesRead = { throw httpError(401) }
            model.select(null)
            reforeground(model)
            assertEquals(1, auth.failures.size)
            assertEquals(401, (auth.failures.single() as? ApiFailure.Http)?.status)
            model.assertSnapshots(present = false)
            val heldCatalog = service.holdCatalog()
            val heldRules = CompletableDeferred<List<WorkspaceWorkflowAutomationsItem>>()
            service.rulesRead = { heldRules.await() }
            val heldConnections = service.holdConnections()
            val heldDetail = service.holdDetail()
            reauthReopen(model, auth)
            assertNull(model.ui.catalog)
            assertNotNull(model.ui.catalogStartedAt)
            assertNull(model.ui.rules)
            assertNull(model.ui.connections)
            selectAndRun(model, service.summary.id, WorkflowTab.Automations)
            assertNull(model.ui.detail)
            failAndRun(heldCatalog, httpError(401))
            assertNull(model.ui.catalogStartedAt)
            assertNull(model.ui.detailReadStart)
            assertEquals(2, auth.failures.size)
            auth.authorized = true
            completeAndRun(
                heldRules,
                listOf(
                    WorkspaceWorkflowAutomationsItem(workflow = service.summary, automation = rule),
                ),
            )
            assertNull(model.ui.rules)
            val reloadedCatalog = service.holdCatalog()
            model.searchVisibilityChanged(false)
            reopen(model)
            reloadedCatalog.complete(listOf(service.summary))
            heldConnections.complete(setOf("gmail"))
            heldDetail.complete(service.detail)
            selectAndRun(model, null)
            selectAndRun(model, service.summary.id, WorkflowTab.Automations)
            assertNotNull(model.ui.catalog)
            assertNotNull(model.ui.detail)
            val heldSave = service.holdSave()
            val opened = model.editableInstructions()
            editAndSave(model, opened.copy(value = opened.value.copy(instruction = "Updated")))
            assertTrue(model.ui.writing)
            assertNotNull(model.ui.editing)
            failAndRun(heldSave, ApiFailure.Unauthenticated())
            assertEquals(3, auth.failures.size)
            assertTrue(auth.failures.last() is ApiFailure.Unauthenticated)
            model.assertWriteEvicted()
            val nextCatalog = service.holdCatalog()
            val nextDetail = service.holdDetail()
            reauthReopen(model, auth)
            assertNull(model.ui.catalog)
            assertNotNull(model.ui.catalogStartedAt)
            selectAndRun(model, service.summary.id, WorkflowTab.Automations)
            model.assertColdDetail()
            nextCatalog.complete(listOf(service.summary))
            completeAndRun(nextDetail, service.detail)
            assertNotNull(model.ui.catalog)
            assertNotNull(model.ui.detail)
            val heldToggle = CompletableDeferred<WorkflowAutomation>()
            service.toggle = { _, _ -> heldToggle.await() }
            model.toggle(rule)
            runCurrent()
            assertTrue(model.ui.writing)
            model.select(null)
            failAndRun(heldToggle, httpError(401))
            assertEquals(4, auth.failures.size)
            assertFalse(model.ui.writing)
            assertTrue(model.ui.toggles.isEmpty())
            assertNull(model.ui.catalog)
        }
    }

    @Test
    fun siblingRead401CancelsInFlightWriteAndImmediate401ClearsReadMarks() = runTest {
        val primaryService = Service()
        val heldSave = CompletableDeferred<WorkflowDetail>()
        runWithAuth(
            service = primaryService,
            configure = {
                val _ = it.installWeeklyRule(connections = setOf("gmail"))
            },
            afterClear = {
                val _ = heldSave.complete(primaryService.detail)
            },
        ) { service, model, auth ->
            openDetail(model, service.summary.id, WorkflowTab.Automations)
            assertNotNull(model.ui.detail)
            val heldConnections = service.holdConnections()
            reforeground(model)
            service.updateInstructions = { _, _ ->
                withContext(NonCancellable) { heldSave.await() }
            }
            val opened = model.editableInstructions()
            val edited = opened.copy(value = opened.value.copy(instruction = "Pending edit"))
            editAndSave(model, edited)
            assertTrue(model.ui.writing)
            assertNotNull(model.ui.editing)
            failAndRun(heldConnections, httpError(401))
            assertFalse(auth.authorized)
            assertEquals(1, auth.failures.size)
            model.assertWriteEvicted()
            assertNull(model.ui.catalog)
            auth.authorized = true
            service.connectionsRead = { setOf("gmail") }
            reforeground(model)
            val replacementSave = service.holdSave()
            editAndSave(model, edited)
            assertTrue(model.ui.writing)
            completeAndRun(heldSave, service.detail.copy(displayName = "Stale post-401 save"))
            assertEquals(service.detail.displayName, model.ui.detail?.displayName)
            assertTrue(model.ui.writing)
            completeAndRun(replacementSave, service.detail.copy(displayName = "New save"))
            assertEquals("New save", model.ui.detail?.displayName)
            assertFalse(model.ui.writing)
        }
        runWithAuth(immediate = true, configure = { it.catalogRead = { throw httpError(401) } }) {
            service,
            model,
            auth ->
            model.visibilityChanged(true)
            assertFalse(auth.authorized)
            assertNull(model.ui.catalog)
            assertNull(model.ui.catalogStartedAt)
            service.catalogRead = { listOf(service.summary) }
            model.visibilityChanged(false)
            auth.authorized = true
            model.visibilityChanged(true)
            assertEquals(listOf(service.summary), model.ui.catalog)
        }
    }

    @Test
    fun changingSelectionDuringInFlightSaveUpdatesDirectoryAndCachesOrEvictsOnFailure() =
        check { service, model ->
            val secondSummary =
                service.summary.copy(
                    id = "b2222222-2222-4222-8222-222222222222",
                    name = "daily-audit",
                    displayName = "Daily audit",
                )
            val secondDetail =
                service.detail.copy(
                    id = secondSummary.id,
                    name = secondSummary.name,
                    displayName = secondSummary.displayName,
                )
            service.catalogRead = { listOf(service.summary, secondSummary) }
            service.detailRead = { if (it == secondDetail.id) secondDetail else service.detail }
            openDetail(model, service.summary.id)
            assertEquals("Release review", model.ui.detail?.displayName)
            val heldSave = service.holdSave()
            val edit =
                model.editableInstructions().let {
                    it.copy(value = it.value.copy(title = "Renamed release review"))
                }
            editAndSave(model, edit)
            assertTrue(model.ui.writing)
            selectAndRun(model, secondSummary.id)
            val confirmedFirst =
                service.detail.copy(
                    displayName = "Renamed release review",
                    instruction = edit.value.instruction,
                )
            service.detail = confirmedFirst
            completeAndRun(heldSave, confirmedFirst)
            assertEquals(secondSummary.id, model.ui.detail?.id)
            assertEquals(
                "Renamed release review",
                model.ui.catalog?.first { it.id == service.summary.id }?.displayName,
            )
            model.select(service.summary.id)
            assertEquals("Renamed release review", model.ui.detail?.displayName)
            runCurrent()
            val failingSave = service.holdSave()
            val nextEdit =
                model.editableInstructions().let {
                    it.copy(value = it.value.copy(instruction = "Uncertain edit"))
                }
            editAndSave(model, nextEdit)
            model.select(null)
            failAndRun(failingSave, networkError("lost response"))
            val heldReload = service.holdDetail()
            selectAndRun(model, service.summary.id)
            model.assertColdDetail()
            completeAndRun(heldReload, confirmedFirst)
            assertEquals("Renamed release review", model.ui.detail?.displayName)
        }
}
