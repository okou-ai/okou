package ai.okou.android.workflows

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.WorkflowDetail
import ai.okou.android.api.generated.WorkflowSummary
import ai.okou.android.api.generated.WorkspaceWorkflowAutomationsItem
import ai.okou.android.state.WorkflowTab
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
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
}
