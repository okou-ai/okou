package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.*
import ai.okou.android.api.generated.workflows.CreateSkillImportSessionRequestProvider as Provider
import ai.okou.android.api.httpError
import java.time.Instant
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

internal fun importSession(id: String, now: Instant = Instant.now()) =
    SkillImportSession(
        id,
        "https://example.org/upload",
        "temporary-$id",
        now.plusSeconds(60).toString(),
        SkillImportSessionLimits(7, 111, 22, 4444, 55555, 666666),
    )

internal class WorkflowImportTest : WorkflowModelTestFixture() {
    private fun WorkflowTestScope.watch(imports: WorkflowImports, id: String) =
        scope.backgroundScope.launch { imports.observe(id) }.also { runCurrent() }

    @Test
    fun cancellingOrClosingDuringSessionCreationCannotWriteTheClipboard() = workflowTest {
        showDirectory()
        val imports = model.imports
        val pending = CompletableDeferred<SkillImportSession>()
        var requests = 0
        service.startImport = {
            requests++
            withContext(NonCancellable) { pending.await() }
        }
        imports.open()
        val first = scope.launch { imports.copy { throw AssertionError("cancelled copy") } }
        runCurrent()
        assertTrue(checkNotNull(imports.progress.value).copying)
        imports.copy { throw AssertionError("duplicate copy") }
        assertEquals(1, requests)
        first.cancel()
        pending.complete(importSession("cancelled"))
        first.join()
        assertTrue(first.isCancelled)
        assertEquals(ImportProgress(), imports.progress.value)

        val late = CompletableDeferred<SkillImportSession>()
        service.startImport = { late.await() }
        val second = scope.launch { imports.copy { throw AssertionError("dismissed copy") } }
        runCurrent()
        imports.close()
        imports.open()
        late.complete(importSession("dismissed"))
        second.join()
        assertEquals(ImportProgress(), imports.progress.value)
    }

    @Test
    fun oldResultsCannotReplaceANewSessionOrRefreshAnotherWorkspace() =
        workflowTestWithAuth { auth ->
            showDirectory()
            val imports = model.imports
            service.startImport = { importSession(it.provider.name) }
            imports.open()
            imports.copy {}
            val late = CompletableDeferred<List<WorkflowSummary>>()
            service.results = { late.await() }
            val stale = watch(imports, Provider.CLAUDECODE.name)
            val reads = service.catalogReads
            imports.open(Provider.CODEX)
            imports.copy {}
            completeAndRun(late, summaryList)
            stale.cancelAndJoin()
            assertEquals(Provider.CODEX.name, imports.progress.value?.sessionId)
            assertTrue(checkNotNull(imports.progress.value).imported.isEmpty())
            val other = CompletableDeferred<List<WorkflowSummary>>()
            service.results = { other.await() }
            val pending = watch(imports, Provider.CODEX.name)
            auth.authorized = false
            completeAndRun(other, summaryList)
            pending.cancelAndJoin()
            assertTrue(checkNotNull(imports.progress.value).imported.isEmpty())
            assertEquals(reads, service.catalogReads)
            showDirectory(false)
            assertNull(imports.progress.value)
        }

    @Test
    fun importSignalDuringBackoffIsCoveredByTheRetry() = workflowTest {
        showDirectory()
        val imports = model.imports
        service.startImport = { importSession("live") }
        imports.open()
        imports.copy {}
        var reads = 0
        service.results = {
            if (++reads == 1) throw httpError(429, retryAfter = 8)
            summaryList
        }
        val watching = watch(imports, "live")
        act { model.realtimeChanged(skillImport = true) }
        advance(7_999)
        assertEquals(1, reads)
        advance(1)
        assertEquals(2, reads)
        assertEquals(setOf(workflowId), imports.progress.value?.imported?.keys)
        watching.cancelAndJoin()
    }

    @Test
    fun confirmedImportsRefreshCommandsEvenDuringAnOlderCatalogRead() = workflowTest {
        val pending = service.holdCatalog()
        showDirectory()
        val imports = model.imports
        service.startImport = { importSession("new") }
        imports.open()
        imports.copy {}
        service.results = { summaryList }
        service.catalogRead = { summaryList }
        val watching = watch(imports, "new")
        pending.complete(emptyList())
        runCurrent()
        assertEquals(catalogList, ui.catalog)
        assertEquals(catalogList.map { it.command }, commands)
        service.results = { throw httpError(403) }
        watching.cancelAndJoin()
        watch(imports, "new")
        assertNull(imports.progress.value)
        assertNull(ui.catalog)
    }
}
