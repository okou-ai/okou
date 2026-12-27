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
        val imports = WorkflowImports(service, { true }, { throw it }, {}, { now })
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
        watch(imports, "2")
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
        imports.copy { watch(imports, "valid") }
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
    fun burstDuringAReadConvergesAndAResumeRecoversAfterFailure() = workflowTest {
        service.catalogRead = { emptyList() }
        showDirectory()
        val imports = model.imports
        service.startImport = { importSession("live") }
        val first = CompletableDeferred<List<WorkflowSummary>>()
        service.results = { first.await() }
        imports.open()
        imports.copy {}
        val watching = watch(imports, "live")
        service.results = { summaryList }
        service.catalogRead = { summaryList }
        repeat(3) { model.realtimeChanged(skillImport = true) }
        completeAndRun(first, emptyList())
        assertEquals(setOf(workflowId), imports.progress.value?.imported?.keys)
        assertEquals(catalogList, ui.catalog)
        assertEquals(2, service.catalogReads)
        service.results = { throw httpError(400) }
        model.realtimeChanged(skillImport = true)
        runCurrent()
        assertTrue(checkNotNull(imports.progress.value).resultsFailed)
        assertEquals(setOf(workflowId), imports.progress.value?.imported?.keys)
        watching.cancelAndJoin()
        service.results = { summaryList }
        watch(imports, "live")
        assertFalse(checkNotNull(imports.progress.value).resultsFailed)
        assertEquals(3, service.catalogReads)
    }

    @Test
    fun desktopUploadRefreshesTheCatalogAfterDismissalWithoutReadingTheSession() = workflowTest {
        service.catalogRead = { emptyList() }
        showDirectory()
        val imports = model.imports
        service.startImport = { importSession("desktop") }
        imports.open()
        imports.copy {}
        imports.close()
        service.results = { throw AssertionError("closed session") }
        service.catalogRead = { summaryList }
        model.realtimeChanged(skillImport = true)
        runCurrent()
        assertNull(imports.progress.value)
        assertEquals(catalogList, ui.catalog)
        assertEquals(listOf(catalogList.single().command), commands)
        assertEquals(1, service.ruleReads)
        assertEquals(1, service.connectionReads)
    }

    @Test
    fun privateImportOverridesACachedSharedCommandInAnyChat() {
        for (pickerOpen in listOf(false, true)) workflowTest {
            val imported = catalogList.single().command
            service.commandRead = { listOf(imported.copy(id = "shared")) }
            val visit = scope.launch { model.repository.showSuggestions("one") }
            try {
                runCurrent()
                if (!pickerOpen) visit.cancelAndJoin()
                service.commandRead = { listOf(imported) }
                model.realtimeChanged(skillImport = true)
                runCurrent()
                if (pickerOpen) assertEquals(listOf(imported), commands)
                else assertEquals(1, service.commandReads)
                model.repository.recordUse(setOf(imported.name))
                runCurrent()
                assertEquals(listOf(listOf(imported.id)), service.usageWrites)
                assertEquals(2, service.commandReads)
                assertEquals(0, service.catalogReads)
            } finally {
                visit.cancelAndJoin()
            }
        }
    }

    @Test
    fun leavingBeforeCatalogCatchesUpWithSessionResultsRechecksCommandIds() = workflowTest {
        val imported = catalogList.single().command
        val shared =
            service.summary.copy(
                id = "shared",
                visibility = WorkflowSummaryVisibility.PUBLIC,
                canManage = false,
                canPublish = false,
            )
        service.catalogRead = { listOf(shared) }
        showDirectory()
        val imports = model.imports
        service.startImport = { importSession("active") }
        imports.open()
        imports.copy {}
        val _ = service.holdCatalog()
        service.results = { summaryList }
        val watching = watch(imports, "active")
        assertEquals(setOf(imported.id), imports.progress.value?.imported?.keys)
        assertEquals(shared.id, commands?.single()?.id)
        watching.cancelAndJoin()
        showDirectory(false)

        service.commandRead = { listOf(imported) }
        recordCommandUse(imported.name)
        assertEquals(listOf(listOf(imported.id)), service.usageWrites)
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
