package ai.okou.android.workflows

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.WorkflowAutomation
import ai.okou.android.api.generated.WorkflowDetail
import ai.okou.android.api.generated.WorkflowSummary
import ai.okou.android.api.generated.WorkspaceWorkflowAutomationsItem
import ai.okou.android.state.WorkflowTab
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class WorkflowReadTimingAndCacheTest : WorkflowModelTestFixture() {
    @Test
    fun sameTickReplacementReadsProduceDistinctCatalogAndDetailMarks() = check { service, model ->
        val firstCatalog = CompletableDeferred<List<WorkflowSummary>>()
        val secondCatalog = CompletableDeferred<List<WorkflowSummary>>()
        var catalogAttempts = 0
        service.catalogRead = {
            if (++catalogAttempts == 1) firstCatalog.await() else secondCatalog.await()
        }
        val firstDetail = CompletableDeferred<WorkflowDetail>()
        val secondDetail = CompletableDeferred<WorkflowDetail>()
        var detailAttempts = 0
        service.detailRead = {
            if (++detailAttempts == 1) firstDetail.await() else secondDetail.await()
        }

        model.visibilityChanged(true)
        runCurrent()
        val firstCatalogMark = checkNotNull(model.state.value.catalogStartedAt)

        model.visibilityChanged(false)
        model.visibilityChanged(true)
        runCurrent()
        val secondCatalogMark = checkNotNull(model.state.value.catalogStartedAt)
        assertNotSame(firstCatalogMark, secondCatalogMark)
        assertNotEquals(firstCatalogMark, secondCatalogMark)

        model.select(service.summary.id)
        runCurrent()
        val firstDetailMark = checkNotNull(model.state.value.detailReadStart?.startedAt)

        model.select(null)
        model.select(service.summary.id)
        runCurrent()
        val secondDetailMark = checkNotNull(model.state.value.detailReadStart?.startedAt)
        assertNotSame(firstDetailMark, secondDetailMark)
        assertNotEquals(firstDetailMark, secondDetailMark)

        secondCatalog.complete(listOf(service.summary))
        secondDetail.complete(service.detail)
        runCurrent()
        assertNull(model.state.value.catalogStartedAt)
        assertNull(model.state.value.detailReadStart)
    }

    @Test
    fun invalidatedOpenDetailUpdatesInPlaceAndColdReloadsOnReentry() = check { service, model ->
        val rule = service.weeklyRule()
        service.detail = service.detail.copy(automations = listOf(rule))
        service.rulesRead = {
            listOf(WorkspaceWorkflowAutomationsItem(workflow = service.summary, automation = rule))
        }
        service.toggle = { _, _ -> throw ApiFailure.Network(IOException("response lost")) }

        model.visibilityChanged(true)
        model.select(service.summary.id, WorkflowTab.Automations)
        runCurrent()
        assertNotNull(model.state.value.detail)
        assertEquals(1, service.detailReads)

        // Unknown toggle outcome evicts the cached detail entry while keeping the open screen live.
        val heldDetail = CompletableDeferred<WorkflowDetail>()
        service.detailRead = { heldDetail.await() }
        model.toggle(rule)
        runCurrent()
        assertNotNull(model.state.value.detail)

        // Subsequent catalog and directory rule refreshes still patch the currently open detail.
        val renamed = service.summary.copy(displayName = "Updated release review")
        val disabledRule = rule.copy(enabled = false)
        service.catalogRead = { listOf(renamed) }
        service.rulesRead = {
            listOf(WorkspaceWorkflowAutomationsItem(workflow = renamed, automation = disabledRule))
        }
        model.visibilityChanged(false, retainCurrentVisit = true)
        model.visibilityChanged(true, retainCurrentVisit = true)
        runCurrent()
        assertEquals("Updated release review", model.state.value.detail?.displayName)
        assertFalse(model.state.value.detail?.automations?.single()?.enabled ?: true)

        // Leaving and re-entering must cold-reload instead of resurrecting an invalidated cache.
        model.select(null)
        runCurrent()
        model.select(service.summary.id, WorkflowTab.Automations)
        runCurrent()
        assertNull(model.state.value.detail)
        assertNotNull(model.state.value.detailReadStart)

        heldDetail.complete(
            service.detail.copy(
                displayName = renamed.displayName,
                automations = listOf(disabledRule),
            ),
        )
        runCurrent()
        assertEquals("Updated release review", model.state.value.detail?.displayName)
        assertNull(model.state.value.detailReadStart)
    }

    @Test
    fun unauthorizedReadsAndWritesEvictWorkflowSnapshotsAndReportAfterDeselect() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val service = Service()
        val rule = service.weeklyRule()
        service.detail = service.detail.copy(automations = listOf(rule))
        service.rulesRead = {
            listOf(WorkspaceWorkflowAutomationsItem(workflow = service.summary, automation = rule))
        }
        service.connectionsRead = { setOf("gmail") }
        val store = ViewModelStore()
        var isAuthorized = true
        val failures = mutableListOf<Exception>()
        val model =
            ViewModelProvider(
                store,
                viewModelFactory {
                    initializer {
                        WorkflowModel(
                            service,
                            { isAuthorized },
                            {
                                isAuthorized = false
                                failures += it
                            },
                        ) {
                            testScheduler.currentTime
                        }
                    }
                },
            )[WorkflowModel::class.java]
        try {
            model.foregroundChanged(true)
            model.visibilityChanged(true)
            model.select(service.summary.id, WorkflowTab.Automations)
            runCurrent()
            assertNotNull(model.state.value.catalog)
            assertNotNull(model.state.value.rules)
            assertNotNull(model.state.value.connections)
            assertNotNull(model.state.value.detail)

            // 401 on rules read evicts catalog, rules, connections, and detail snapshots, even
            // while workspace search keeps searchingCatalog active.
            model.searchVisibilityChanged(true)
            service.rulesRead = { throw ApiFailure.Http(401, null, null, null) }
            model.select(null)
            model.foregroundChanged(false)
            model.foregroundChanged(true)
            runCurrent()
            assertEquals(1, failures.size)
            assertEquals(401, (failures.single() as? ApiFailure.Http)?.status)
            assertNull(model.state.value.catalog)
            assertNull(model.state.value.rules)
            assertNull(model.state.value.connections)
            assertNull(model.state.value.detail)

            val heldCatalog = CompletableDeferred<List<WorkflowSummary>>()
            val heldRules = CompletableDeferred<List<WorkspaceWorkflowAutomationsItem>>()
            val heldConnections = CompletableDeferred<Set<String>>()
            val heldDetail = CompletableDeferred<WorkflowDetail>()
            service.catalogRead = { heldCatalog.await() }
            service.rulesRead = { heldRules.await() }
            service.connectionsRead = { heldConnections.await() }
            service.detailRead = { heldDetail.await() }
            model.visibilityChanged(false)
            isAuthorized = true
            model.visibilityChanged(true)
            runCurrent()
            assertNull(model.state.value.catalog)
            assertNotNull(model.state.value.catalogStartedAt)
            assertNull(model.state.value.rules)
            assertNull(model.state.value.connections)
            model.select(service.summary.id, WorkflowTab.Automations)
            runCurrent()
            assertNull(model.state.value.detail)

            // 401 during an active catalog read clears catalogStartedAt and cancels concurrent
            // pre-401 sibling reads even when onFailure flips authorized to false.
            heldCatalog.completeExceptionally(ApiFailure.Http(401, null, null, null))
            runCurrent()
            assertNull(model.state.value.catalogStartedAt)
            assertNull(model.state.value.detailReadStart)
            assertEquals(2, failures.size)

            // Re-authorizing while visible does not allow cancelled pre-401 in-flight sibling
            // reads to publish stale results.
            isAuthorized = true
            heldRules.complete(
                listOf(
                    WorkspaceWorkflowAutomationsItem(workflow = service.summary, automation = rule),
                ),
            )
            runCurrent()
            assertNull(model.state.value.rules)

            val reloadedCatalog = CompletableDeferred<List<WorkflowSummary>>()
            service.catalogRead = { reloadedCatalog.await() }
            model.searchVisibilityChanged(false)
            model.visibilityChanged(false)
            model.visibilityChanged(true)
            runCurrent()
            reloadedCatalog.complete(listOf(service.summary))
            heldConnections.complete(setOf("gmail"))
            heldDetail.complete(service.detail)
            model.select(null)
            runCurrent()
            model.select(service.summary.id, WorkflowTab.Automations)
            runCurrent()
            assertNotNull(model.state.value.catalog)
            assertNotNull(model.state.value.detail)

            // An in-flight instruction save failing with Unauthenticated on the open detail
            // clears writing and editing so recovery reads are never deadlocked.
            val heldSave = CompletableDeferred<WorkflowDetail>()
            service.updateInstructions = { _, _ -> heldSave.await() }
            val opened = checkNotNull(model.state.value.detail).editableInstructions()
            val edited = opened.copy(value = opened.value.copy(instruction = "Updated"))
            model.edit(edited)
            model.save(edited)
            runCurrent()
            assertTrue(model.state.value.writing)
            assertNotNull(model.state.value.editing)
            heldSave.completeExceptionally(ApiFailure.Unauthenticated())
            runCurrent()
            assertEquals(3, failures.size)
            assertTrue(failures.last() is ApiFailure.Unauthenticated)
            assertFalse(model.state.value.writing)
            assertNull(model.state.value.editing)
            assertNull(model.state.value.detail)

            val nextCatalog = CompletableDeferred<List<WorkflowSummary>>()
            val nextDetail = CompletableDeferred<WorkflowDetail>()
            service.catalogRead = { nextCatalog.await() }
            service.detailRead = { nextDetail.await() }
            model.visibilityChanged(false)
            isAuthorized = true
            model.visibilityChanged(true)
            runCurrent()
            assertNull(model.state.value.catalog)
            assertNotNull(model.state.value.catalogStartedAt)
            model.select(service.summary.id, WorkflowTab.Automations)
            runCurrent()
            assertNull(model.state.value.detail)
            assertNotNull(model.state.value.detailReadStart)
            nextCatalog.complete(listOf(service.summary))
            nextDetail.complete(service.detail)
            runCurrent()
            assertNotNull(model.state.value.catalog)
            assertNotNull(model.state.value.detail)

            // An in-flight toggle failing with 401 after deselecting the workflow also clears
            // writing and Submitting toggles and evicts cached snapshots.
            val heldToggle = CompletableDeferred<WorkflowAutomation>()
            service.toggle = { _, _ -> heldToggle.await() }
            model.toggle(rule)
            runCurrent()
            assertTrue(model.state.value.writing)
            model.select(null)
            heldToggle.completeExceptionally(ApiFailure.Http(401, null, null, null))
            runCurrent()
            assertEquals(4, failures.size)
            assertFalse(model.state.value.writing)
            assertTrue(model.state.value.toggles.isEmpty())
            assertNull(model.state.value.catalog)
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun siblingRead401CancelsInFlightWriteAndImmediate401ClearsReadMarks() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val service = Service()
        val heldSave = CompletableDeferred<WorkflowDetail>()
        val rule = service.weeklyRule()
        service.detail = service.detail.copy(automations = listOf(rule))
        service.rulesRead = {
            listOf(WorkspaceWorkflowAutomationsItem(workflow = service.summary, automation = rule))
        }
        service.connectionsRead = { setOf("gmail") }
        val store = ViewModelStore()
        var isAuthorized = true
        val failures = mutableListOf<Exception>()
        val model =
            ViewModelProvider(
                store,
                viewModelFactory {
                    initializer {
                        WorkflowModel(
                            service,
                            { isAuthorized },
                            {
                                isAuthorized = false
                                failures += it
                            },
                        ) {
                            testScheduler.currentTime
                        }
                    }
                },
            )[WorkflowModel::class.java]
        try {
            model.foregroundChanged(true)
            model.visibilityChanged(true)
            model.select(service.summary.id, WorkflowTab.Automations)
            runCurrent()
            assertNotNull(model.state.value.detail)

            // Start a background connections refresh that remains in flight when the user saves.
            val heldConnections = CompletableDeferred<Set<String>>()
            service.connectionsRead = { heldConnections.await() }
            model.foregroundChanged(false)
            model.foregroundChanged(true)
            runCurrent()

            service.updateInstructions = { _, _ ->
                withContext(NonCancellable) { heldSave.await() }
            }
            val opened = checkNotNull(model.state.value.detail).editableInstructions()
            val edited = opened.copy(value = opened.value.copy(instruction = "Pending edit"))
            model.edit(edited)
            model.save(edited)
            runCurrent()
            assertTrue(model.state.value.writing)
            assertNotNull(model.state.value.editing)

            // A 401 from the concurrent in-flight connections refresh cancels writeJob, clears
            // writing/editing immediately, and prevents the cancelled save from republishing.
            heldConnections.completeExceptionally(ApiFailure.Http(401, null, null, null))
            runCurrent()
            assertFalse(isAuthorized)
            assertEquals(1, failures.size)
            assertFalse(model.state.value.writing)
            assertNull(model.state.value.editing)
            assertNull(model.state.value.detail)
            assertNull(model.state.value.catalog)

            isAuthorized = true
            service.connectionsRead = { setOf("gmail") }
            model.foregroundChanged(false)
            model.foregroundChanged(true)
            runCurrent()
            val replacementSave = CompletableDeferred<WorkflowDetail>()
            service.updateInstructions = { _, _ -> replacementSave.await() }
            model.edit(edited)
            model.save(edited)
            runCurrent()
            assertTrue(model.state.value.writing)
            heldSave.complete(service.detail.copy(displayName = "Stale post-401 save"))
            runCurrent()
            assertEquals(service.detail.displayName, model.state.value.detail?.displayName)
            assertTrue(model.state.value.writing)
            replacementSave.complete(service.detail.copy(displayName = "New save"))
            runCurrent()
            assertEquals("New save", model.state.value.detail?.displayName)
            assertFalse(model.state.value.writing)
        } finally {
            store.clear()
            heldSave.complete(service.detail)
            runCurrent()
            Dispatchers.resetMain()
        }

        // Synchronous 401 on an immediate Main dispatcher (like Dispatchers.Main.immediate) clears
        // catalogStartedAt and reloads cleanly once authorization returns.
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val immediateService = Service()
        immediateService.catalogRead = { throw ApiFailure.Http(401, null, null, null) }
        val immediateStore = ViewModelStore()
        var immediateAuthorized = true
        val immediateModel =
            ViewModelProvider(
                immediateStore,
                viewModelFactory {
                    initializer {
                        WorkflowModel(
                            immediateService,
                            { immediateAuthorized },
                            { immediateAuthorized = false },
                        ) {
                            testScheduler.currentTime
                        }
                    }
                },
            )[WorkflowModel::class.java]
        try {
            immediateModel.foregroundChanged(true)
            immediateModel.visibilityChanged(true)
            assertFalse(immediateAuthorized)
            assertNull(immediateModel.state.value.catalog)
            assertNull(immediateModel.state.value.catalogStartedAt)

            immediateService.catalogRead = { listOf(immediateService.summary) }
            immediateModel.visibilityChanged(false)
            immediateAuthorized = true
            immediateModel.visibilityChanged(true)
            assertEquals(listOf(immediateService.summary), immediateModel.state.value.catalog)
        } finally {
            immediateStore.clear()
            Dispatchers.resetMain()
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
            service.detailRead = { id ->
                if (id == secondDetail.id) secondDetail else service.detail
            }

            model.visibilityChanged(true)
            model.select(service.summary.id)
            runCurrent()
            assertEquals("Release review", model.state.value.detail?.displayName)

            // Switch to another workflow while an instructions save is in flight; when the save
            // confirms, its receipt updates catalog and detail cache without clobbering the
            // currently selected second workflow.
            val heldSave = CompletableDeferred<WorkflowDetail>()
            service.updateInstructions = { _, _ -> heldSave.await() }
            val edit =
                checkNotNull(model.state.value.detail).editableInstructions().let {
                    it.copy(value = it.value.copy(title = "Renamed release review"))
                }
            model.edit(edit)
            model.save(edit)
            runCurrent()
            assertTrue(model.state.value.writing)

            model.select(secondSummary.id)
            runCurrent()
            val confirmedFirst =
                service.detail.copy(
                    displayName = "Renamed release review",
                    instruction = edit.value.instruction,
                )
            service.detail = confirmedFirst
            heldSave.complete(confirmedFirst)
            runCurrent()

            assertEquals(secondSummary.id, model.state.value.detail?.id)
            assertEquals(
                "Renamed release review",
                model.state.value.catalog?.first { it.id == service.summary.id }?.displayName,
            )
            model.select(service.summary.id)
            assertEquals("Renamed release review", model.state.value.detail?.displayName)
            runCurrent()

            // If an in-flight save fails after leaving the workflow, re-entering performs a cold
            // read rather than displaying the pre-save cached snapshot.
            val failingSave = CompletableDeferred<WorkflowDetail>()
            service.updateInstructions = { _, _ -> failingSave.await() }
            val nextEdit =
                checkNotNull(model.state.value.detail).editableInstructions().let {
                    it.copy(value = it.value.copy(instruction = "Uncertain edit"))
                }
            model.edit(nextEdit)
            model.save(nextEdit)
            runCurrent()
            model.select(null)
            failingSave.completeExceptionally(ApiFailure.Network(IOException("lost response")))
            runCurrent()

            val heldReload = CompletableDeferred<WorkflowDetail>()
            service.detailRead = { heldReload.await() }
            model.select(service.summary.id)
            runCurrent()
            assertNull(model.state.value.detail)
            assertNotNull(model.state.value.detailReadStart)
            heldReload.complete(confirmedFirst)
            runCurrent()
            assertEquals("Renamed release review", model.state.value.detail?.displayName)
        }
}
