package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.*
import ai.okou.android.api.httpError
import ai.okou.android.state.WorkflowTab
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

internal class WorkflowCommandDirectoryTest : WorkflowModelTestFixture() {
    private fun WorkflowTestScope.reopenWithPendingCommands():
        CompletableDeferred<List<ComposerWorkflow>> {
        openWorkflow()
        showDirectory(false)
        val response = CompletableDeferred<List<ComposerWorkflow>>()
        service.commandRead = { response.await() }
        refreshCommands()
        val _ = service.holdCatalog()
        val _ = service.holdDetail()
        showDirectory()
        return response
    }

    @Test
    fun aLostSaveResponseUsesTheLabelsConfirmedDuringTheWrite() {
        for (alsoEditingBody in listOf(false, true)) workflowTest {
            val response = reopenWithPendingCommands()
            val save = service.holdSave()
            val edit = editableInstructions()
            val rename = edit.copy(value = edit.value.copy(title = "Current"))
            editAndSave(if (alsoEditingBody) rename.withInstruction("Mine") else rename)
            val latest = service.detail.copy(displayName = "Current", description = "Purpose")
            completeAndRun(response, listOf(latest.toCommand()))
            assertTrue(ui.writing)
            failAndRun(save, networkError())

            val draft = instructionDraft()
            assertEquals(latest.editableInstructions().value, draft.original)
            assertEquals("Purpose", draft.value.purpose)
            assertEquals(alsoEditingBody, draft.canSave)
            if (alsoEditingBody) {
                assertEquals("Mine", draft.value.instruction)
                assertEquals(draft, ui.issue?.rejectedDraft)
            } else {
                assertNull(ui.issue)
                saveAndRun(draft)
                assertEquals(1, service.workflowUpdates.size)
            }
        }
    }

    @Test
    fun renamingACommandRejectsTheOldTapAndPreservesUnsavedInstructions() = workflowTest {
        openWorkflow()
        val original = catalogList.single().command
        val draft = editableInstructions().withInstruction("Keep my draft")
        model.edit(draft)
        val renamed = original.copy(name = "review-today")
        service.commandRead = { listOf(renamed) }
        refreshCommands()
        assertNull(model.useTarget(original))
        assertEquals(WorkflowUseTarget(original.id, renamed.name), model.useTarget(renamed))
        assertEquals(draft, ui.editor)
    }

    private fun WorkflowTestScope.sharedSummary() =
        service.summary.copy(
            id = "shared",
            displayName = "Team review",
            visibility = WorkflowSummaryVisibility.PUBLIC,
            canManage = false,
            canPublish = false,
        )

    private fun WorkflowTestScope.sharedDetail(): WorkflowDetail {
        val shared = sharedSummary()
        return service.detail.copy(
            id = shared.id,
            displayName = shared.displayName,
            visibility = WorkflowDetailVisibility.PUBLIC,
            canManage = false,
            canPublish = false,
            automations = emptyList(),
        )
    }

    @Test
    fun aSharedDetailConfirmsANewPrivateCommandWhileAnAcceptedSendWaitsForItsId() {
        for (fromCatalog in listOf(false, true)) workflowTest {
            val mine = catalogList.single().command
            val shared = sharedSummary().copy(description = "Team instructions")
            val catalog = service.holdCatalog()
            val commandsRead = CompletableDeferred<List<ComposerWorkflow>>()
            service.commandRead = { commandsRead.await() }
            if (fromCatalog) showDirectory()
            recordCommandUse(mine.name)

            service.detail =
                sharedDetail()
                    .copy(
                        description = shared.description,
                        shadowedBy = WorkflowDetailShadowedBy(mine.id, mine.name, mine.displayName),
                    )
            if (fromCatalog) selectAndRun(shared.id) else openWorkflow(shared.id)
            if (fromCatalog) completeAndRun(catalog, listOf(shared))
            else completeAndRun(commandsRead, listOf(shared.toCatalogItem().command))

            assertEquals(listOf(mine), commands)
            assertEquals(listOf(listOf(mine.id)), service.usageWrites)
            assertNull(model.useTarget(shared.toCatalogItem().command))
            assertEquals(shared.description, ui.detail?.description)
            assertFalse(checkNotNull(ui.detail).canManage)
            assertEquals(if (fromCatalog) 0 else 1, service.commandReads)
        }
    }

    @Test
    fun aNewPrivateDetailShadowsTheCachedSharedWorkflowWithoutRemovingIt() = workflowTest {
        val mine = service.detail
        val shared = sharedSummary()
        service.catalogRead = { listOf(shared) }
        service.detail = sharedDetail()
        openDetail(shared.id)
        service.detail = mine
        selectAndRun(mine.id)
        assertEquals(listOf(service.summary.toCatalogItem().command), commands)
        val shadowed = checkNotNull(ui.catalog).single { it.id == shared.id }
        assertEquals(mine.id, shadowed.shadowedBy?.id)
        assertFalse(shadowed.canManage)
        val _ = service.holdDetail()
        selectAndRun(shared.id)
        assertEquals(mine.id, ui.detail?.shadowedBy?.id)
    }
}

internal class WorkflowCommandRefreshTest : WorkflowModelTestFixture() {
    @Test
    fun anEmptyListConfirmedBeforeTheSendLookupRunsAvoidsASecondRead() {
        for (fromSearch in listOf(true, false)) {
            workflowTest {
                val response = CompletableDeferred<Unit>()
                service.commandRead = {
                    response.await()
                    emptyList()
                }
                service.catalogRead = {
                    response.await()
                    emptyList()
                }
                if (fromSearch) openSearch() else model.repository.refresh()
                runCurrent()

                // Queue the list completion ahead of the lookup for an accepted send.
                val _ = response.complete(Unit)
                recordCommandUse(service.summary.name)

                assertEquals(emptyList<ComposerWorkflow>(), commands)
                assertTrue(service.usageWrites.isEmpty())
                assertEquals(if (fromSearch) 0 else 1, service.commandReads)
                assertEquals(0, service.recentReads)
            }
        }
    }

    @Test
    fun aNewerSearchCanRetireQueuedSendsWithoutAnotherLookup() {
        for (denied in listOf(true, false)) workflowTest {
            val earlier = CompletableDeferred<List<ComposerWorkflow>>()
            service.commandRead = { earlier.await() }
            refreshCommands()
            val search = service.holdCatalog()
            openSearch()
            repeat(2) { model.repository.recordUse(setOf(service.summary.name)) }
            runCurrent()
            completeAndRun(earlier, listOf(catalogList.single().command))
            if (denied) failAndRun(search, httpError(403)) else completeAndRun(search, emptyList())

            assertTrue(service.usageWrites.isEmpty())
            assertEquals(1, service.commandReads)
            assertEquals(1, service.catalogReads)
            assertEquals(0, service.recentReads)
        }
    }

    @Test
    fun aDeniedChatReadRetiresAnEarlierSaveEvenAfterLeavingThePage() = workflowTest {
        openWorkflow()
        val save = CompletableDeferred<WorkflowDetail>()
        service.updateInstructions = { _, _ -> withContext(NonCancellable) { save.await() } }
        editAndSave(editableInstructions().withInstruction("Updated"))
        assertTrue(ui.writing)
        showDirectory(false)
        service.commandRead = { throw httpError(403) }
        refreshCommands()
        assertWriteEvicted()
        completeAndRun(save, service.detail.copy(instruction = "Updated"))
        val _ = service.holdCatalog()
        val _ = service.holdDetail()
        showDirectory()
        assertColdDetail()
        assertNull(ui.catalog)
        assertNull(commands)
    }

    @Test
    fun aDeniedLookupRetiresAllSendsWaitingForTheCommand() = workflowTest {
        val pending = CompletableDeferred<List<ComposerWorkflow>>()
        service.commandRead = { pending.await() }
        val command = catalogList.single().command
        repeat(2) { model.repository.recordUse(setOf(command.name)) }
        runCurrent()
        assertEquals(1, service.commandReads)

        val replacement = command.copy(id = "replacement")
        service.commandRead = { listOf(replacement) }
        failAndRun(pending, httpError(403))
        assertEquals(1, service.commandReads)
        assertNull(commands)
        assertTrue(service.usageWrites.isEmpty())

        recordCommandUse(command.name)
        assertEquals(2, service.commandReads)
        assertEquals(listOf(replacement), commands)
        assertEquals(listOf(listOf(replacement.id)), service.usageWrites)
    }

    @Test
    fun searchConfirmsAClearedPurposeWithoutOpeningADetailOrRequestingCommands() = workflowTest {
        val previous = catalogList.single().command.copy(description = "Old purpose")
        service.commandRead = { listOf(previous) }
        refreshCommands()
        assertEquals(listOf(previous), commands)
        assertEquals(0, service.catalogReads)
        val directory = service.holdCatalog()
        openSearch()
        refreshCommands()
        completeAndRun(directory, summaryList)
        assertEquals(listOf(previous.copy(description = null)), commands)
        assertEquals(1, service.commandReads)
        assertEquals(listOf(workflowId), model.repository.state.value.snapshot?.recent)
        assertEquals(0, service.detailReads)
        assertEquals(0, service.ruleReads)
        assertEquals(0, service.connectionReads)
    }

    @Test
    fun emptyCommandsDoNotLoadRecentsOrManagementData() = workflowTest {
        service.commandRead = { emptyList() }
        refreshCommands()
        assertEquals(emptyList<ComposerWorkflow>(), commands)
        assertEquals(1, service.commandReads)
        assertEquals(0, service.recentReads)
        assertEquals(0, service.catalogReads)
        assertEquals(0, service.detailReads)
    }

    @Test
    fun aPendingChatCannotRestoreRulesAfterDetailAccessIsLost() = workflowTest {
        showDirectory()
        val pending = CompletableDeferred<List<WorkflowAutomation>>()
        service.chatRead = { pending.await() }
        showChat("one")
        service.detailRead = { throw httpError(404) }
        selectAndRun()
        assertEquals(WorkflowReadFailure.Unavailable, ui.detailFailure)

        val revoked = service.boundRule()
        val newWorkflow = checkNotNull(revoked.workflow).copy(id = "other")
        val other = revoked.copy(id = "other-rule", workflow = newWorkflow)
        completeAndRun(pending, listOf(revoked, other))
        assertEquals(listOf(other), model.chatAutomations.value.rules)
        assertNull(ui.rules?.get(workflowId))
    }

    @Test
    fun aLateCommandResponseCannotRestoreAWorkflowAfterTheDetailReturns404() = workflowTest {
        openWorkflow()
        val original = checkNotNull(commands)
        val response = CompletableDeferred<List<ComposerWorkflow>>()
        service.commandRead = { withContext(NonCancellable) { response.await() } }
        refreshCommands()
        service.detailRead = { throw httpError(404) }
        model.select(workflowId, WorkflowTab.Automations)
        runCurrent()
        assertEquals(emptyList<ComposerWorkflow>(), commands)
        completeAndRun(response, original)
        assertEquals(emptyList<ComposerWorkflow>(), commands)
        assertTrue(ui.catalog.orEmpty().isEmpty())
    }
}
