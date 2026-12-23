package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.CreateSkillImportSessionRequestProvider as Provider
import ai.okou.android.api.generated.workflows.SkillImportSession
import ai.okou.android.api.generated.workflows.SkillImportSessionLimits
import ai.okou.android.api.generated.workflows.WorkflowSummary
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    @Test
    fun selectionStaysLocalAndCopyReusesOnlyTheCurrentProviderAndVisit() = workflowTest {
        showDirectory()
        val imports = model.imports
        val created = mutableListOf<Provider>()
        service.startImport = { request ->
            created += request.provider
            importSession(created.size.toString())
        }
        imports.open()
        imports.open(Provider.CODEX)
        assertTrue(created.isEmpty())
        repeat(2) {
            imports.copy { text ->
                assertTrue(text.contains("~/.codex/skills/"))
                assertTrue(text.contains("\$CODEX_HOME/skills/"))
                assertTrue(text.contains("temporary-1"))
                assertTrue(text.contains("https://example.org/upload"))
                assertTrue(text.contains("At most 111 UTF-8 bytes"))
            }
        }
        assertEquals(listOf(Provider.CODEX), created)
        assertFalse(imports.progress.value.toString().contains("temporary-1"))
        imports.open(Provider.CLAUDECODE)
        assertFalse(checkNotNull(imports.progress.value).copied)
        imports.copy { text ->
            assertTrue(text.contains("~/.claude/skills/"))
            assertTrue(text.contains("temporary-2"))
        }
        imports.close()
        assertNull(imports.progress.value)
        imports.open()
        assertEquals(ImportProgress(), imports.progress.value)
        imports.copy { assertTrue(it.contains("temporary-3")) }
        assertEquals(listOf(Provider.CODEX, Provider.CLAUDECODE, Provider.CLAUDECODE), created)
    }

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
    fun expiryAndFailedRenewalKeepResultsUntilNewInstructionsAreCopied() = workflowTest {
        var now = Instant.parse("2026-11-21T10:00:00Z")
        val imports = WorkflowImports(service, emptyFlow(), { true }, { throw it }, {}, { now })
        var created = 0
        service.startImport = { importSession((++created).toString(), now) }
        imports.open()
        imports.copy { error("clipboard denied") }
        assertTrue(checkNotNull(imports.progress.value).copyFailed)
        assertNull(imports.progress.value?.sessionId)
        imports.copy { assertTrue(it.contains("temporary-2")) }
        val expiry = scope.launch { imports.expire() }
        runCurrent()
        now = now.plusSeconds(60)
        advance(60_000)
        expiry.join()
        assertTrue(checkNotNull(imports.progress.value).expired)
        service.results = { id ->
            assertEquals("2", id)
            listOf(service.summary)
        }
        imports.observe("2")
        imports.copy { error("clipboard denied") }
        assertEquals("2", imports.progress.value?.sessionId)
        assertEquals(service.summary.displayName, imports.progress.value?.imported?.get(workflowId))
        imports.copy { assertTrue(it.contains("temporary-4")) }
        val renewed = checkNotNull(imports.progress.value)
        assertEquals("4", renewed.sessionId)
        assertFalse(renewed.expired || renewed.copyFailed)
        assertTrue(renewed.imported.isEmpty())
    }

    @Test
    fun expiredResponseCannotBeCopiedAndARecopyDoesNotUndoConcurrentResults() = workflowTest {
        showDirectory()
        val imports = model.imports
        imports.open()
        service.startImport = { importSession("stale", Instant.EPOCH) }
        imports.copy { throw AssertionError("expired credential") }
        assertTrue(checkNotNull(imports.progress.value).copyFailed)
        service.startImport = { importSession("valid") }
        imports.copy {}
        service.results = { summaryList }
        imports.copy { imports.observe("valid") }
        assertFalse(checkNotNull(imports.progress.value).copying)
        assertEquals(setOf(workflowId), imports.progress.value?.imported?.keys)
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
            val stale = scope.launch { imports.observe(Provider.CLAUDECODE.name) }
            runCurrent()
            val reads = service.catalogReads
            imports.open(Provider.CODEX)
            imports.copy {}
            late.complete(summaryList)
            stale.join()
            assertEquals(Provider.CODEX.name, imports.progress.value?.sessionId)
            assertTrue(checkNotNull(imports.progress.value).imported.isEmpty())
            val other = CompletableDeferred<List<WorkflowSummary>>()
            service.results = { other.await() }
            val pending = scope.launch { imports.observe(Provider.CODEX.name) }
            runCurrent()
            auth.authorized = false
            other.complete(summaryList)
            pending.join()
            assertTrue(checkNotNull(imports.progress.value).imported.isEmpty())
            assertEquals(reads, service.catalogReads)
            showDirectory(false)
            assertNull(imports.progress.value)
        }

    @Test
    fun burstDuringAReadConvergesAndAResumeRecoversAfterFailure() = workflowTest {
        val changes = MutableSharedFlow<Unit>()
        var refreshes = 0
        val imports = WorkflowImports(service, changes, { true }, { throw it }, { refreshes++ })
        service.startImport = { importSession("live") }
        val first = CompletableDeferred<List<WorkflowSummary>>()
        service.results = { first.await() }
        imports.open()
        imports.copy {}
        val watching = scope.launch { imports.observe("live") }
        try {
            runCurrent()
            service.results = { summaryList }
            repeat(3) { changes.emit(Unit) }
            first.complete(emptyList())
            runCurrent()
            assertEquals(setOf(workflowId), imports.progress.value?.imported?.keys)
            assertEquals(1, refreshes)
            service.results = { throw httpError(400) }
            changes.emit(Unit)
            runCurrent()
            assertTrue(checkNotNull(imports.progress.value).resultsFailed)
            assertEquals(setOf(workflowId), imports.progress.value?.imported?.keys)
        } finally {
            watching.cancelAndJoin()
        }
        service.results = { summaryList }
        val resumed = scope.launch { imports.observe("live") }
        try {
            runCurrent()
            assertFalse(checkNotNull(imports.progress.value).resultsFailed)
            assertEquals(1, refreshes)
        } finally {
            resumed.cancelAndJoin()
        }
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
        imports.observe("new")
        pending.complete(emptyList())
        runCurrent()
        assertEquals(catalogList, ui.catalog)
        assertEquals(catalogList.map { it.command }, commands)
        service.results = { throw httpError(403) }
        imports.observe("new")
        assertNull(imports.progress.value)
        assertNull(ui.catalog)
    }
}
