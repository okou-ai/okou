package ai.okou.android.workflows

import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.workflows.WorkflowAutomation
import ai.okou.android.api.generated.workflows.WorkflowDetail
import ai.okou.android.api.generated.workflows.WorkflowDetailShadowedBy
import ai.okou.android.api.generated.workflows.WorkflowDetailVisibility
import ai.okou.android.api.generated.workflows.WorkflowSummary
import ai.okou.android.api.generated.workflows.WorkflowSummaryShadowedBy
import ai.okou.android.api.generated.workflows.WorkflowSummaryVisibility
import ai.okou.android.state.WorkflowTab
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class WorkflowCommandDirectoryTest : WorkflowModelTestFixture() {
    private fun WorkflowTestScope.reopenWithPendingCommands():
        CompletableDeferred<List<ComposerWorkflow>> {
        openWorkflow()
        showDirectory(false)
        val response = CompletableDeferred<List<ComposerWorkflow>>()
        service.commandRead = { response.await() }
        model.repository.refresh()
        runCurrent()
        val _ = service.holdCatalog()
        val _ = service.holdDetail()
        showDirectory()
        return response
    }

    @Test
    fun acceptedCommandsKeepTheNewOwnerWhenAnEarlierDetailFinishesInEitherOrder() {
        for (commandsFirst in listOf(false, true)) {
            workflowTest {
                val mine = catalogList.single().command
                val shared = sharedSummary()
                service.catalogRead = { listOf(shared) }
                service.detail = sharedDetail()
                showDirectory()
                val detail = service.holdDetail()
                selectAndRun(shared.id)
                val extra = mine.copy(id = "extra", name = "deploy")
                val response = CompletableDeferred<List<ComposerWorkflow>>()
                service.commandRead = { response.await() }
                model.repository.recordUse(setOf(mine.name, extra.name))
                runCurrent()

                val current = listOf(mine, extra)
                if (commandsFirst) completeAndRun(response, current)
                completeAndRun(detail, service.detail)
                if (!commandsFirst) completeAndRun(response, current)

                assertEquals(current, commands)
                assertEquals(listOf(listOf(mine.id, extra.id)), service.usageWrites)
                assertNull(model.useTarget(shared.toCatalogItem().command))
                assertEquals(shared.id, ui.detail?.id)
                assertFalse(checkNotNull(ui.detail).canManage)
                assertEquals(1, service.commandReads)
            }
        }
    }

    @Test
    fun earlierDetailSuppliesInstructionsWithoutRollingBackNewerCommandLabels() {
        for (commandsFirst in listOf(false, true)) {
            workflowTest {
                showDirectory()
                val detail = service.holdDetail()
                selectAndRun()
                val response = CompletableDeferred<List<ComposerWorkflow>>()
                service.commandRead = { response.await() }
                model.repository.refresh()
                runCurrent()
                val latest =
                    catalogList
                        .single()
                        .command
                        .copy(displayName = "Current", description = "Updated")
                if (commandsFirst) completeAndRun(response, listOf(latest))
                completeAndRun(detail, service.detail.copy(instruction = "Body"))
                if (!commandsFirst) completeAndRun(response, listOf(latest))

                assertEquals(latest, ui.detail?.toCommand())
                assertEquals("Body", ui.detail?.instruction)
                assertEquals(latest, ui.catalog?.single()?.command)
                assertEquals(listOf(latest), commands)
            }
        }
    }

    @Test
    fun onlyTheFullCatalogCanFilterAPendingRuleList() {
        for (visible in listOf(false, true)) {
            workflowTest {
                val shared = sharedSummary()
                val other = service.summary.copy(id = "other", name = "deploy")
                val catalog = service.holdCatalog()
                val rules = service.holdRules()
                showDirectory()
                completeAndRun(catalog, if (visible) listOf(shared, other) else emptyList())

                // A same-name private command does not tell us if the team workflow still exists.
                val mine = catalogList.single().command
                service.commandRead = { listOf(mine, other.toCatalogItem().command) }
                model.repository.refresh()
                runCurrent()
                val rule = service.weeklyRule()
                completeAndRun(rules, listOf(service.automationItem(rule, shared)))

                assertEquals(if (visible) listOf(rule) else null, ui.rules?.get(shared.id))
                assertEquals(visible, ui.catalog.orEmpty().any { it.id == shared.id })
                assertEquals(1, service.catalogReads)
                assertEquals(1, service.commandReads)
            }
        }
    }

    @Test
    fun creatingTheFirstChatRuleUsesTheNameConfirmedDuringTheWrite() = workflowTest {
        service.chatRead = { emptyList() }
        showChat("one")
        showChat(null)
        openWorkflow(tab = WorkflowTab.Automations)
        val saved = CompletableDeferred<WorkflowAutomation>()
        service.createRule = { _, _ -> saved.await() }
        editAndSave(WorkflowEdit.Rule(id = null, original = RuleFields(ScheduleFields("UTC"))))
        assertTrue(ui.writing)
        selectAndRun(null)
        showDirectory(false)

        val current = catalogList.single().command.copy(displayName = "Current")
        service.commandRead = { listOf(current) }
        model.repository.refresh()
        runCurrent()
        val rule = service.weeklyRule().paused().copy(chatThreadId = "one")
        completeAndRun(saved, rule)

        service.chatRead = { throw networkError() }
        showChat("one")
        val groups = checkNotNull(model.chatAutomations.value.groups)
        assertEquals(current.displayName, groups.keys.single().displayName)
        assertEquals(rule, groups.values.single().single())
    }

    @Test
    fun earlierRuleReadsUpdateRulesWithoutRollingBackChatHeadings() {
        for (inChat in listOf(true, false)) {
            workflowTest {
                val rule = service.boundRule()
                service.chatRead = { listOf(rule) }
                showChat("one")
                showChat(null)
                val chat = CompletableDeferred<List<WorkflowAutomation>>()
                service.chatRead = { chat.await() }
                val directory = service.holdRules()
                if (inChat) showChat("one") else showDirectory()

                val latest = catalogList.single().command.copy(displayName = "Current")
                service.commandRead = { listOf(latest) }
                model.repository.refresh()
                runCurrent()
                val changed = rule.copy(enabled = !rule.enabled)
                if (inChat) {
                    completeAndRun(chat, listOf(changed))
                } else {
                    completeAndRun(
                        directory,
                        listOf(service.automationItem(changed.copy(workflow = null))),
                    )
                    showDirectory(false)
                    showChat("one")
                }

                val groups = checkNotNull(model.chatAutomations.value.groups)
                assertEquals(changed.enabled, groups.values.single().single().enabled)
                assertEquals(latest.displayName, groups.keys.single().displayName)
            }
        }
    }

    @Test
    fun aLateCommandReadUpdatesTheInstructionBaselineWithoutReplacingLocalText() {
        for (alreadyEditing in listOf(false, true)) {
            workflowTest {
                val response = reopenWithPendingCommands()

                fun editInstructions() = model.edit(editableInstructions().withInstruction("Mine"))
                if (alreadyEditing) editInstructions()
                val latest = service.detail.copy(displayName = "Current", description = "Purpose")
                service.detail = latest
                completeAndRun(response, listOf(latest.toCommand()))
                if (!alreadyEditing) editInstructions()

                val draft = instructionDraft()
                assertEquals(
                    latest.editableInstructions().value.copy(instruction = "Mine"),
                    draft.value,
                )
                saveAndRun(draft)
                val request = service.workflowUpdates.single()
                assertEquals(CanonicalOptional.Present("Mine"), request.instruction)
                assertEquals(CanonicalOptional.Absent, request.displayName)
                assertEquals(CanonicalOptional.Absent, request.description)
            }
        }
    }

    @Test
    fun aLostSaveResponseUsesTheLabelsConfirmedDuringTheWrite() {
        for (alsoEditingBody in listOf(false, true)) {
            workflowTest {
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
    }

    @Test
    fun renamingACommandRejectsTheOldTapAndPreservesUnsavedInstructions() = workflowTest {
        openWorkflow()
        val original = catalogList.single().command
        val draft = editableInstructions().withInstruction("Keep my draft")
        model.edit(draft)
        val renamed = original.copy(name = "review-today")
        service.commandRead = { listOf(renamed) }
        model.repository.refresh()
        runCurrent()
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

    private fun WorkflowTestScope.overriddenCatalog(): List<WorkflowSummary> {
        val mine = service.summary
        return listOf(
            mine,
            sharedSummary()
                .copy(
                    shadowedBy = WorkflowSummaryShadowedBy(mine.id, mine.name, mine.displayName),
                ),
        )
    }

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
    fun aPrivateRenameKeepsTheWorkflowAndItsRulesWhenTheSharedCommandReturns() {
        for (catalogFirst in listOf(true, false)) {
            for (rulesFirst in listOf(true, false)) {
                workflowTest {
                    val rule = service.weeklyRule()
                    service.setSingleRule(rule)
                    service.catalogRead = { overriddenCatalog() }
                    openWorkflow()
                    val catalog = service.holdCatalog()
                    val rules = service.holdRules()
                    selectAndRun(null)
                    val detail = service.holdDetail()
                    val shared = sharedSummary()
                    selectAndRun(shared.id)

                    // All three responses describe the same rename on another client.
                    val moved = service.summary.copy(name = "moved")
                    val rows = listOf(moved, shared)
                    val updated = listOf(service.automationItem(rule, moved))
                    model.repository.recordUse(setOf(moved.name))
                    runCurrent()
                    if (rulesFirst) completeAndRun(rules, updated)
                    if (catalogFirst) completeAndRun(catalog, rows)
                    completeAndRun(detail, sharedDetail())
                    if (!catalogFirst) completeAndRun(catalog, rows)
                    if (!rulesFirst) completeAndRun(rules, updated)

                    assertEquals(rows.map { it.toCatalogItem() }, ui.catalog)
                    assertEquals(rows.map { it.toCatalogItem().command }, commands)
                    assertEquals(listOf(rule), rulesFor())
                    assertEquals(shared.id, model.useTarget(shared.toCatalogItem().command)?.id)
                    assertEquals(listOf(listOf(moved.id)), service.usageWrites)
                    assertEquals(2, service.catalogReads)
                    assertEquals(0, service.commandReads)
                }
            }
        }
    }

    @Test
    fun commandLabelsCanResolveARenameWithoutLosingTheCachedDetailOrRules() {
        for (commandsFirst in listOf(true, false)) {
            workflowTest {
                val rule = service.weeklyRule().copy(chatThreadId = "one")
                service.setSingleRule(rule)
                service.catalogRead = { overriddenCatalog() }
                service.chatRead = { listOf(service.boundRule()) }
                showChat("one")
                openWorkflow()
                assertEquals(
                    service.summary.name,
                    model.chatAutomations.value.groups?.keys?.single()?.name,
                )
                val detail = service.holdDetail()
                val shared = sharedSummary()
                selectAndRun(shared.id)
                val response = CompletableDeferred<List<ComposerWorkflow>>()
                service.commandRead = { response.await() }
                model.repository.refresh()
                runCurrent()

                val moved = service.summary.copy(name = "moved").toCatalogItem()
                val latest = listOf(moved.command, shared.toCatalogItem().command)
                if (commandsFirst) completeAndRun(response, latest)
                completeAndRun(detail, sharedDetail())
                if (!commandsFirst) {
                    assertEquals(emptyList<WorkflowAutomation>(), model.chatAutomations.value.rules)
                    completeAndRun(response, latest)
                }

                assertEquals(latest, commands)
                assertEquals(listOf(moved, shared.toCatalogItem()), ui.catalog)
                assertEquals(listOf(rule), rulesFor())
                assertEquals(moved.name, model.chatAutomations.value.groups?.keys?.single()?.name)
                val _ = service.holdDetail()
                selectAndRun(moved.id)
                assertEquals(moved.command, ui.detail?.toCommand())
                assertEquals(listOf(rule), automations)
                assertNull(model.useTarget(service.summary.toCatalogItem().command))
                assertEquals(moved.id, model.useTarget(moved.command)?.id)
                assertEquals(1, service.catalogReads)
                assertEquals(1, service.commandReads)
            }
        }
    }

    @Test
    fun aSharedDetailConfirmsANewPrivateCommandWhileAnAcceptedSendWaitsForItsId() {
        for (fromCatalog in listOf(false, true)) {
            workflowTest {
                val mine = catalogList.single().command
                val shared = sharedSummary().copy(description = "Team instructions")
                val catalog = service.holdCatalog()
                val commandsRead = CompletableDeferred<List<ComposerWorkflow>>()
                service.commandRead = { commandsRead.await() }
                if (fromCatalog) showDirectory()
                model.repository.recordUse(setOf(mine.name))
                runCurrent()

                service.detail =
                    sharedDetail()
                        .copy(
                            description = shared.description,
                            shadowedBy =
                                WorkflowDetailShadowedBy(mine.id, mine.name, mine.displayName),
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
    }

    @Test
    fun aPrivateCommandMovingBetweenTwoSharedNamesSurvivesEitherDetailOrder() {
        for (oldFirst in listOf(false, true)) {
            workflowTest {
                val mine = service.summary.copy(description = "Personal instructions")
                val old = sharedDetail()
                val next = sharedSummary().copy(id = "next", name = "deploy")
                service.catalogRead = { listOf(mine, overriddenCatalog().last(), next) }
                service.detail = service.detail.copy(description = mine.description)
                openWorkflow()

                val moved = mine.toCatalogItem().command.copy(name = next.name)
                val hidden =
                    old.copy(
                        id = next.id,
                        name = next.name,
                        shadowedBy =
                            WorkflowDetailShadowedBy(moved.id, moved.name, moved.displayName),
                    )
                for (detail in if (oldFirst) listOf(old, hidden) else listOf(hidden, old)) {
                    service.detail = detail
                    selectAndRun(detail.id)
                }

                val _ = service.holdDetail()
                selectAndRun(moved.id)
                assertEquals(moved, ui.catalog?.single { it.id == moved.id }?.command)
                assertEquals(setOf(old.toCommand(), moved), commands?.toSet())
                assertEquals(moved.id, model.useTarget(moved)?.id)
                model.repository.recordUse(setOf(moved.name))
                runCurrent()
                assertEquals(listOf(listOf(moved.id)), service.usageWrites)
                assertEquals(0, service.commandReads)
            }
        }
    }

    @Test
    fun aRenamedSharedWorkflowKeepsItsNewNameAndRulesUnderAPrivateOverride() {
        for (commandsFirst in listOf(true, false)) {
            workflowTest {
                val mine = service.summary
                val shared = sharedSummary()
                service.catalogRead = { listOf(mine, shared.copy(name = "earlier")) }
                showDirectory()
                val detail = service.holdDetail()
                selectAndRun(shared.id)
                val response = CompletableDeferred<List<ComposerWorkflow>>()
                service.commandRead = { response.await() }
                model.repository.refresh()
                runCurrent()

                val current = listOf(mine.toCatalogItem().command)
                val rule = service.weeklyRule()
                val renamed =
                    sharedDetail()
                        .copy(
                            shadowedBy =
                                WorkflowDetailShadowedBy(mine.id, mine.name, mine.displayName),
                            automations = listOf(rule),
                        )
                if (commandsFirst) completeAndRun(response, current)
                completeAndRun(detail, renamed)
                if (!commandsFirst) completeAndRun(response, current)

                assertEquals(current, commands)
                assertNull(model.useTarget(renamed.toCommand()))
                assertEquals(overriddenCatalog().map { it.toCatalogItem() }, ui.catalog)
                assertEquals(listOf(rule), ui.rules?.get(shared.id))
            }
        }
    }

    @Test
    fun aDirectLinkCannotReuseTheDisplacedPrivateNameBeforeTheFirstListArrives() = workflowTest {
        val _ = service.holdCatalog()
        val mine = service.detail
        openWorkflow()
        assertEquals(mine.id, model.useTarget(mine.toCommand())?.id)
        service.detail = sharedDetail()
        selectAndRun(service.detail.id)
        assertEquals(service.detail.id, model.useTarget(service.detail.toCommand())?.id)

        val pending = service.holdDetail()
        selectAndRun(mine.id)
        assertNull(model.useTarget(mine.toCommand()))
        val moved = mine.copy(name = "moved")
        completeAndRun(pending, moved)
        assertEquals(mine.id, model.useTarget(moved.toCommand())?.id)
        assertNull(ui.catalog)
        assertEquals(1, service.catalogReads)
        assertEquals(0, service.commandReads)
    }

    @Test
    fun aFullRemovalClearsAConflictingRuleEvenIfTheCommandReappears() = workflowTest {
        val rule = service.weeklyRule()
        service.setSingleRule(rule)
        service.catalogRead = { overriddenCatalog() }
        showDirectory()
        val shared = sharedSummary()
        service.detail = sharedDetail()
        selectAndRun(shared.id)
        assertEquals(listOf(shared.toCatalogItem()), ui.catalog)
        assertNull(rulesFor())

        service.catalogRead = { listOf(shared) }
        openSearch()
        val moved = service.summary.copy(name = "moved").toCatalogItem().command
        service.commandRead = { listOf(moved, shared.toCatalogItem().command) }
        model.repository.refresh()
        runCurrent()
        assertEquals(listOf(moved, shared.toCatalogItem().command), commands)
        assertEquals(listOf(shared.toCatalogItem()), ui.catalog)
        assertNull(rulesFor())
    }

    @Test
    fun aSharedDetailReplacesThePrivateCommandEvenWhenTheOldCatalogArrivesLast() {
        for (catalogFirst in listOf(true, false)) {
            workflowTest {
                val mine = service.summary
                val shared = sharedSummary()
                val oldRows = overriddenCatalog()
                val directory = service.holdCatalog()
                showDirectory()
                if (catalogFirst) {
                    completeAndRun(directory, oldRows)
                    selectAndRun(mine.id)
                }
                service.detail = sharedDetail()
                selectAndRun(shared.id)
                if (!catalogFirst) completeAndRun(directory, oldRows)
                assertEquals(listOf(shared.toCatalogItem()), ui.catalog)
                assertEquals(listOf(shared.toCatalogItem().command), commands)
                model.repository.recordUse(setOf(mine.name))
                runCurrent()
                assertEquals(listOf(listOf(shared.id)), service.usageWrites)
                assertEquals(0, service.commandReads)
                val _ = service.holdDetail()
                selectAndRun(mine.id)
                assertColdDetail()
            }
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

    @Test
    fun aRenamedPrivateCommandReplacesBothItsOldNameAndTheSharedCommand() {
        for (oldName in listOf("before", "weekly")) {
            workflowTest {
                val mine = catalogList.single().command
                val shared = mine.copy(id = "shared", displayName = "Team review")
                service.commandRead = {
                    listOf(mine.copy(name = oldName), shared).sortedBy { it.name }
                }
                model.repository.refresh()
                runCurrent()
                val _ = service.holdCatalog()
                openWorkflow()
                assertEquals(listOf(mine), commands)
                showDirectory(false)
                model.repository.recordUse(setOf(mine.name))
                runCurrent()
                assertEquals(listOf(listOf(workflowId)), service.usageWrites)
                assertEquals(1, service.commandReads)
            }
        }
    }

    @Test
    fun acceptedSendsWaitForSearchEvenWhenTheComposerStartedReadingFirst() {
        for (commandsFirst in listOf(true, false)) {
            workflowTest {
                val mine = service.summary
                val earlier = CompletableDeferred<List<ComposerWorkflow>>()
                service.commandRead = { earlier.await() }
                model.repository.refresh()
                runCurrent()
                val search = service.holdCatalog()
                openSearch()
                model.repository.recordUse(setOf(mine.name))
                runCurrent()

                val previous = listOf(sharedSummary().toCatalogItem().command)
                if (commandsFirst) completeAndRun(earlier, previous)
                assertTrue(service.usageWrites.isEmpty())
                completeAndRun(search, overriddenCatalog())
                if (!commandsFirst) completeAndRun(earlier, previous)

                assertEquals(listOf(mine.toCatalogItem().command), commands)
                assertEquals(listOf(listOf(mine.id)), service.usageWrites)
                assertEquals(1, service.commandReads)
                assertEquals(1, service.catalogReads)
                assertEquals(0, service.recentReads)
            }
        }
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
                model.repository.recordUse(setOf(service.summary.name))
                runCurrent()

                assertEquals(emptyList<ComposerWorkflow>(), commands)
                assertTrue(service.usageWrites.isEmpty())
                assertEquals(if (fromSearch) 0 else 1, service.commandReads)
                assertEquals(0, service.recentReads)
            }
        }
    }

    @Test
    fun aNewerSearchCanRetireQueuedSendsWithoutAnotherLookup() {
        for (denied in listOf(true, false)) {
            workflowTest {
                val earlier = CompletableDeferred<List<ComposerWorkflow>>()
                service.commandRead = { earlier.await() }
                model.repository.refresh()
                runCurrent()
                val search = service.holdCatalog()
                openSearch()
                repeat(2) { model.repository.recordUse(setOf(service.summary.name)) }
                runCurrent()
                completeAndRun(earlier, listOf(catalogList.single().command))
                if (denied) failAndRun(search, httpError(403))
                else completeAndRun(search, emptyList())

                assertTrue(service.usageWrites.isEmpty())
                assertEquals(1, service.commandReads)
                assertEquals(1, service.catalogReads)
                assertEquals(0, service.recentReads)
            }
        }
    }

    @Test
    fun anUnrelatedDetailDoesNotDropAnAcceptedCommandWaitingForItsId() {
        for (fromCatalog in listOf(true, false)) {
            workflowTest {
                val directory = service.holdCatalog()
                val response = CompletableDeferred<List<ComposerWorkflow>>()
                service.commandRead = { response.await() }
                val other = service.summary.copy(id = "other", name = "deploy")
                if (fromCatalog) showDirectory()
                model.repository.recordUse(setOf(other.name))
                runCurrent()
                service.detail = service.detail.copy(displayName = "Updated")
                if (fromCatalog) selectAndRun() else openWorkflow()
                assertNull(commands)
                val rows = listOf(service.summary, other)
                if (fromCatalog) completeAndRun(directory, rows)
                else completeAndRun(response, rows.map { it.toCatalogItem().command })

                assertEquals("Updated", commands?.single { it.id == workflowId }?.displayName)
                assertEquals(listOf(listOf(other.id)), service.usageWrites)
                assertEquals(if (fromCatalog) 0 else 1, service.commandReads)
                assertEquals(0, service.recentReads)
            }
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
        model.repository.refresh()
        runCurrent()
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

        model.repository.recordUse(setOf(command.name))
        runCurrent()
        assertEquals(2, service.commandReads)
        assertEquals(listOf(replacement), commands)
        assertEquals(listOf(listOf(replacement.id)), service.usageWrites)
    }

    @Test
    fun acceptedCommandUsesThePendingSearchOrOneCommandReadIfSearchCloses() {
        for (closes in listOf(true, false)) {
            workflowTest {
                val directory = service.holdCatalog()
                openSearch()
                service.commandRead = { listOf(catalogList.single().command) }
                model.repository.recordUse(setOf(service.summary.name))
                runCurrent()
                assertTrue(service.usageWrites.isEmpty())
                if (closes) model.searchVisibilityChanged(false)
                else completeAndRun(directory, summaryList)
                runCurrent()
                assertEquals(listOf(listOf(workflowId)), service.usageWrites)
                assertEquals(if (closes) 1 else 0, service.commandReads)
                assertEquals(0, service.recentReads)
            }
        }
    }

    @Test
    fun searchConfirmsAClearedPurposeWithoutOpeningADetailOrRequestingCommands() = workflowTest {
        val previous = catalogList.single().command.copy(description = "Old purpose")
        service.commandRead = { listOf(previous) }
        model.repository.refresh()
        runCurrent()
        assertEquals(listOf(previous), commands)
        assertEquals(0, service.catalogReads)
        val directory = service.holdCatalog()
        openSearch()
        model.repository.refresh()
        runCurrent()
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
        model.repository.refresh()
        runCurrent()
        assertEquals(emptyList<ComposerWorkflow>(), commands)
        assertEquals(1, service.commandReads)
        assertEquals(0, service.recentReads)
        assertEquals(0, service.catalogReads)
        assertEquals(0, service.detailReads)
    }

    @Test
    fun commandRefreshKeepsCachedManagementFieldsButDoesNotRenewThem() = workflowTest {
        openWorkflow()
        showDirectory(false)
        val renamed = catalogList.single().command.copy(displayName = "New name")
        service.commandRead = { listOf(renamed) }
        model.repository.refresh()
        runCurrent()
        val directory = service.holdCatalog()
        val detail = service.holdDetail()
        showDirectory()
        assertEquals(listOf(catalogList.single().copy(command = renamed)), ui.catalog)
        assertEquals(renamed.displayName, ui.detail?.displayName)
        completeAndRun(directory, summaryList)
        completeAndRun(detail, service.detail)
        showDirectory(false)
        advance(10 * 60 * 1000L + 1)
        model.repository.refresh()
        runCurrent()
        val _ = service.holdCatalog()
        val _ = service.holdDetail()
        showDirectory()
        assertNull(ui.catalog)
        assertNull(ui.detail)
        assertEquals(listOf(renamed), commands)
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
        val other =
            revoked.copy(
                id = "other-rule",
                workflow = checkNotNull(revoked.workflow).copy(id = "other"),
            )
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
        model.repository.refresh()
        runCurrent()
        service.detailRead = { throw httpError(404) }
        model.select(workflowId, WorkflowTab.Automations)
        runCurrent()
        assertEquals(emptyList<ComposerWorkflow>(), commands)
        completeAndRun(response, original)
        assertEquals(emptyList<ComposerWorkflow>(), commands)
        assertTrue(ui.catalog.orEmpty().isEmpty())
    }
}
