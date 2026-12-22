@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.workflows

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.workflows.ChatWorkflow
import ai.okou.android.api.generated.workflows.CreateSkillImportSessionRequest
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequest
import ai.okou.android.api.generated.workflows.SkillImportSession
import ai.okou.android.api.generated.workflows.UpdateWorkflowAccessRequest
import ai.okou.android.api.generated.workflows.UpdateWorkflowAccessRequestOrganizationRole
import ai.okou.android.api.generated.workflows.UpdateWorkflowAccessRequestVisibility
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequest
import ai.okou.android.api.generated.workflows.UpdateWorkflowRequest
import ai.okou.android.api.generated.workflows.WorkflowAccess
import ai.okou.android.api.generated.workflows.WorkflowAccessOrganizationRole
import ai.okou.android.api.generated.workflows.WorkflowAccessVisibility
import ai.okou.android.api.generated.workflows.WorkflowAutomation
import ai.okou.android.api.generated.workflows.WorkflowAutomationRuleOrigin
import ai.okou.android.api.generated.workflows.WorkflowAutomationRuleOriginReconciliationStatus
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1Kind
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant1
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant1Type
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant2
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant2Type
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
import ai.okou.android.api.generated.workflows.WorkflowRunResponse
import ai.okou.android.api.generated.workflows.WorkflowSummary
import ai.okou.android.api.generated.workflows.WorkflowSummaryShadowedBy
import ai.okou.android.api.generated.workflows.WorkflowSummaryVisibility
import ai.okou.android.api.generated.workflows.WorkspaceWorkflowAutomations
import ai.okou.android.api.generated.workflows.WorkspaceWorkflowAutomationsItem
import ai.okou.android.monotonicTimeSource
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

private const val WORKFLOW_TEST_DATE = "2026-04-01T12:00:00.000Z"

internal abstract class WorkflowModelTestFixture {
    protected class AuthState {
        var authorized = true
        val failures = mutableListOf<Exception>()
    }

    protected fun workflowTest(
        authorized: () -> Boolean = { true },
        onSessionFailure: (Exception) -> Unit = { throw it },
        immediate: Boolean = false,
        afterClear: (Service) -> Unit = {},
        action: suspend WorkflowTestScope.() -> Unit,
    ) = runTest {
        Dispatchers.setMain(
            if (immediate) UnconfinedTestDispatcher(testScheduler)
            else StandardTestDispatcher(testScheduler),
        )
        val service = Service()
        val store = ViewModelStore()
        val model =
            ViewModelProvider(
                store,
                viewModelFactory {
                    initializer {
                        WorkflowModel(
                            WorkflowService(service),
                            authorized,
                            onSessionFailure,
                        ) {
                            testScheduler.currentTime
                        }
                    }
                },
            )[WorkflowModel::class.java]
        try {
            try {
                model.foregroundChanged(true)
                WorkflowTestScope(this, service, model).action()
            } finally {
                try {
                    store.clear()
                } finally {
                    try {
                        afterClear(service)
                    } finally {
                        if (!immediate) runCurrent()
                    }
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    protected fun workflowTestWithAuth(
        immediate: Boolean = false,
        afterClear: (Service) -> Unit = {},
        action: suspend WorkflowTestScope.(AuthState) -> Unit,
    ) {
        val auth = AuthState()
        workflowTest(
            authorized = { auth.authorized },
            onSessionFailure = {
                auth.authorized = false
                auth.failures += it
            },
            immediate = immediate,
            afterClear = afterClear,
        ) {
            action(auth)
        }
    }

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

    protected inner class WorkflowTestScope(
        val scope: TestScope,
        val service: Service,
        val model: WorkflowModel,
    ) {
        val ui
            get() = model.state.value

        val commands
            get() = model.repository.state.value.snapshot?.workflows

        val workflowId
            get() = service.summary.id

        val summaryList
            get() = listOf(service.summary)

        val catalogList
            get() = listOf(service.summary.toCatalogItem())

        val automations
            get() = ui.detail?.automations

        val currentTime
            get() = scope.testScheduler.currentTime

        fun rulesFor() = ui.rules?.get(workflowId)

        fun runCurrent() = scope.runCurrent()

        fun advanceTimeBy(ms: Long) = scope.advanceTimeBy(ms)

        fun advance(ms: Long) {
            scope.advanceTimeBy(ms)
            scope.runCurrent()
        }

        private inline fun act(block: () -> Unit) {
            block()
            runCurrent()
        }

        fun showDirectory(visible: Boolean = true) = act { model.visibilityChanged(visible) }

        fun openSearch() = act { model.searchVisibilityChanged(true) }

        fun showChat(threadId: String?) = act { model.showChatAutomations(threadId) }

        fun reforeground() = act {
            model.foregroundChanged(false)
            model.foregroundChanged(true)
        }

        fun reopen() = act {
            model.visibilityChanged(false)
            model.visibilityChanged(true)
        }

        fun reauthReopen(auth: AuthState) = act {
            model.visibilityChanged(false)
            auth.authorized = true
            model.visibilityChanged(true)
        }

        fun openWorkflow(id: String = workflowId, tab: WorkflowTab? = null) = act {
            if (tab != null) model.select(id, tab) else model.select(id)
            model.visibilityChanged(true)
        }

        fun openDetail(id: String = workflowId, tab: WorkflowTab? = null) {
            model.visibilityChanged(true)
            selectAndRun(id, tab)
        }

        fun selectAndRun(id: String? = workflowId, tab: WorkflowTab? = null) = act {
            if (tab != null) model.select(id, tab) else model.select(id)
        }

        fun editAndSave(edit: WorkflowEdit) = act {
            model.edit(edit)
            model.save(edit)
        }

        fun saveAndRun(edit: WorkflowEdit) = act { model.save(edit) }

        fun toggleAndRun(rule: WorkflowAutomation) = act { model.toggle(rule) }

        fun <T> completeAndRun(deferred: CompletableDeferred<T>, value: T) = act {
            val _ = deferred.complete(value)
        }

        fun failAndRun(deferred: CompletableDeferred<*>, error: Throwable) = act {
            val _ = deferred.completeExceptionally(error)
        }

        fun release(deferred: CompletableDeferred<Unit>) = completeAndRun(deferred, Unit)

        fun editableInstructions() = checkNotNull(ui.detail).editableInstructions()

        fun instructionDraft() = ui.editor as WorkflowEdit.Instructions

        fun assertCatalogState(
            catalog: List<WorkflowSummary>?,
            refreshing: Boolean,
            failed: Boolean = false,
        ) {
            assertEquals(catalog?.map(WorkflowSummary::toCatalogItem), ui.catalog)
            assertEquals(refreshing, ui.catalogRefreshing)
            if (failed) assertTrue(ui.catalogFailure is WorkflowReadFailure.Failed)
            else assertNull(ui.catalogFailure)
        }

        fun assertSnapshots(present: Boolean) {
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

        fun assertColdDetail() {
            assertNull(ui.detail)
            assertNotNull(ui.detailReadStart)
        }

        fun assertWriteEvicted() {
            assertFalse(ui.writing)
            assertNull(ui.editing)
            assertNull(ui.detail)
        }

        fun assertDisablingToggle(id: String, phase: WorkflowTogglePhase) =
            assertEquals(WorkflowToggle(false, phase), ui.toggles[id])

        fun assertRuleSettled(rule: WorkflowAutomation) {
            assertEquals(listOf(rule), automations)
            assertTrue(ui.toggles.isEmpty())
        }

        fun openRule(
            rule: WorkflowAutomationVariant1 = service.weeklyRule(),
        ): WorkflowAutomationVariant1 {
            service.setSingleRule(rule)
            showDirectory()
            selectAndRun(workflowId, WorkflowTab.Automations)
            return rule
        }
    }

    internal class Service : WorkflowOperations {
        var deleteRule: suspend (String) -> Unit = { error("Unexpected rule deletion") }
        var deleteFlow: suspend (String) -> Unit = { error("Unexpected workflow deletion") }
        var access: suspend (String) -> WorkflowAccess = {
            WorkflowAccess(
                WorkflowAccessVisibility.ORGANIZATION,
                WorkflowAccessOrganizationRole.VIEWER,
                detail.canManage,
                detail.canManage,
            )
        }
        var share: suspend (UpdateWorkflowAccessRequest) -> WorkflowAccess = {
            error("Unexpected sharing change")
        }

        override suspend fun deleteWorkflow(id: String) = deleteFlow(id)

        override suspend fun deleteAutomation(id: String) = deleteRule(id)

        override suspend fun workflowAccess(id: String) = access(id)

        override suspend fun updateWorkflowAccess(
            id: String,
            request: UpdateWorkflowAccessRequest,
        ) = share(request)

        var startImport: suspend (CreateSkillImportSessionRequest) -> SkillImportSession = {
            error("Unexpected import")
        }
        var results: suspend (String) -> List<WorkflowSummary> = { error("Unexpected import read") }

        override suspend fun createImport(request: CreateSkillImportSessionRequest) =
            startImport(request)

        override suspend fun importedSkills(sessionId: String) = results(sessionId)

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
            testWorkflowDetail(
                id = summary.id,
                name = summary.name,
                displayName = summary.displayName,
                ownerUserId = summary.ownerUserId,
                createdAt = WORKFLOW_TEST_DATE,
                canPublish = true,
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

        fun intervalRule(seconds: Long) =
            weeklyRule()
                .copy(
                    schedule =
                        WorkflowAutomationVariant1ScheduleVariant2(
                            WorkflowAutomationVariant1ScheduleVariant2Type.LOOP,
                            seconds,
                        ),
                )

        fun gmailRule(match: WorkflowAutomationVariant3EventConfigMatch?) =
            WorkflowAutomationVariant3(
                id = "gmail-created",
                ownerUserId = summary.ownerUserId,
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
                        match = match,
                    ),
            )

        fun boundRule() =
            weeklyRule()
                .copy(
                    chatThreadId = "one",
                    workflow =
                        ChatWorkflow(
                            summary.id,
                            summary.name,
                            summary.displayName,
                            summary.description,
                        ),
                )

        fun automationItem(rule: WorkflowAutomation, workflow: WorkflowSummary = summary) =
            WorkspaceWorkflowAutomationsItem(workflow, rule)

        fun setSingleRule(rule: WorkflowAutomation, connections: Set<String>? = null) {
            detail = detail.copy(automations = listOf(rule))
            rulesRead = { listOf(automationItem(rule)) }
            if (connections != null) connectionsRead = { connections }
        }

        fun holdSave() =
            CompletableDeferred<WorkflowDetail>().also { deferred ->
                updateInstructions = { _, _ -> deferred.await() }
            }

        var commandRead: suspend () -> List<ComposerWorkflow> = { error("Unexpected command read") }

        var commandReads = 0
            private set

        var recentReads = 0
            private set

        override suspend fun composerWorkflows(): List<ComposerWorkflow> {
            commandReads++
            return commandRead()
        }

        override suspend fun recentComposerWorkflows(): List<String> {
            recentReads++
            return listOf(summary.id)
        }

        val usageWrites = mutableListOf<List<String>>()

        override suspend fun recordComposerWorkflowUse(ids: List<String>): List<String> {
            usageWrites.add(ids)
            return ids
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

        fun holdRules() =
            CompletableDeferred<WorkspaceWorkflowAutomations>().also { deferred ->
                rulesRead = { deferred.await() }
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

        var chatRead: suspend (String) -> List<WorkflowAutomation> = { error("unused") }
        var manualRun: suspend (String) -> WorkflowRunResponse = { error("unused") }

        override suspend fun chatAutomations(threadId: String) = chatRead(threadId)

        override suspend fun runAutomation(id: String) = manualRun(id)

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
            fun CanonicalOptional<String?>.applyTo(previous: String?) =
                when (this) {
                    CanonicalOptional.Absent -> previous
                    is CanonicalOptional.Present -> value
                }
            detail =
                detail.copy(
                    displayName = request.displayName.applyTo(detail.displayName),
                    description = request.description.applyTo(detail.description),
                    instruction = request.instruction.applyTo(detail.instruction),
                )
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

private fun <T> gated(gate: CompletableDeferred<Unit>, value: () -> T): suspend () -> T = {
    gate.await()
    value()
}

private fun WorkflowEdit.Instructions.withInstruction(text: String) =
    copy(value = value.copy(instruction = text))

internal class WorkflowRuleStateTest : WorkflowModelTestFixture() {
    @Test
    fun pausingARuleKeepsASiblingAddedInChat() = workflowTest {
        pauseAfterChatRefresh(before = null, after = service.boundRule().copy(id = "sibling"))
    }

    @Test
    fun pausingARuleDoesNotRestoreASiblingRemovedFromChat() = workflowTest {
        pauseAfterChatRefresh(before = service.boundRule().copy(id = "sibling"), after = null)
    }

    @Test
    fun pausingARuleDoesNotReenableASiblingPausedInChat() = workflowTest {
        val sibling = service.boundRule().copy(id = "sibling")
        pauseAfterChatRefresh(before = sibling, after = sibling.paused())
    }

    private fun WorkflowTestScope.pauseAfterChatRefresh(
        before: WorkflowAutomationVariant1?,
        after: WorkflowAutomationVariant1?,
    ) {
        val active = service.boundRule()
        val previous = listOfNotNull(active, before).map { it.copy(workflow = null) }
        service.detail = service.detail.copy(automations = previous)
        service.rulesRead = { previous.map { service.automationItem(it) } }
        openWorkflow(tab = WorkflowTab.Automations)
        showDirectory(false)

        val latest = listOfNotNull(active, after)
        service.chatRead = { latest }
        model.showChatAutomations("one")
        runCurrent()
        model.showChatAutomations(null)

        // View rule can open a cached detail before either management read finishes.
        val _ = service.holdDetail()
        val _ = service.holdRules()
        openWorkflow(tab = WorkflowTab.Automations)
        assertEquals(latest, automations)
        assertEquals(latest, rulesFor())
        val paused = active.paused().copy(workflow = null)
        service.toggle = { _, _ -> paused }
        toggleAndRun(active)
        val expected = listOfNotNull(paused, after)
        assertEquals(expected, automations)
        assertEquals(expected, rulesFor())
        showDirectory(false)

        service.chatRead = { throw networkError() }
        model.showChatAutomations("one")
        assertEquals(expected, model.chatAutomations.value.rules)
        advance(6_001)
        assertTrue(model.chatAutomations.value.failure is WorkflowReadFailure.Failed)
        assertEquals(expected, model.chatAutomations.value.rules)
    }

    @Test
    fun returningWhileAPauseIsPendingCannotOverwriteItsReceipt() = workflowTest {
        val active = service.boundRule()
        var server = active
        service.chatRead = { listOf(server) }
        model.showChatAutomations("one")
        runCurrent()
        model.showChatAutomations(null)
        val rule = openRule(active.copy(workflow = null))
        val receipt = CompletableDeferred<WorkflowAutomation>()
        service.toggle = { _, _ -> receipt.await() }
        toggleAndRun(rule)
        showDirectory(false)

        val response = CompletableDeferred<Unit>()
        service.chatRead = {
            val snapshot = listOf(server)
            response.await()
            snapshot
        }
        model.showChatAutomations("one")
        runCurrent()
        server = active.paused()
        completeAndRun(receipt, rule.paused())
        assertFalse(checkNotNull(model.chatAutomations.value.rules).single().enabled)
        release(response)
        assertFalse(checkNotNull(model.chatAutomations.value.rules).single().enabled)
        assertEquals(listOf(rule.id to false), service.toggleRequests)
    }

    @Test
    fun oneReceiptCannotMoveUnconfirmedSiblingsIntoAnEmptyChat() = workflowTest {
        val active = service.weeklyRule().copy(chatThreadId = "one")
        val previous = listOf(active, active.copy(id = "sibling"))
        service.detail = service.detail.copy(automations = previous)
        service.rulesRead = { previous.map { service.automationItem(it) } }
        openWorkflow(tab = WorkflowTab.Automations)
        showDirectory(false)
        service.chatRead = { emptyList() }
        model.showChatAutomations("one")
        runCurrent()
        model.showChatAutomations("two")
        runCurrent()
        model.showChatAutomations(null)

        // The old chat was emptied. Only the edited rule has a confirmed new destination.
        val _ = service.holdDetail()
        val _ = service.holdRules()
        openWorkflow(tab = WorkflowTab.Automations)
        val moved = active.paused().copy(chatThreadId = "two")
        service.toggle = { _, _ -> moved }
        toggleAndRun(active)
        showDirectory(false)
        model.showChatAutomations("one")
        assertEquals(emptyList<WorkflowAutomation>(), model.chatAutomations.value.rules)
        model.showChatAutomations("two")
        assertEquals(listOf(moved), model.chatAutomations.value.rules)
    }

    @Test
    fun movingDeliveryWhilePausingDoesNotLeaveSiblingsInTheOldChat() = workflowTest {
        pauseAfterDeliveryChange("two")
    }

    @Test
    fun losingDeliveryWhilePausingDetachesTheWholeGroup() = workflowTest {
        pauseAfterDeliveryChange(null)
    }

    @Test
    fun missingRuleOnPauseRemovesOnlyThatRuleWhenRefreshFails() = workflowTest {
        val rules = openBoundRules()
        service.toggle = { _, _ -> throw httpError(404) }
        service.detailRead = { throw networkError() }
        toggleAndRun(rules.first())
        advance(6_001)

        val remaining = listOf(rules.last())
        assertEquals(remaining, automations)
        assertEquals(remaining, rulesFor())
        showDirectory(false)
        service.chatRead = { throw networkError() }
        model.showChatAutomations("one")
        advance(6_001)
        assertEquals(remaining, model.chatAutomations.value.rules)
    }

    @Test
    fun backgroundingDuringAPauseDoesNotDiscardAMissingRuleResponse() = workflowTest {
        val rules = openBoundRules()
        val receipt = CompletableDeferred<WorkflowAutomation>()
        service.toggle = { _, _ -> receipt.await() }
        toggleAndRun(rules.first())
        model.foregroundChanged(false)
        val _ = receipt.completeExceptionally(httpError(404))
        runCurrent()

        val _ = service.holdDetail()
        val _ = service.holdRules()
        model.foregroundChanged(true)
        runCurrent()
        showDirectory(false)
        service.chatRead = { throw networkError() }
        model.showChatAutomations("one")
        advance(6_001)
        assertEquals(listOf(rules.last()), model.chatAutomations.value.rules)
        assertEquals(listOf(rules.first().id to false), service.toggleRequests)
    }

    @Test
    fun missingRuleOnSaveRetiresItsEditorBeforeRefresh() = workflowTest {
        val rules = openBoundRules()
        val edit = checkNotNull(rules.first().editableRule("UTC"))
        service.updateRule = { _, _ -> throw httpError(404) }
        val _ = service.holdDetail()
        editAndSave(edit.withSchedule(edit.value.schedule.copy(time = "09:30")))

        assertNull(ui.editor)
        assertEquals(listOf(rules.last()), automations)
        assertEquals(automations, rulesFor())
    }

    @Test
    fun missingWorkflowOnCreateClearsItsCachedGroup() = workflowTest {
        openBoundRules()
        service.createRule = { _, _ -> throw httpError(404) }
        service.detailRead = { throw networkError() }
        editAndSave(WorkflowEdit.Rule(id = null, original = RuleFields(ScheduleFields("UTC"))))

        assertEquals(1, service.createAttempts)
        assertEquals(WorkflowReadFailure.Unavailable, ui.detailFailure)
        assertNull(ui.detail)
        assertNull(rulesFor())
        assertTrue(checkNotNull(ui.catalog).isEmpty())
        showDirectory(false)
        service.chatRead = { throw networkError() }
        model.showChatAutomations("one")
        advance(6_001)
        assertEquals(emptyList<WorkflowAutomation>(), model.chatAutomations.value.rules)
    }

    private fun WorkflowTestScope.openBoundRules(): List<WorkflowAutomationVariant1> {
        val target = service.boundRule()
        val sibling = target.copy(id = "sibling")
        val rules = listOf(target, sibling)
        service.chatRead = { if (it == "one") rules else emptyList() }
        model.showChatAutomations("one")
        runCurrent()
        model.showChatAutomations("two")
        runCurrent()
        model.showChatAutomations(null)

        val previous = rules.map { it.copy(workflow = null) }
        service.detail = service.detail.copy(automations = previous)
        service.rulesRead = { previous.map { service.automationItem(it) } }
        openWorkflow(tab = WorkflowTab.Automations)
        return previous
    }

    private fun WorkflowTestScope.pauseAfterDeliveryChange(destination: String?) {
        val previous = openBoundRules()
        val paused = previous.first().paused().copy(chatThreadId = destination)
        service.toggle = { _, _ -> paused }
        toggleAndRun(previous.first())
        val expected = listOf(paused, previous.last())
        assertEquals(expected, automations)
        assertEquals(expected, rulesFor())
        showDirectory(false)

        service.chatRead = { throw networkError() }
        model.showChatAutomations("one")
        advance(6_001)
        assertEquals(emptyList<WorkflowAutomation>(), model.chatAutomations.value.rules)
        model.showChatAutomations("two")
        assertEquals(
            listOfNotNull(paused.takeIf { destination == "two" }),
            model.chatAutomations.value.rules,
        )
    }

    @Test
    fun aPendingDirectoryKeepsNewerRulesBeyondTheDetailCacheCapacity() = workflowTest {
        val workflows = List(9) { service.summary.copy(id = "workflow-$it", name = "workflow-$it") }
        val directory = service.holdRules()
        service.catalogRead = { workflows }
        service.detailRead = { id ->
            val rule = service.weeklyRule().copy(id = "rule-$id")
            service.detail.copy(id = id, name = id, automations = listOf(rule))
        }
        showDirectory()
        for (workflow in workflows) selectAndRun(workflow.id)
        completeAndRun(directory, emptyList())

        for (workflow in workflows) {
            assertEquals("rule-${workflow.id}", ui.rules?.get(workflow.id)?.single()?.id)
        }
    }

    private fun WorkflowTestScope.leaveChatDuringRun(
        target: WorkflowAutomationVariant1,
        sibling: WorkflowAutomationVariant1? = null,
    ): CompletableDeferred<WorkflowRunResponse> {
        val receipt = CompletableDeferred<WorkflowRunResponse>()
        service.chatRead = { listOfNotNull(target, sibling) }
        service.manualRun = { receipt.await() }
        model.showChatAutomations("one")
        runCurrent()
        model.runChatAutomation("one", target.id)
        runCurrent()
        model.showChatAutomations(null)
        return receipt
    }

    @Test
    fun runDeliveredToTheOpenChatSupersedesItsEarlierRead() = workflowTest {
        val target = service.boundRule()
        val receipt = leaveChatDuringRun(target)
        val earlier = CompletableDeferred<List<WorkflowAutomation>>()
        service.chatRead = { earlier.await() }
        model.showChatAutomations("two")
        runCurrent()

        val moved = target.copy(chatThreadId = "two")
        service.chatRead = { listOf(moved) }
        completeAndRun(receipt, WorkflowRunResponse("two", null))
        completeAndRun(earlier, emptyList())

        assertEquals(listOf(moved), model.chatAutomations.value.rules)
        assertNull(model.chatAutomations.value.outcome)
    }

    @Test
    fun lateDetailAndDirectoryCannotRestoreAMissingRunTarget() = workflowTest {
        val target = service.boundRule()
        val sibling = target.copy(id = "remaining")
        val previous = listOf(target, sibling).map { it.copy(workflow = null) }
        val receipt = leaveChatDuringRun(target, sibling)
        val detail = service.holdDetail()
        val directory = service.holdRules()
        openWorkflow(tab = WorkflowTab.Automations)

        val remaining = listOf(sibling.copy(workflow = null))
        service.detailRead = { service.detail.copy(automations = remaining) }
        val refreshed = service.holdRules()
        val _ = receipt.completeExceptionally(httpError(404))
        runCurrent()
        completeAndRun(detail, service.detail.copy(automations = previous))
        assertEquals(remaining, automations)
        completeAndRun(directory, previous.map { service.automationItem(it) })
        completeAndRun(refreshed, remaining.map { service.automationItem(it) })
        assertEquals(remaining, rulesFor())

        showDirectory(false)
        service.chatRead = { throw networkError() }
        model.showChatAutomations("one")
        advance(6_001)
        assertEquals(remaining, model.chatAutomations.value.rules)
    }

    @Test
    fun lateDirectoryCannotRestoreTheOldDeliveryAfterARunMoved() = workflowTest {
        val target = service.boundRule()
        val receipt = leaveChatDuringRun(target)
        val directory = service.holdRules()
        showDirectory()

        val previous = target.copy(workflow = null)
        val moved = previous.copy(chatThreadId = "two")
        service.rulesRead = { listOf(service.automationItem(moved)) }
        completeAndRun(receipt, WorkflowRunResponse("two", null))
        completeAndRun(directory, listOf(service.automationItem(previous)))

        assertEquals(listOf(moved), rulesFor())
        showDirectory(false)
        service.chatRead = { throw networkError() }
        model.showChatAutomations("one")
        advance(6_001)
        assertEquals(emptyList<WorkflowAutomation>(), model.chatAutomations.value.rules)
    }

    @Test
    fun pauseDoesNotRenewAFullDetailOrChatRead() = workflowTest {
        val active = service.boundRule()
        service.chatRead = { listOf(active) }
        model.showChatAutomations("one")
        runCurrent()
        model.showChatAutomations(null)
        val rule = openRule(active.copy(workflow = null))
        advance(590_000)
        service.toggle = { _, _ -> rule.paused() }
        toggleAndRun(rule)
        assertEquals(listOf(rule.paused()), automations)
        showDirectory(false)

        advance(10_001)
        model.showChatAutomations("one")
        assertNull(model.chatAutomations.value.rules)
        model.showChatAutomations(null)
        val _ = service.holdDetail()
        openWorkflow(tab = WorkflowTab.Automations)
        assertNull(ui.detail)
    }
}

internal class ChatAutomationsModelTest : WorkflowModelTestFixture() {
    @Test
    fun confirmedPauseSurvivesAFailedRefreshWhenReturningFromManagement() = workflowTest {
        val rule = service.boundRule()
        service.chatRead = { listOf(rule) }
        model.showChatAutomations("one")
        runCurrent()
        model.showChatAutomations(null)
        val active = openRule(rule.copy(workflow = null))
        service.toggle = { _, _ -> active.paused() }
        toggleAndRun(active)
        showDirectory(false)
        service.chatRead = { throw networkError() }
        model.showChatAutomations("one")
        assertFalse(checkNotNull(model.chatAutomations.value.rules).single().enabled)
        advance(6_001)
        assertFalse(checkNotNull(model.chatAutomations.value.rules).single().enabled)
    }

    private fun Service.systemRule() =
        boundRule().let { rule ->
            rule.copy(
                id = "system-rule",
                workflow = checkNotNull(rule.workflow).copy(id = "system"),
                official =
                    WorkflowAutomationRuleOrigin(
                        "managed",
                        "0".repeat(64),
                        WorkflowAutomationRuleOriginReconciliationStatus.CURRENT,
                        true,
                        emptyList(),
                    ),
            )
        }

    @Test
    fun confirmedCreationFillsAnEmptyChatSnapshotBeforeOfflineReentry() = workflowTest {
        service.chatRead = { emptyList() }
        model.showChatAutomations("one")
        runCurrent()
        assertEquals(emptyList<WorkflowAutomation>(), model.chatAutomations.value.rules)
        model.showChatAutomations(null)

        val added = service.weeklyRule().paused().copy(chatThreadId = "one")
        service.createRule = { _, _ -> added }
        openWorkflow(tab = WorkflowTab.Automations)
        editAndSave(WorkflowEdit.Rule(id = null, original = RuleFields(ScheduleFields("UTC"))))
        assertEquals(added.id, ui.savedRuleId)
        showDirectory(false)

        service.chatRead = { throw networkError() }
        model.showChatAutomations("one")
        assertEquals(listOf(added), model.chatAutomations.value.rules)
        advance(6_001)
        assertEquals(listOf(added), model.chatAutomations.value.rules)
        assertEquals(workflowId, model.chatAutomations.value.groups?.keys?.single()?.id)
    }

    @Test
    fun lateDirectoryResultCannotRestoreAGroupRevokedByTheFirstCatalogRead() = workflowTest {
        val rule = service.boundRule()
        service.chatRead = { listOf(rule) }
        model.showChatAutomations("one")
        runCurrent()
        model.showChatAutomations(null)

        val catalog = service.holdCatalog()
        val directory = service.holdRules()
        showDirectory()
        completeAndRun(catalog, emptyList())
        completeAndRun(directory, listOf(service.automationItem(rule.copy(workflow = null))))
        showDirectory(false)

        model.showChatAutomations("one")
        assertEquals(emptyList<WorkflowAutomation>(), model.chatAutomations.value.rules)
    }

    @Test
    fun catalogRenameReachesCachedChatsAndOverridesOlderDirectoryNames() = workflowTest {
        val rule = service.boundRule()
        service.chatRead = { listOf(rule) }
        model.showChatAutomations("one")
        runCurrent()
        model.showChatAutomations(null)

        val catalog = service.holdCatalog()
        val directory = service.holdRules()
        showDirectory()
        val renamed = service.summary.copy(displayName = "Weekly release")
        completeAndRun(catalog, listOf(renamed))
        completeAndRun(directory, listOf(service.automationItem(rule.copy(workflow = null))))
        showDirectory(false)

        service.chatRead = { throw networkError() }
        model.showChatAutomations("one")
        advance(6_001)
        val groups = checkNotNull(model.chatAutomations.value.groups)
        assertEquals(renamed.displayName, groups.keys.single().displayName)
        assertEquals(rule.id, groups.values.single().single().id)
    }

    @Test
    fun lateDirectoryCannotAddAnInvisibleWorkflowToAPreviouslyEmptyChat() = workflowTest {
        service.chatRead = { emptyList() }
        model.showChatAutomations("one")
        runCurrent()
        model.showChatAutomations(null)

        val catalog = service.holdCatalog()
        val directory = service.holdRules()
        showDirectory()
        completeAndRun(catalog, emptyList())
        val hidden = service.weeklyRule().copy(chatThreadId = "one")
        completeAndRun(directory, listOf(service.automationItem(hidden)))
        showDirectory(false)

        model.showChatAutomations("one")
        assertEquals(emptyList<WorkflowAutomation>(), model.chatAutomations.value.rules)
    }

    @Test
    fun laterCatalogUpdatesChatHeadingsAndDropsRevokedDirectoryRules() = workflowTest {
        service.chatRead = { emptyList() }
        model.showChatAutomations("one")
        runCurrent()
        model.showChatAutomations(null)

        val catalog = service.holdCatalog()
        val rule = service.weeklyRule().copy(chatThreadId = "one")
        val removed = service.summary.copy(id = "removed")
        service.rulesRead = {
            listOf(
                service.automationItem(rule),
                service.automationItem(rule.copy(id = "old"), removed),
            )
        }
        showDirectory()
        val renamed = service.summary.copy(displayName = "Renamed on another device")
        completeAndRun(catalog, listOf(renamed))
        assertEquals(mapOf(workflowId to listOf(rule)), ui.rules)
        showDirectory(false)

        model.showChatAutomations("one")
        val groups = checkNotNull(model.chatAutomations.value.groups)
        assertEquals(renamed.displayName, groups.keys.single().displayName)
        assertEquals(listOf(rule), groups.values.single())
    }

    @Test
    fun catalogDuringFirstChatReadFiltersHiddenOwnersAndKeepsSystemRules() = workflowTest {
        val stale = CompletableDeferred<List<WorkflowAutomation>>()
        service.chatRead = { stale.await() }
        model.showChatAutomations("one")
        runCurrent()
        service.catalogRead = { emptyList() }
        openSearch()

        val system = service.systemRule()
        completeAndRun(stale, listOf(service.boundRule(), system))
        assertEquals(listOf(system), model.chatAutomations.value.rules)
    }

    @Test
    fun directoryRefreshReconcilesCachedChatRulesWithoutRenewingTheirAge() = workflowTest {
        val active = service.boundRule()
        val deleted = active.copy(id = "deleted")
        val other = service.summary.copy(id = "other")
        val moved =
            active.copy(id = "moved", workflow = checkNotNull(active.workflow).copy(id = other.id))
        val system = service.systemRule()
        val initial = listOf(active, deleted, moved, system)
        service.chatRead = { if (it == "one") initial else emptyList() }
        model.showChatAutomations("one")
        runCurrent()
        assertEquals(initial, model.chatAutomations.value.rules)
        model.showChatAutomations("two")
        runCurrent()
        model.showChatAutomations(null)
        advance(300_000)
        val paused = active.paused().copy(workflow = null)
        val deliveredToTwo = moved.copy(workflow = null, chatThreadId = "two")
        service.catalogRead = { listOf(service.summary, other) }
        service.rulesRead = {
            listOf(
                service.automationItem(paused),
                service.automationItem(deliveredToTwo, other),
            )
        }
        showDirectory()
        showDirectory(false)
        service.chatRead = { throw networkError() }
        model.showChatAutomations("one")
        assertEquals(listOf(paused, system), model.chatAutomations.value.rules)
        advance(6_001)
        assertEquals(listOf(paused, system), model.chatAutomations.value.rules)
        model.showChatAutomations("two")
        assertEquals(listOf(deliveredToTwo), model.chatAutomations.value.rules)
        assertEquals(other.id, model.chatAutomations.value.groups?.keys?.single()?.id)
        model.showChatAutomations(null)
        advance(294_000)
        model.showChatAutomations("one")
        assertNull(model.chatAutomations.value.rules)
    }

    @Test
    fun firstCatalogReadRemovesRevokedChatGroupsDespiteAnOlderRefresh() = workflowTest {
        val system = service.systemRule()
        val initial = listOf(service.boundRule(), system)
        service.chatRead = { initial }
        showChat("one")
        val stale = CompletableDeferred<List<WorkflowAutomation>>()
        service.chatRead = { stale.await() }
        model.invalidateChatAutomations("one")
        runCurrent()
        service.chatRead = { throw networkError() }
        service.catalogRead = { emptyList() }
        openSearch()
        assertEquals(listOf(system), model.chatAutomations.value.rules)
        val _ = stale.complete(initial)
        advance(6_001)
        assertEquals(listOf(system), model.chatAutomations.value.rules)
        model.showChatAutomations(null)
        model.showChatAutomations("one")
        assertEquals(listOf(system), model.chatAutomations.value.rules)
    }

    @Test
    fun runDeliveredElsewhereRemovesItsWorkflowEvenAfterLeavingTheChat() = workflowTest {
        val rule = service.boundRule()
        val system = service.systemRule()
        val receipt = CompletableDeferred<WorkflowRunResponse>()
        service.chatRead = { listOf(rule, rule.copy(id = "sibling"), system) }
        service.manualRun = { receipt.await() }
        showChat("one")
        model.runChatAutomation("one", rule.id)
        runCurrent()
        model.showChatAutomations(null)
        completeAndRun(receipt, WorkflowRunResponse("two", null))
        service.chatRead = { throw networkError() }
        model.showChatAutomations("one")
        assertEquals(listOf(system), model.chatAutomations.value.rules)
    }

    @Test
    fun lostChatAccessClearsRulesAndOfficialRulesCannotRun() = workflowTest {
        val rule = service.systemRule()
        var submitted = false
        service.chatRead = { listOf(rule) }
        service.manualRun = {
            submitted = true
            WorkflowRunResponse("one", null)
        }
        showChat("one")
        model.runChatAutomation("one", rule.id)
        runCurrent()
        assertFalse(submitted)
        model.forgetChatAutomations("one")
        assertNull(model.chatAutomations.value.rules)
        model.showChatAutomations(null)
        model.showChatAutomations("one")
        assertNull(model.chatAutomations.value.rules)
    }

    @Test
    fun snapshotsAreChatScopedAndExpireOnReentry() = workflowTest {
        val rule = service.boundRule()
        var reads = 0
        service.chatRead = { id ->
            reads++
            if (id == "one") listOf(rule) else emptyList()
        }
        runCurrent()
        assertEquals(0, reads)
        model.showChatAutomations("one")
        showChat("one")
        assertEquals(1, reads)
        val state = model.chatAutomations
        assertEquals(listOf(rule), state.value.rules)
        model.showChatAutomations("two")
        assertNull(state.value.rules)
        runCurrent()
        assertEquals(emptyList<WorkflowAutomation>(), state.value.rules)
        model.showChatAutomations("one")
        assertEquals(listOf(rule), state.value.rules)
        runCurrent()
        assertEquals(3, reads)
        advance(600_001)
        assertEquals(listOf(rule), state.value.rules)
        model.showChatAutomations(null)
        model.showChatAutomations("one")
        assertNull(state.value.rules)
        runCurrent()
        assertEquals(4, reads)
    }

    @Test
    fun refreshRetainsConfirmedRulesUntilAccessIsLost() = workflowTest {
        val rule = service.boundRule()
        service.chatRead = { listOf(rule) }
        showChat("one")
        val state = model.chatAutomations
        service.chatRead = { throw networkError() }
        model.invalidateChatAutomations("one")
        advance(6_001)
        assertTrue(state.value.failure is WorkflowReadFailure.Failed)
        assertEquals(listOf(rule), state.value.rules)
        service.chatRead = { throw httpError(404) }
        model.invalidateChatAutomations("one")
        runCurrent()
        assertEquals(WorkflowReadFailure.Unavailable, state.value.failure)
        assertNull(state.value.rules)
        model.showChatAutomations(null)
        model.showChatAutomations("one")
        assertNull(state.value.rules)
    }

    @Test
    fun pausedRuleQueuesOnceAcrossVisitsAndDoesNotChangeSchedule() = workflowTest {
        val rule = service.boundRule().paused()
        val receipt = CompletableDeferred<WorkflowRunResponse>()
        val submitted = mutableListOf<String>()
        service.chatRead = { listOf(rule) }
        service.manualRun = {
            submitted.add(it)
            receipt.await()
        }
        showChat("one")
        model.runChatAutomation("other", rule.id)
        model.runChatAutomation("one", "unknown")
        model.runChatAutomation("one", rule.id)
        model.runChatAutomation("one", rule.id)
        model.showChatAutomations(null)
        showChat("one")
        model.runChatAutomation("one", rule.id)
        assertEquals(setOf(rule.id), model.chatAutomations.value.pending)
        assertTrue(receipt.complete(WorkflowRunResponse("one", null)))
        runCurrent()
        assertEquals(listOf(rule.id), submitted)
        val result = model.chatAutomations.value
        assertEquals(ChatRunOutcome.Queued, result.outcome?.value)
        assertTrue(result.pending.isEmpty())
        assertEquals(listOf(rule), result.rules)
    }

    @Test
    fun rejectedRunsKeepReadableRulesAndFailuresTakePriorityOverQueueReceipts() = workflowTest {
        val first = service.boundRule()
        val second = first.copy(id = "second")
        val third = first.copy(id = "third")
        val rules = listOf(first, second, third)
        service.chatRead = { rules }
        service.manualRun = {
            when (it) {
                first.id -> throw httpError(403)
                second.id -> WorkflowRunResponse("one", null)
                else -> throw httpError(409)
            }
        }
        showChat("one")
        val state = model.chatAutomations
        service.chatRead = { throw networkError() }
        rules.forEach { model.runChatAutomation("one", it.id) }
        runCurrent()
        assertTrue(state.value.pending.isEmpty())
        assertEquals(rules, state.value.rules)
        val denied = checkNotNull(state.value.outcome)
        assertEquals(ChatRunOutcome.Rejected, denied.value)
        model.clearChatRunOutcome(denied)
        val conflict = checkNotNull(state.value.outcome)
        assertEquals(ChatRunOutcome.Rejected, conflict.value)
        model.clearChatRunOutcome(conflict)
        assertEquals(ChatRunOutcome.Queued, state.value.outcome?.value)
        advance(6_001)
        assertTrue(state.value.failure is WorkflowReadFailure.Failed)
        assertEquals(rules, state.value.rules)
        model.showChatAutomations(null)
        model.showChatAutomations("one")
        assertNull(state.value.outcome)
        assertEquals(rules, state.value.rules)
    }

    @Test
    fun missingRunTargetRemovesOnlyThatRuleFromThePageAndCache() = workflowTest {
        val missing = service.boundRule()
        val remaining = missing.copy(id = "remaining")
        service.chatRead = { listOf(missing, remaining) }
        service.manualRun = { throw httpError(404) }
        showChat("one")
        service.chatRead = { throw networkError() }
        model.runChatAutomation("one", missing.id)
        advance(6_001)
        val state = model.chatAutomations
        assertEquals(listOf(remaining), state.value.rules)
        model.showChatAutomations(null)
        model.showChatAutomations("one")
        assertEquals(listOf(remaining), state.value.rules)
    }

    @Test
    fun lostRunResponseIsNeverResubmittedAndConflictsAreRejected() = workflowTest {
        val rule = service.boundRule()
        var attempts = 0
        service.chatRead = { listOf(rule) }
        service.manualRun = {
            if (++attempts == 1) throw networkError("Lost response")
            throw httpError(409)
        }
        showChat("one")
        model.runChatAutomation("one", rule.id)
        advance(10_000)
        assertEquals(1, attempts)
        val first = checkNotNull(model.chatAutomations.value.outcome)
        assertEquals(ChatRunOutcome.Unconfirmed, first.value)
        model.runChatAutomation("one", rule.id)
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(first, model.chatAutomations.value.outcome)
        model.clearChatRunOutcome(first)
        assertEquals(ChatRunOutcome.Rejected, model.chatAutomations.value.outcome?.value)
    }
}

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
                val shared =
                    service.summary.copy(
                        id = "shared",
                        displayName = "Team review",
                        visibility = WorkflowSummaryVisibility.PUBLIC,
                        canManage = false,
                    )
                service.catalogRead = { listOf(shared) }
                service.detail =
                    service.detail.copy(
                        id = shared.id,
                        displayName = shared.displayName,
                        visibility = WorkflowDetailVisibility.PUBLIC,
                        canManage = false,
                    )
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
                val shared =
                    service.summary.copy(
                        id = "shared",
                        displayName = "Team review",
                        visibility = WorkflowSummaryVisibility.PUBLIC,
                        canManage = false,
                    )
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
    fun aNewCommandKeepsKnownRowsAndSurvivesDetailRefreshWhenTheCatalogFails() = workflowTest {
        openWorkflow()
        showDirectory(false)
        val latest = service.detail.copy(displayName = "Renamed")
        val added = latest.toCommand().copy(id = "added", name = "other")
        val confirmed = listOf(latest.toCommand(), added)
        service.commandRead = { confirmed }
        model.repository.refresh()
        runCurrent()

        service.catalogRead = { throw networkError() }
        val detail = service.holdDetail()
        showDirectory()
        val expected = listOf(service.summary.copy(displayName = latest.displayName))
        assertCatalogState(expected, refreshing = true)
        completeAndRun(detail, latest)
        advance(7_000)

        assertCatalogState(expected, refreshing = false, failed = true)
        assertEquals(confirmed, commands)
        assertEquals(1, service.commandReads)
    }

    @Test
    fun aSharingReceiptPreservesLabelsReceivedWhileSaving() = workflowTest {
        val response = reopenWithPendingCommands()
        val saved = CompletableDeferred<WorkflowAccess>()
        service.share = { saved.await() }
        model.share(
            workflowId,
            UpdateWorkflowAccessRequest(
                UpdateWorkflowAccessRequestVisibility.ORGANIZATION,
                UpdateWorkflowAccessRequestOrganizationRole.EDITOR,
            ),
        )
        runCurrent()
        assertTrue(ui.writing)
        val latest = service.detail.copy(displayName = "Renamed", description = "Updated")
        completeAndRun(response, listOf(latest.toCommand()))
        val access =
            WorkflowAccess(
                WorkflowAccessVisibility.ORGANIZATION,
                WorkflowAccessOrganizationRole.EDITOR,
                true,
                true,
            )
        completeAndRun(saved, access)

        assertEquals(access, ui.access)
        assertEquals(WorkflowDetailVisibility.PUBLIC, ui.detail?.visibility)
        assertEquals(latest.toCommand(), ui.detail?.toCommand())
        assertEquals(latest.toCommand(), ui.catalog?.single()?.command)
    }

    @Test
    fun aCommandRefreshUpdatesActiveAndCachedChatHeadingsWithoutReplacingRules() = workflowTest {
        val rule = service.boundRule()
        service.chatRead = { listOf(rule) }
        showChat("one")
        val renamed = catalogList.single().command.copy(displayName = "Renamed")
        service.commandRead = { listOf(renamed) }
        model.repository.refresh()
        runCurrent()

        fun assertGroup() {
            val groups = checkNotNull(model.chatAutomations.value.groups)
            assertEquals(renamed.displayName, groups.keys.single().displayName)
            assertEquals(rule.id, groups.values.single().single().id)
        }
        assertGroup()
        showChat(null)
        service.chatRead = { throw networkError() }
        showChat("one")
        advance(7_000)
        assertGroup()
        assertEquals(0, service.catalogReads)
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
                    assertEquals(draft, ui.issue?.failedDraft)
                } else {
                    assertNull(ui.issue)
                    saveAndRun(draft)
                    assertEquals(1, service.workflowUpdates.size)
                }
            }
        }
    }

    @Test
    fun aCommandRefreshCanOverrideAndRestoreAnOpenDetailWithoutChangingItsPermissions() =
        workflowTest {
            val mine = catalogList.single().command
            val shared = mine.copy(id = "shared", displayName = "Team review")
            service.catalogRead = {
                listOf(
                    service.summary.copy(
                        id = shared.id,
                        displayName = shared.displayName,
                        visibility = WorkflowSummaryVisibility.PUBLIC,
                        canManage = false,
                    ),
                )
            }
            service.detail =
                service.detail.copy(
                    id = shared.id,
                    displayName = shared.displayName,
                    visibility = WorkflowDetailVisibility.PUBLIC,
                    canManage = false,
                )
            openWorkflow(shared.id)
            val repository = model.repository
            val shown = checkNotNull(repository.state.value.commandFor(checkNotNull(ui.detail)))
            showDirectory(false)
            val response = CompletableDeferred<List<ComposerWorkflow>>()
            service.commandRead = { response.await() }
            repository.refresh()
            runCurrent()
            val _ = service.holdCatalog()
            val _ = service.holdDetail()
            showDirectory()
            assertEquals(WorkflowUseTarget(shared.id, shared.name), model.useTarget(shown))
            completeAndRun(response, listOf(mine))
            assertNull(model.useTarget(shown))
            assertNull(repository.state.value.commandFor(checkNotNull(ui.detail)))
            assertFalse(checkNotNull(ui.detail).canManage)
            showDirectory(false)
            repository.recordUse(setOf(shared.name))
            runCurrent()
            assertEquals(listOf(listOf(mine.id)), service.usageWrites)

            val restored = shared.copy(displayName = "Updated team review")
            service.commandRead = { listOf(restored) }
            repository.refresh()
            runCurrent()
            showDirectory()
            val detail = checkNotNull(ui.detail)
            assertEquals(restored, repository.state.value.commandFor(detail))
            assertEquals(WorkflowUseTarget(shared.id, shared.name), model.useTarget(restored))
            assertFalse(detail.canManage)
            assertEquals(2, service.commandReads)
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

    @Test
    fun aSharedDetailReplacesThePrivateCommandEvenWhenTheOldCatalogArrivesLast() {
        for (catalogFirst in listOf(true, false)) {
            workflowTest {
                val mine = service.summary
                val shared =
                    mine.copy(
                        id = "shared",
                        displayName = "Team review",
                        visibility = WorkflowSummaryVisibility.PUBLIC,
                        canManage = false,
                    )
                val oldRows =
                    listOf(
                        mine,
                        shared.copy(
                            shadowedBy =
                                WorkflowSummaryShadowedBy(mine.id, mine.name, mine.displayName),
                        ),
                    )
                val directory = service.holdCatalog()
                showDirectory()
                if (catalogFirst) {
                    completeAndRun(directory, oldRows)
                    selectAndRun(mine.id)
                }
                service.detail =
                    service.detail.copy(
                        id = shared.id,
                        displayName = shared.displayName,
                        visibility = WorkflowDetailVisibility.PUBLIC,
                        canManage = false,
                    )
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
        val shared =
            service.summary.copy(
                id = "shared",
                visibility = WorkflowSummaryVisibility.PUBLIC,
                canManage = false,
            )
        service.catalogRead = { listOf(shared) }
        service.detail =
            mine.copy(
                id = shared.id,
                visibility = WorkflowDetailVisibility.PUBLIC,
                canManage = false,
            )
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
    fun detailReplacesACommandOnlySnapshotWithoutInventingManagementData() = workflowTest {
        val mine = catalogList.single().command
        service.commandRead = { listOf(mine.copy(id = "old", displayName = "Before")) }
        model.repository.refresh()
        runCurrent()
        val _ = service.holdCatalog()
        openWorkflow()
        assertNull(ui.catalog)
        assertEquals(listOf(mine), commands)
        assertEquals(1, service.commandReads)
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
    fun aDetailDuringCommandRefreshKeepsOtherSuggestionsAndLoadsRecents() = workflowTest {
        val command = catalogList.single().command
        val other = command.copy(id = "other", name = "deploy")
        val response = CompletableDeferred<List<ComposerWorkflow>>()
        service.commandRead = { response.await() }
        model.repository.refresh()
        runCurrent()
        val _ = service.holdCatalog()
        openWorkflow()
        completeAndRun(response, listOf(command.copy(displayName = "Old"), other))
        assertEquals(listOf(command, other), commands)
        assertEquals(listOf(workflowId), model.repository.state.value.snapshot?.recent)
        assertEquals(1, service.commandReads)
        assertEquals(1, service.recentReads)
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
}

internal class WorkflowModelTest : WorkflowModelTestFixture() {
    @Test
    fun reopeningRevalidatesEachRangeAndOnlyShowsItsUnexpiredCache() = workflowTest {
        val rules = service.holdRules()
        val connections = service.holdConnections()

        showDirectory()
        advanceTimeBy(1_000)
        completeAndRun(rules, emptyList())
        advanceTimeBy(1_000)
        completeAndRun(connections, setOf("gmail"))
        advanceTimeBy(1_000)
        selectAndRun()

        val refresh = CompletableDeferred<Unit>()
        service.catalogRead = gated(refresh) { summaryList }
        service.rulesRead = gated(refresh) { emptyList() }
        service.connectionsRead = gated(refresh) { setOf("gmail") }
        service.detailRead = {
            refresh.await()
            service.detail
        }

        reopen()
        assertEquals(catalogList, ui.catalog)
        assertTrue(ui.rules?.isEmpty() == true)
        assertEquals(setOf("gmail"), ui.connections)
        assertEquals(service.detail, ui.detail)
        assertEquals(2, service.catalogReads)
        assertEquals(2, service.ruleReads)
        assertEquals(2, service.connectionReads)
        assertEquals(2, service.detailReads)

        advanceTimeBy(597_000)
        assertEquals(catalogList, ui.catalog)
        reopen()
        assertNull(ui.catalog)
        assertTrue(ui.rules?.isEmpty() == true)
        assertEquals(setOf("gmail"), ui.connections)
        assertEquals(service.detail, ui.detail)

        advanceTimeBy(1_000)
        reopen()
        assertNull(ui.rules)
        assertEquals(setOf("gmail"), ui.connections)
        assertEquals(service.detail, ui.detail)

        advanceTimeBy(1_000)
        reopen()
        assertNull(ui.connections)
        assertEquals(service.detail, ui.detail)

        advanceTimeBy(1_000)
        reopen()
        assertNull(ui.detail)
        release(refresh)
        assertEquals(catalogList, ui.catalog)
        assertEquals(service.detail, ui.detail)
    }

    @Test
    fun detailReadKeepsItsDispatchTimeThroughRetryAndResetsOnSelection() = workflowTest {
        val nextId = "a2222222-2222-4222-8222-222222222222"
        val finish = CompletableDeferred<Unit>()
        val attempts = mutableListOf<String>()
        service.detailRead = { id ->
            attempts += id
            if (attempts.size == 1) throw httpError(503)
            finish.await()
            service.detail.copy(id = id)
        }

        model.select(workflowId)
        model.visibilityChanged(true)
        assertNull(ui.detailReadStart)
        runCurrent()
        val first = checkNotNull(ui.detailReadStart)
        advance(3_000)
        assertEquals(listOf(workflowId, workflowId), attempts)
        assertEquals(first, ui.detailReadStart)
        assertEquals(3_000L, first.startedAt.elapsedNow().inWholeMilliseconds)

        model.select(nextId)
        assertNull(ui.detailReadStart)
        runCurrent()
        val next = checkNotNull(ui.detailReadStart)
        assertEquals(listOf(workflowId, workflowId, nextId), attempts)
        assertEquals(nextId, next.workflowId)
        assertEquals(0L, next.startedAt.elapsedNow().inWholeMilliseconds)

        release(finish)
        assertEquals(nextId, ui.detail?.id)
        assertNull(ui.detailReadStart)
    }

    @Test
    fun workspaceSearchReusesTheUnexpiredCatalogAndSharesItsRefreshWithTheDirectory() =
        workflowTest {
            showDirectory()
            model.visibilityChanged(false)
            assertCatalogState(summaryList, refreshing = false)
            val refresh = CompletableDeferred<Unit>()
            service.catalogRead = {
                refresh.await()
                throw httpError(503)
            }

            openSearch()
            assertCatalogState(summaryList, refreshing = true)
            assertEquals(2, service.catalogReads)
            assertEquals(1, service.ruleReads)
            assertEquals(1, service.connectionReads)

            showDirectory()
            assertEquals(2, service.catalogReads)
            model.visibilityChanged(false)
            release(refresh)
            assertCatalogState(summaryList, refreshing = true)

            model.searchVisibilityChanged(false)
            assertCatalogState(summaryList, refreshing = false)
            advanceTimeBy(600_000)
            val newCatalog = service.holdCatalog()
            openSearch()
            assertCatalogState(null, refreshing = true)
            completeAndRun(newCatalog, summaryList)
            assertCatalogState(summaryList, refreshing = false)
        }

    @Test
    fun switchingBackShowsCachedDetailAndReadsTheLatestWhileItIsVisible() = workflowTest {
        val first = service.detail
        val second = first.copy(id = "b2222222-2222-4222-8222-222222222222", name = "other")
        service.catalogRead = {
            listOf(service.summary, service.summary.copy(id = second.id, name = second.name))
        }
        service.detailRead = { if (it == first.id) first else second }
        openWorkflow(first.id)
        selectAndRun(second.id)
        assertEquals(second, ui.detail)

        val updated = service.holdDetail()
        model.select(first.id)
        assertEquals(first, ui.detail)
        runCurrent()
        assertEquals(3, service.detailReads)
        assertEquals(first, ui.detail)

        selectAndRun(first.id, WorkflowTab.Automations)
        assertEquals(3, service.detailReads)

        val refreshed = first.copy(displayName = "Refreshed")
        completeAndRun(updated, refreshed)
        assertEquals(refreshed, ui.detail)
    }

    @Test
    fun failedCatalogReadRecoversWhenTheAppReturnsToTheForeground() = workflowTest {
        service.catalogRead = { throw networkError() }
        showDirectory()

        assertEquals(1, service.catalogReads)
        assertCatalogState(null, refreshing = true)
        advance(6_000)
        assertEquals(3, service.catalogReads)
        assertCatalogState(null, refreshing = false, failed = true)

        val response = service.holdCatalog()
        reforeground()
        assertEquals(4, service.catalogReads)
        assertCatalogState(null, refreshing = true)

        completeAndRun(response, summaryList)
        assertCatalogState(summaryList, refreshing = false)
    }

    @Test
    fun foregroundingRefreshesTheFailedCatalogWhileOnlySearchIsOpen() = workflowTest {
        openSearch()
        assertEquals(catalogList, ui.catalog)
        model.searchVisibilityChanged(false)

        service.catalogRead = { throw networkError() }
        openSearch()
        advance(6_000)
        assertEquals(4, service.catalogReads)
        assertCatalogState(summaryList, refreshing = false, failed = true)
        val first = ui.catalogFailure as WorkflowReadFailure.Failed

        reforeground()
        advance(6_000)
        assertEquals(7, service.catalogReads)
        assertCatalogState(summaryList, refreshing = false, failed = true)
        val second = ui.catalogFailure as WorkflowReadFailure.Failed
        assertTrue(second.sequence > first.sequence)

        val refreshed = listOf(service.summary.copy(displayName = "Refreshed"))
        service.catalogRead = { refreshed }
        reforeground()
        assertEquals(8, service.catalogReads)
        assertCatalogState(refreshed, refreshing = false)
        assertEquals(0, service.ruleReads)
        assertEquals(0, service.connectionReads)

        model.searchVisibilityChanged(false)
        advanceTimeBy(600_000)
        reforeground()
        assertEquals(8, service.catalogReads)
    }

    @Test
    fun foregroundingRestartsTheFailedDetailWhileConnectionsArePending() = workflowTest {
        val _ = service.holdConnections()
        service.detailRead = {
            if (service.detailReads <= 3) throw networkError()
            service.detail
        }
        model.select(workflowId)
        model.visibilityChanged(true)
        advance(6_000)
        assertTrue(ui.detailFailure is WorkflowReadFailure.Failed)

        reforeground()
        assertEquals(service.detail, ui.detail)
        assertNull(ui.detailFailure)
        assertNull(ui.connections)
    }

    @Test
    fun cachedReadsWaitForTwoRetriesAndRetainTheEditorOnTerminalFailure() = workflowTest {
        openWorkflow()
        assertNotNull(ui.catalog)
        val editing = editableInstructions().withInstruction("Unsaved edit")
        model.edit(editing)

        val catalogAttempts = mutableListOf<Long>()
        val start = currentTime
        service.catalogRead = {
            catalogAttempts += currentTime - start
            if (catalogAttempts.size <= 3) throw networkError()
            summaryList
        }
        reforeground()

        advance(5_999)
        assertEquals(listOf(0L, 3_000L), catalogAttempts)
        assertEquals(catalogList, ui.catalog)
        assertNull(ui.catalogFailure)
        assertNull(ui.detailFailure)
        assertEquals(editing, ui.editor)
        assertEquals(2, service.detailReads)

        advance(1)
        assertTrue(ui.catalogFailure is WorkflowReadFailure.Failed)
        assertEquals(catalogList, ui.catalog)
        assertEquals(editing, ui.editor)
        advance(60_000)
        assertEquals(listOf(0L, 3_000L, 6_000L), catalogAttempts)

        reforeground()
        assertEquals(listOf(0L, 3_000L, 6_000L, 66_000L), catalogAttempts)
        assertNull(ui.catalogFailure)
        assertEquals(3, service.detailReads)
    }

    @Test
    fun leavingTheDirectoryCancelsScheduledReadRetries() = workflowTest {
        service.catalogRead = { throw httpError(503) }
        showDirectory()
        assertEquals(1, service.catalogReads)

        model.visibilityChanged(false)
        advance(6_000)
        assertEquals(1, service.catalogReads)

        service.catalogRead = { summaryList }
        showDirectory()
        assertEquals(2, service.catalogReads)
        assertEquals(catalogList, ui.catalog)
    }

    @Test
    fun olderDetailCannotReplaceNewerCatalogAndRules() = workflowTest {
        val olderDetail = service.holdDetail()
        val latestSummary = service.summary.copy(displayName = "Renamed on another device")
        val active = service.weeklyRule()
        service.catalogRead = { listOf(latestSummary) }
        service.rulesRead = { listOf(service.automationItem(active, latestSummary)) }

        openWorkflow()
        assertNull(ui.detail)
        assertEquals(listOf(latestSummary.toCatalogItem()), ui.catalog)
        assertEquals(listOf(active), rulesFor())

        completeAndRun(
            olderDetail,
            service.detail.copy(automations = listOf(active.copy(enabled = false))),
        )
        assertEquals(latestSummary.displayName, ui.detail?.displayName)
        assertEquals(listOf(latestSummary.toCatalogItem()), ui.catalog)
        assertEquals(listOf(active), automations)
        assertEquals(listOf(active), rulesFor())
    }

    @Test
    fun directoryKeepsConfirmedRulesAfterLeavingDetail() = workflowTest {
        val rules = service.holdRules()
        val active = service.weeklyRule()
        service.detail = service.detail.copy(automations = listOf(active))
        val connections = service.holdConnections()
        showDirectory()
        selectAndRun()
        assertEquals(listOf(active), automations)
        model.select(null)
        assertNull(ui.detail)

        val paused = active.copy(enabled = false)
        val trailingRules = service.holdRules()
        val trailingConnections = service.holdConnections()
        completeAndRun(rules, listOf(service.automationItem(paused)))
        assertNull(ui.connections)
        assertEquals(listOf(active), rulesFor())

        completeAndRun(connections, emptySet())
        assertEquals(emptySet<String>(), ui.connections)
        assertEquals(listOf(active), rulesFor())

        completeAndRun(trailingRules, listOf(service.automationItem(active)))
        completeAndRun(trailingConnections, emptySet())
        assertEquals(listOf(active), rulesFor())

        selectAndRun()
        assertEquals(listOf(active), automations)
        assertEquals(2, service.detailReads)
        advanceTimeBy(600_000)
        val refreshedDetail = service.holdDetail()
        service.rulesRead = { listOf(service.automationItem(paused)) }
        reforeground()
        assertEquals(listOf(paused), rulesFor())
        assertEquals(listOf(paused), automations)

        completeAndRun(refreshedDetail, service.detail.copy(automations = listOf(paused)))
        assertEquals(listOf(paused), automations)
    }

    @Test
    fun directoryKeepsConfirmedSummaryWhenOlderCatalogArrives() = workflowTest {
        showDirectory()
        assertEquals(catalogList, ui.catalog)

        val catalog = service.holdCatalog()
        advanceTimeBy(600_000)
        reforeground()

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
        selectAndRun()
        assertEquals(published.displayName, ui.detail?.displayName)
        model.select(null)
        val trailingCatalog = service.holdCatalog()
        completeAndRun(catalog, summaryList)
        assertEquals(listOf(published.toCatalogItem()), ui.catalog)
        completeAndRun(trailingCatalog, listOf(published))
        assertEquals(listOf(published.toCatalogItem()), ui.catalog)

        model.visibilityChanged(false)
        advanceTimeBy(600_000)
        service.catalogRead = { summaryList }
        showDirectory()
        assertEquals(catalogList, ui.catalog)
    }

    @Test
    fun lateCatalogLeavesUnavailableWorkflowRemoved() = workflowTest {
        val other = service.summary.copy(id = "b2222222-2222-4222-8222-222222222222")
        val previous = listOf(service.summary, other)
        service.catalogRead = { previous }
        showDirectory()
        assertEquals(previous.map(WorkflowSummary::toCatalogItem), ui.catalog)

        val catalog = service.holdCatalog()
        advanceTimeBy(600_000)
        reforeground()

        service.detailRead = { throw httpError(404) }
        selectAndRun()
        assertEquals(WorkflowReadFailure.Unavailable, ui.detailFailure)
        assertEquals(listOf(other.toCatalogItem()), ui.catalog)
        model.select(null)

        val trailingCatalog = service.holdCatalog()
        completeAndRun(catalog, previous)
        assertEquals(listOf(other.toCatalogItem()), ui.catalog)
        completeAndRun(trailingCatalog, listOf(other))
        assertEquals(listOf(other.toCatalogItem()), ui.catalog)
    }

    @Test
    fun aRefreshedCatalogRemovesAStillFreshDetailThatIsNoLongerVisible() = workflowTest {
        showDirectory()
        advanceTimeBy(60_000)
        selectAndRun()
        assertEquals(service.detail, ui.detail)
        model.select(null)

        service.catalogRead = { emptyList() }
        model.visibilityChanged(false)
        advanceTimeBy(540_000)
        showDirectory()
        assertEquals(emptyList<WorkflowCatalogItem>(), ui.catalog)
        assertEquals(1, service.detailReads)

        service.detailRead = { throw httpError(404) }
        model.select(workflowId)
        assertNull(ui.detail)
        runCurrent()
        assertEquals(2, service.detailReads)
        assertNull(ui.detail)
        assertEquals(WorkflowReadFailure.Unavailable, ui.detailFailure)
    }

    @Test
    fun overlappingCatalogRefreshQueuesTrailingReadInsteadOfDroppingIt() = workflowTest {
        val firstCatalog = CompletableDeferred<List<WorkflowSummary>>()
        val updatedSummary = service.summary.copy(displayName = "Updated daily brief")
        var reads = 0
        service.catalogRead = {
            reads++
            if (reads == 1) firstCatalog.await() else listOf(updatedSummary)
        }

        showDirectory()
        assertEquals(1, reads)

        // Navigating into detail and back while the first catalog read is still in flight triggers
        // an overlapping refresh(directoryScopes) that must run one trailing catalog read.
        model.select(workflowId)
        model.select(null)
        runCurrent()
        assertEquals(1, reads)

        completeAndRun(firstCatalog, summaryList)
        assertEquals(2, reads)
        assertEquals(listOf(updatedSummary.toCatalogItem()), ui.catalog)
    }
}

internal class WorkflowWriteModelTest : WorkflowModelTestFixture() {
    @Test
    fun commandContentFollowsTheReceiptEvenAfterLeavingTheDetail() = workflowTest {
        openWorkflow()
        val initial = catalogList.single().command
        editAndSave(editableInstructions().withInstruction("New steps"))
        assertEquals(listOf(initial), commands)

        val edit = editableInstructions()
        editAndSave(edit.copy(value = edit.value.copy(purpose = "Check release notes")))
        val updated = initial.copy(description = "Check release notes")
        assertEquals(listOf(updated), commands)

        val save = service.holdSave()
        val rename = editableInstructions()
        editAndSave(rename.copy(value = rename.value.copy(title = "Renamed")))
        val directory = service.holdCatalog()
        selectAndRun(null)
        assertEquals(listOf(updated), commands)
        completeAndRun(save, service.detail.copy(displayName = "Renamed"))
        assertEquals(listOf(updated.copy(displayName = "Renamed")), commands)
        completeAndRun(directory, emptyList())
        assertEquals(emptyList<ComposerWorkflow>(), commands)
    }

    @Test
    fun aLostSaveResponseAdoptsTheConfirmedTitleInEitherReadOrder() {
        for (catalogFirst in listOf(false, true)) {
            workflowTest {
                openWorkflow()
                service.updateInstructions = { _, _ -> throw networkError() }
                val edit = editableInstructions()
                editAndSave(edit.copy(value = edit.value.copy(title = "Renamed")))
                assertNotNull(ui.issue)
                assertEquals(service.summary.displayName, commands?.single()?.displayName)

                val detail = service.holdDetail()
                val catalog = service.holdCatalog()
                reforeground()
                val renamed = listOf(service.summary.copy(displayName = "Renamed"))
                if (catalogFirst) completeAndRun(catalog, renamed)
                completeAndRun(detail, service.detail.copy(displayName = "Renamed"))
                if (!catalogFirst) completeAndRun(catalog, renamed)
                assertEquals("Renamed", ui.detail?.displayName)
                assertNull(ui.issue)
                assertEquals("Renamed", commands?.single()?.displayName)
            }
        }
    }

    @Test
    fun returningToTheDirectoryAfterALostSaveUpdatesTheFirstCommandQuery() = workflowTest {
        openWorkflow()
        service.updateInstructions = { _, _ -> throw networkError() }
        val edit = editableInstructions()
        editAndSave(edit.copy(value = edit.value.copy(title = "Renamed")))
        assertNotNull(ui.issue)
        model.clearEdit()
        service.catalogRead = { listOf(service.summary.copy(displayName = "Renamed")) }
        selectAndRun(null)
        assertNull(ui.detail)
        assertEquals("Renamed", commands?.single()?.displayName)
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
    fun leavingSearchDoesNotCancelAWaitingChatQuery() = workflowTest {
        val _ = service.holdCatalog()
        openSearch()
        val command = catalogList.single().command
        service.commandRead = { listOf(command) }
        model.repository.refresh()
        runCurrent()
        assertNull(commands)
        model.searchVisibilityChanged(false)
        runCurrent()
        assertEquals(listOf(command), commands)
        assertEquals(1, service.catalogReads)
        assertNull(ui.catalog)
    }

    @Test
    fun deniedCommandReadClearsCachedDetailBeforeReentry() = workflowTest {
        openWorkflow()
        showDirectory(false)
        service.commandRead = { throw httpError(403) }
        model.repository.refresh()
        runCurrent()
        assertNull(commands)
        assertNull(ui.catalog)
        assertNull(ui.detail)

        val _ = service.holdCatalog()
        val _ = service.holdDetail()
        showDirectory()
        assertColdDetail()
        assertNull(ui.catalog)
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

    @Test
    fun deletingAPrivateOverrideWaitsForConfirmationOfTheSharedCommand() = workflowTest {
        val mine = service.summary
        val shared =
            mine.copy(
                id = "shared",
                displayName = "Team review",
                visibility = WorkflowSummaryVisibility.PUBLIC,
                canManage = false,
                shadowedBy = WorkflowSummaryShadowedBy(mine.id, mine.name, mine.displayName),
            )
        service.catalogRead = { listOf(shared, mine) }
        openWorkflow()
        assertEquals(listOf(mine.toCatalogItem().command), commands)
        val refresh = service.holdCatalog()
        service.deleteFlow = {}
        model.deleteWorkflow(mine.id)
        runCurrent()
        assertEquals(emptyList<ComposerWorkflow>(), commands)
        completeAndRun(refresh, listOf(shared.copy(shadowedBy = null)))
        assertEquals(listOf(shared.toCatalogItem().command), commands)
    }

    @Test
    fun successfulSaveRestartsCatalogWithoutRestartingAnIndependentConnectionRead() = workflowTest {
        var holdCatalog = true
        service.catalogRead = {
            if (holdCatalog) awaitCancellation()
            summaryList
        }
        val connections = service.holdConnections()
        openWorkflow()
        assertNotNull(ui.detail)
        assertNull(ui.catalog)

        holdCatalog = false
        editAndSave(editableInstructions().withInstruction("Confirmed"))

        assertEquals("Confirmed", ui.detail?.instruction)
        assertEquals(catalogList, ui.catalog)
        assertTrue(ui.rules?.isEmpty() == true)
        assertEquals(1, service.connectionReads)
        completeAndRun(connections, setOf("gmail"))
        assertEquals(setOf("gmail"), ui.connections)
    }

    @Test
    fun instructionSaveUsesTheCurrentEditor() = workflowTest {
        openWorkflow()
        val opened = editableInstructions()
        val previous = opened.withInstruction("Older edit")
        val current = opened.withInstruction("Current edit")
        model.edit(previous)
        model.edit(current)
        saveAndRun(previous)

        assertEquals(current, ui.editor)
        assertNull(ui.detail?.instruction)
        saveAndRun(current)
        assertEquals("Current edit", ui.detail?.instruction)
        assertNull(ui.editor)
    }

    @Test
    fun workflowRefreshFillsAPristineEditorAndSavesDifferencesFromTheLatestFields() = workflowTest {
        openWorkflow()
        model.edit(editableInstructions())
        val session = ui.editing as WorkflowEditSession.Instructions
        val summary = service.summary.copy(displayName = "New name")
        service.catalogRead = { listOf(summary) }
        val latestDetail = service.holdDetail()
        reforeground()

        val pristine = instructionDraft()
        assertSame(session, ui.editing)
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

        val draft = instructionDraft()
        assertSame(session, ui.editing)
        assertEquals(selection, session.purpose.selection)
        assertEquals(edited.value.copy(instruction = "Updated instruction"), draft.value)
        assertEquals("Updated instruction", draft.original.instruction)
        assertTrue(draft.canSave)
        saveAndRun(draft)
        val sent = service.workflowUpdates.single()
        assertEquals(CanonicalOptional.Absent, sent.displayName)
        assertEquals(CanonicalOptional.Present("My purpose"), sent.description)
        assertEquals(CanonicalOptional.Absent, sent.instruction)
        assertEquals("Updated instruction", ui.detail?.instruction)
        assertEquals("My purpose", ui.detail?.description)
        assertNull(ui.editor)
    }

    @Test
    fun instructionSaveKeepsTheConfirmedNameWhenTheCommandWasPrefilled() = workflowTest {
        service.detail = service.detail.copy(displayName = "   ")
        service.catalogRead = {
            listOf(service.summary.copy(displayName = service.detail.displayName))
        }
        openWorkflow()
        model.edit(editableInstructions())

        val editing = ui.editing as WorkflowEditSession.Instructions
        val instructions = "Review the final launch assets."
        editing.instruction.edit { replace(0, length, instructions) }
        val confirmedTitle = "Release review from another device"
        service.detail = service.detail.copy(displayName = confirmedTitle)
        reforeground()

        val draft = instructionDraft()
        assertEquals(confirmedTitle, draft.original.title)
        assertEquals(confirmedTitle, editing.title.text.toString())
        saveAndRun(draft)

        val sent = service.workflowUpdates.single()
        assertEquals(CanonicalOptional.Absent, sent.displayName)
        assertEquals(CanonicalOptional.Present(instructions), sent.instruction)
        assertEquals(confirmedTitle, ui.detail?.displayName)
    }

    @Test
    fun workflowEditFromThePreviousFrameUsesTheLatestConfirmedValue() = workflowTest {
        openWorkflow()
        val opened = editableInstructions()
        val rendered = opened.withInstruction("Local edit")
        model.edit(rendered)
        service.detail = service.detail.copy(instruction = "Updated elsewhere")
        reforeground()

        val refreshed = instructionDraft()
        assertEquals("Updated elsewhere", refreshed.original.instruction)
        model.edit(rendered.withInstruction(opened.value.instruction))
        val current = instructionDraft()
        assertEquals(opened.value, current.value)
        assertEquals(refreshed.original, current.original)
        assertTrue(current.canSave)
    }

    @Test
    fun aConfirmedSaveRefreshesTheDetailCacheAge() = workflowTest {
        openWorkflow()
        advanceTimeBy(590_000)
        editAndSave(editableInstructions().withInstruction("Confirmed"))
        assertEquals(1, service.detailReads)

        model.visibilityChanged(false)
        advanceTimeBy(20_000)
        service.detailRead = { awaitCancellation() }
        model.visibilityChanged(true)
        assertNull(ui.catalog)
        assertEquals("Confirmed", ui.detail?.instruction)
        runCurrent()
        assertEquals(2, service.detailReads)
        assertEquals("Confirmed", ui.detail?.instruction)
    }

    @Test
    fun uncertainCreationIgnoresAnotherSaveFromTheSameEditor() = workflowTest {
        openWorkflow()
        val editor = WorkflowEdit.Rule(id = null, original = RuleFields(ScheduleFields("UTC")))
        editAndSave(editor)

        assertEquals(WorkflowWriteFailure.UncertainCreate, ui.issue?.failure)
        assertEquals(editor, ui.editor)
        assertEquals(2, service.detailReads)
        assertEquals(1, service.catalogReads)
        assertEquals(1, service.ruleReads)
        assertEquals(1, service.connectionReads)
        saveAndRun(editor)
        assertEquals(1, service.createAttempts)
    }

    @Test
    fun savingEventRulesRecordsSavedRuleIdOnCreateAndUpdate() = workflowTest {
        fun gmailRule(subject: String) =
            service.gmailRule(
                WorkflowAutomationVariant3EventConfigMatch(
                    subject = WorkflowAutomationVariant3EventConfigMatchSubject(contains = subject),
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

        openWorkflow(tab = WorkflowTab.Automations)

        fun assertRecordedAndRestored(edit: WorkflowEdit.Rule) {
            editAndSave(edit)
            assertEquals(created.id, ui.savedRuleId)
            model.ruleSaveFocusRestored(created.id)
            assertNull(ui.savedRuleId)
        }
        assertRecordedAndRestored(
            WorkflowEdit.Rule(
                id = null,
                original =
                    RuleFields(
                        trigger = EditableTrigger.Gmail,
                        schedule = ScheduleFields("UTC"),
                        subject = "Release",
                    ),
            ),
        )
        val opened = checkNotNull(created.editableRule("UTC"))
        assertRecordedAndRestored(opened.copy(value = opened.value.copy(subject = "Launch")))
    }

    private object TestOrigin : WorkflowDraftOrigin

    private fun WorkflowModel.startDraft(id: String?, prefill: suspend () -> Boolean) =
        startDraftHandoff(
            id,
            TestOrigin,
            WorkflowTab.Automations,
            draftReturn = null,
            prefill = prefill,
        )

    @Test
    fun completionWaitsForAConsumerAndCanOnlyBeTakenOnce() = workflowTest {
        val response = CompletableDeferred<Boolean>()
        assertTrue(model.startDraft(workflowId) { response.await() })
        val pending = checkNotNull(model.draftHandoff.value)
        assertNull(model.consumeDraftHandoff(pending.requestId))
        assertFalse(model.startDraft(workflowId) { error("Duplicate draft handoff") })

        model.foregroundChanged(false)
        completeAndRun(response, true)
        model.foregroundChanged(true)

        val result = model.consumeDraftHandoff(pending.requestId)
        assertEquals(pending.copy(outcome = WorkflowDraftOutcome.Ready), result)
        assertNull(model.consumeDraftHandoff(pending.requestId))
    }

    @Test
    fun cancelledCompletionCannotReplaceTheNextHandoff() = workflowTest {
        val response = CompletableDeferred<Boolean>()
        assertTrue(
            model.startDraft(workflowId) { withContext(NonCancellable) { response.await() } },
        )
        val cancelled = checkNotNull(model.draftHandoff.value)
        runCurrent()
        val failure =
            try {
                assertEquals(cancelled, model.cancelDraftHandoff())
                assertNull(model.draftHandoff.value)
                assertTrue(model.startDraft(null) { false })
                runCurrent()
                checkNotNull(model.draftHandoff.value)
            } finally {
                completeAndRun(response, true)
            }
        assertNotEquals(cancelled.requestId, failure.requestId)
        assertNull(model.consumeDraftHandoff(cancelled.requestId))
        assertEquals(
            WorkflowDraftOutcome.Failed,
            model.consumeDraftHandoff(failure.requestId)?.outcome,
        )
    }
}

internal class WorkflowToggleModelTest : WorkflowModelTestFixture() {
    @Test
    fun confirmedToggleRetainsTheRuleUntilItsReceiptWithoutAnExtraRead() = workflowTest {
        val active = openRule()
        val receipt = CompletableDeferred<WorkflowAutomation>()
        service.toggle = { _, _ -> receipt.await() }
        val originalReads = service.detailReads

        toggleAndRun(active)
        assertDisablingToggle(active.id, WorkflowTogglePhase.Submitting)
        assertEquals(listOf(active), automations)
        toggleAndRun(active)

        val paused = active.paused()
        completeAndRun(receipt, paused)
        assertEquals(listOf(active.id to false), service.toggleRequests)
        assertRuleSettled(paused)
        assertEquals(originalReads, service.detailReads)
    }

    @Test
    fun lostToggleReceiptChecksTheSameRuleBeforePublishingSuccess() = workflowTest {
        val active = openRule()
        val paused = active.paused()
        val readback = service.holdDetail()
        service.toggle = { _, _ -> throw networkError("Lost response") }

        toggleAndRun(active)
        assertDisablingToggle(active.id, WorkflowTogglePhase.Checking)
        assertEquals(listOf(active), automations)
        assertNull(ui.issue)
        toggleAndRun(active)

        completeAndRun(readback, service.detail.copy(automations = listOf(paused)))
        assertEquals(listOf(active.id to false), service.toggleRequests)
        assertRuleSettled(paused)
        assertNull(ui.issue)
    }

    @Test
    fun leavingDuringAToggleRequiresAReadBeforeTheRuleCanBeChangedAgain() = workflowTest {
        val active = openRule()
        val receipt = CompletableDeferred<WorkflowAutomation>()
        service.toggle = { _, _ -> receipt.await() }

        toggleAndRun(active)
        model.select(null)
        val _ = receipt.completeExceptionally(networkError("Lost response"))
        runCurrent()

        val readback = service.holdDetail()
        selectAndRun(workflowId, WorkflowTab.Automations)
        toggleAndRun(active)
        assertEquals(listOf(active.id to false), service.toggleRequests)

        val paused = active.paused()
        completeAndRun(readback, service.detail.copy(automations = listOf(paused)))
        assertEquals(listOf(paused), automations)
    }

    @Test
    fun savingAnEditToTheRuleClearsItsPreviousToggleFailure() = workflowTest {
        val schedule = cronSchedule()
        val active = openRule(service.weeklyRule().copy(schedule = schedule))
        service.toggle = { _, _ -> throw networkError("Lost response") }
        toggleAndRun(active)
        assertEquals(WorkflowTogglePhase.Failed, ui.toggles[active.id]?.phase)

        val original = checkNotNull(active.editableRule("UTC"))
        val changed = original.withSchedule(original.value.schedule.copy(time = "09:30"))
        val confirmed = active.copy(schedule = schedule.copy(cronExpression = "30 9 * * 1-5"))
        service.updateRule = { id, request ->
            assertEquals(active.id, id)
            assertEquals(changed.value.updateRequest(), request)
            confirmed
        }
        editAndSave(changed)

        assertEquals(listOf(confirmed), automations)
        assertNull(ui.editor)
        assertNull(ui.toggles[active.id])
    }

    @Test
    fun intervalRefreshKeepsEquivalentInputAndUpdatesTheSaveBaseline() = workflowTest {
        val initial = openRule(service.intervalRule(3600))
        model.edit(checkNotNull(initial.editableRule("UTC")))
        val editing = ui.editing as WorkflowEditSession.Rule
        editing.interval.edit { replace(0, length, "60") }
        editing.editSchedule { it.copy(intervalUnit = IntervalUnit.Minutes) }
        assertFalse(editing.draft.canSave)

        service.setSingleRule(service.intervalRule(7200))
        reforeground()
        val draft = ui.editor as WorkflowEdit.Rule
        assertEquals("60", draft.value.schedule.interval)
        assertEquals(IntervalUnit.Minutes, draft.value.schedule.intervalUnit)
        assertEquals(7200L, draft.original.schedule.intervalSeconds)
        assertTrue(draft.canSave)

        service.setSingleRule(service.intervalRule(3600))
        reforeground()
        assertEquals("60", editing.interval.text.toString())
        assertFalse(editing.draft.canSave)
    }

    @Test
    fun editingAnExistingRuleFollowsConfirmedFieldsWithoutReplacingAnEdit() = workflowTest {
        val schedule = cronSchedule()
        val rule = openRule(service.weeklyRule().copy(schedule = schedule))
        model.edit(checkNotNull(rule.editableRule("UTC")))
        val editing = ui.editing as WorkflowEditSession.Rule
        val weeklyDays = setOf(1, 3)
        editing.selectFrequency(RuleFrequency.Weekly)
        editing.editSchedule { it.copy(weeklyDays = weeklyDays) }
        editing.selectFrequency(RuleFrequency.Monthly)
        editing.editSchedule { it.copy(monthDay = 31) }
        editing.selectFrequency(RuleFrequency.Weekdays)
        assertFalse(editing.draft.canSave)
        fun update(cron: String): WorkflowEdit.Rule {
            service.setSingleRule(rule.copy(schedule = schedule.copy(cronExpression = cron)))
            reforeground()
            return ui.editor as WorkflowEdit.Rule
        }
        val pristine = update("30 9 * * 1-5")
        assertEquals("09:30", pristine.value.schedule.time)
        assertFalse(pristine.canSave)
        editing.selectFrequency(RuleFrequency.Weekly)
        assertEquals(weeklyDays, editing.draft.value.schedule.weeklyDays)
        editing.selectFrequency(RuleFrequency.Monthly)
        assertEquals(31, editing.draft.value.schedule.monthDay)
        editing.selectFrequency(RuleFrequency.Weekdays)
        editing.editSchedule { it.copy(time = "10:00") }
        val draft = update("15 9 * * 1-5")
        assertEquals(
            cronSchedule("0 10 * * 1-5").scheduleFields("UTC")?.request,
            draft.value.schedule.request,
        )
        assertEquals("09:15", draft.original.schedule.time)
        assertTrue(draft.canSave)
        val matching = update("0 10 * * 1-5")
        assertEquals(matching.original.schedule, matching.value.schedule)
        assertFalse(matching.canSave)

        val monthly = update("0 10 29 * *")
        assertEquals(RuleFrequency.Monthly, monthly.value.schedule.frequency)
        assertEquals(29, monthly.value.schedule.monthDay)
        assertFalse(monthly.canSave)
        editing.selectFrequency(RuleFrequency.Weekly)
        assertEquals(weeklyDays, editing.draft.value.schedule.weeklyDays)
    }

    @Test
    fun unavailableReadbackKeepsTheActionUnconfirmedUntilAReadSettlesIt() = workflowTest {
        val active = openRule()
        service.toggle = { _, _ -> throw networkError("Lost response") }
        val originalReads = service.detailReads
        service.detailRead = { throw networkError("Read unavailable") }

        model.toggle(active)
        advance(6_000)
        assertEquals(originalReads + 3, service.detailReads)
        assertDisablingToggle(active.id, WorkflowTogglePhase.Unconfirmed)
        assertEquals(listOf(active), automations)
        toggleAndRun(active)
        assertEquals(listOf(active.id to false), service.toggleRequests)

        service.detailRead = { service.detail }
        reforeground()
        assertDisablingToggle(active.id, WorkflowTogglePhase.Failed)
        val paused = active.paused()
        service.toggle = { _, _ -> paused }
        toggleAndRun(active)
        assertEquals(listOf(active.id to false, active.id to false), service.toggleRequests)
        assertRuleSettled(paused)
    }

    @Test
    fun toggleRetriesUnexecuted429AndConnectionFailureAndStopsWhenLeavingWorkflow() = workflowTest {
        val active = openRule()
        val paused = active.paused()
        val attemptTimes = mutableListOf<Long>()
        val started = currentTime
        service.toggle = { _, _ ->
            attemptTimes += currentTime - started
            when (attemptTimes.size) {
                1 -> throw httpError(429, retryAfter = 2L)
                2 -> throw ApiFailure.Network(ConnectException("Offline"))
                else -> paused
            }
        }

        toggleAndRun(active)
        assertEquals(listOf(0L), attemptTimes)
        assertEquals(WorkflowTogglePhase.Submitting, ui.toggles[active.id]?.phase)
        advance(1_999)
        assertEquals(listOf(0L), attemptTimes)
        advance(1)
        assertEquals(listOf(0L, 2_000L), attemptTimes)
        advance(3_000)

        assertEquals(listOf(0L, 2_000L, 5_000L), attemptTimes)
        assertRuleSettled(paused)
        assertNull(ui.issue)

        fun assertPreempted429(preempt: () -> Unit, between: () -> Unit) {
            var attempts = 0
            service.toggle = { _, _ ->
                attempts++
                throw httpError(429, retryAfter = 60L)
            }
            toggleAndRun(paused)
            assertEquals(1, attempts)
            assertTrue(ui.writing)
            preempt()
            assertFalse(ui.writing)
            assertTrue(ui.toggles.isEmpty())
            between()
            advance(60_000)
            assertEquals(1, attempts)
        }

        // Leaving the workflow preempts retry backoff immediately (without blocking writing)
        // and never replays even when reentering before the Retry-After window elapses.
        service.detailRead = { service.detail.copy(automations = listOf(paused)) }
        service.rulesRead = { listOf(service.automationItem(paused)) }
        assertPreempted429(
            preempt = { selectAndRun(null) },
            between = {
                advance(2_000)
                selectAndRun(workflowId, WorkflowTab.Automations)
                assertFalse(ui.writing)
            },
        )
        assertFalse(ui.writing)
        assertTrue(ui.toggles.isEmpty())

        // Closing Workflows directly (visibilityChanged(false) without select(null)) also
        // preempts retry backoff immediately so writing does not block catalog search or
        // replay in the background.
        assertPreempted429(
            preempt = {
                val closedAt = currentTime
                showDirectory(false)
                assertEquals(closedAt, currentTime)
            },
            between = {
                val catalogReadsBeforeSearch = service.catalogReads
                openSearch()
                assertEquals(catalogReadsBeforeSearch + 1, service.catalogReads)
                model.searchVisibilityChanged(false)
            },
        )
        showDirectory()

        // Ambiguous timeout does not retry under retryUnexecutedWrite.
        var timeoutAttempts = 0
        service.toggle = { _, _ ->
            timeoutAttempts++
            throw ApiFailure.Network(SocketTimeoutException("Lost"))
        }
        toggleAndRun(paused)
        assertEquals(1, timeoutAttempts)
    }

    @Test
    fun invalidatedOpenDetailUpdatesInPlaceAndColdReloadsOnReentry() = workflowTest {
        val rule = service.weeklyRule()
        service.setSingleRule(rule)
        service.toggle = { _, _ -> throw networkError("response lost") }
        openDetail(workflowId, WorkflowTab.Automations)
        assertNotNull(ui.detail)
        assertEquals(1, service.detailReads)
        val heldDetail = service.holdDetail()
        toggleAndRun(rule)
        assertNotNull(ui.detail)
        val renamed = service.summary.copy(displayName = "Updated release review")
        val disabledRule = rule.copy(enabled = false)
        service.catalogRead = { listOf(renamed) }
        service.rulesRead = { listOf(service.automationItem(disabledRule, renamed)) }
        model.visibilityChanged(false, retainCurrentVisit = true)
        model.visibilityChanged(true, retainCurrentVisit = true)
        runCurrent()
        assertEquals("Updated release review", ui.detail?.displayName)
        assertFalse(automations?.single()?.enabled ?: true)
        selectAndRun(null)
        selectAndRun(workflowId, WorkflowTab.Automations)
        assertColdDetail()
        completeAndRun(
            heldDetail,
            service.detail.copy(
                displayName = renamed.displayName,
                automations = listOf(disabledRule),
            ),
        )
        assertEquals("Updated release review", ui.detail?.displayName)
        assertNull(ui.detailReadStart)
    }

    @Test
    fun unauthorizedReadsAndWritesEvictWorkflowSnapshotsAndReportAfterDeselect() =
        workflowTestWithAuth { auth ->
            val rule = service.weeklyRule()
            service.setSingleRule(rule, connections = setOf("gmail"))
            openDetail(workflowId, WorkflowTab.Automations)
            assertSnapshots(present = true)
            model.searchVisibilityChanged(true)
            service.rulesRead = { throw httpError(401) }
            model.select(null)
            reforeground()
            assertEquals(1, auth.failures.size)
            assertEquals(401, (auth.failures.single() as? ApiFailure.Http)?.status)
            assertSnapshots(present = false)
            val heldCatalog = service.holdCatalog()
            val heldRules = service.holdRules()
            val heldConnections = service.holdConnections()
            val heldDetail = service.holdDetail()
            reauthReopen(auth)
            assertNull(ui.catalog)
            assertNotNull(ui.catalogStartedAt)
            assertNull(ui.rules)
            assertNull(ui.connections)
            selectAndRun(workflowId, WorkflowTab.Automations)
            assertNull(ui.detail)
            failAndRun(heldCatalog, httpError(401))
            assertNull(ui.catalogStartedAt)
            assertNull(ui.detailReadStart)
            assertEquals(2, auth.failures.size)
            auth.authorized = true
            completeAndRun(heldRules, listOf(service.automationItem(rule)))
            assertNull(ui.rules)
            val reloadedCatalog = service.holdCatalog()
            model.searchVisibilityChanged(false)
            reopen()
            val _ = reloadedCatalog.complete(summaryList)
            val _ = heldConnections.complete(setOf("gmail"))
            val _ = heldDetail.complete(service.detail)
            selectAndRun(null)
            selectAndRun(workflowId, WorkflowTab.Automations)
            assertNotNull(ui.catalog)
            assertNotNull(ui.detail)
            val heldSave = service.holdSave()
            editAndSave(editableInstructions().withInstruction("Updated"))
            assertTrue(ui.writing)
            assertNotNull(ui.editing)
            failAndRun(heldSave, ApiFailure.Unauthenticated())
            assertEquals(3, auth.failures.size)
            assertTrue(auth.failures.last() is ApiFailure.Unauthenticated)
            assertWriteEvicted()
            val nextCatalog = service.holdCatalog()
            val nextDetail = service.holdDetail()
            reauthReopen(auth)
            assertNull(ui.catalog)
            assertNotNull(ui.catalogStartedAt)
            selectAndRun(workflowId, WorkflowTab.Automations)
            assertColdDetail()
            val _ = nextCatalog.complete(summaryList)
            completeAndRun(nextDetail, service.detail)
            assertNotNull(ui.catalog)
            assertNotNull(ui.detail)
            val heldToggle = CompletableDeferred<WorkflowAutomation>()
            service.toggle = { _, _ -> heldToggle.await() }
            toggleAndRun(rule)
            assertTrue(ui.writing)
            model.select(null)
            failAndRun(heldToggle, httpError(401))
            assertEquals(4, auth.failures.size)
            assertFalse(ui.writing)
            assertTrue(ui.toggles.isEmpty())
            assertNull(ui.catalog)
        }

    @Test
    fun siblingRead401CancelsInFlightWriteAndImmediate401ClearsReadMarks() {
        val heldSave = CompletableDeferred<WorkflowDetail>()
        workflowTestWithAuth(
            afterClear = {
                val _ = heldSave.complete(it.detail)
            },
        ) { auth ->
            service.setSingleRule(service.weeklyRule(), connections = setOf("gmail"))
            openDetail(workflowId, WorkflowTab.Automations)
            assertNotNull(ui.detail)
            val heldConnections = service.holdConnections()
            reforeground()
            service.updateInstructions = { _, _ ->
                withContext(NonCancellable) { heldSave.await() }
            }
            val edited = editableInstructions().withInstruction("Pending edit")
            editAndSave(edited)
            assertTrue(ui.writing)
            assertNotNull(ui.editing)
            failAndRun(heldConnections, httpError(401))
            assertFalse(auth.authorized)
            assertEquals(1, auth.failures.size)
            assertWriteEvicted()
            assertNull(ui.catalog)
            auth.authorized = true
            service.connectionsRead = { setOf("gmail") }
            reforeground()
            val replacementSave = service.holdSave()
            editAndSave(edited)
            assertTrue(ui.writing)
            completeAndRun(heldSave, service.detail.copy(displayName = "Stale post-401 save"))
            assertEquals(service.detail.displayName, ui.detail?.displayName)
            assertTrue(ui.writing)
            completeAndRun(replacementSave, service.detail.copy(displayName = "New save"))
            assertEquals("New save", ui.detail?.displayName)
            assertFalse(ui.writing)
        }
        workflowTestWithAuth(immediate = true) { auth ->
            service.catalogRead = { throw httpError(401) }
            model.visibilityChanged(true)
            assertFalse(auth.authorized)
            assertNull(ui.catalog)
            assertNull(ui.catalogStartedAt)
            service.catalogRead = { summaryList }
            model.visibilityChanged(false)
            auth.authorized = true
            model.visibilityChanged(true)
            assertEquals(catalogList, ui.catalog)
        }
    }

    @Test
    fun changingSelectionDuringInFlightSaveUpdatesDirectoryAndCachesOrEvictsOnFailure() =
        workflowTest {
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
            openDetail(workflowId)
            assertEquals("Release review", ui.detail?.displayName)
            val heldSave = service.holdSave()
            val edit =
                editableInstructions().let {
                    it.copy(value = it.value.copy(title = "Renamed release review"))
                }
            editAndSave(edit)
            assertTrue(ui.writing)
            selectAndRun(secondSummary.id)
            val confirmedFirst =
                service.detail.copy(
                    displayName = "Renamed release review",
                    instruction = edit.value.instruction,
                )
            service.detail = confirmedFirst
            completeAndRun(heldSave, confirmedFirst)
            assertEquals(secondSummary.id, ui.detail?.id)
            assertEquals(
                "Renamed release review",
                ui.catalog?.first { it.id == workflowId }?.displayName,
            )
            model.select(workflowId)
            assertEquals("Renamed release review", ui.detail?.displayName)
            runCurrent()
            val failingSave = service.holdSave()
            editAndSave(editableInstructions().withInstruction("Uncertain edit"))
            model.select(null)
            failAndRun(failingSave, networkError("lost response"))
            val heldReload = service.holdDetail()
            selectAndRun(workflowId)
            assertColdDetail()
            completeAndRun(heldReload, confirmedFirst)
            assertEquals("Renamed release review", ui.detail?.displayName)
        }

    @Test
    fun directoryRules403EvictsDirectoryOnlyRulesWithoutCorruptingDetailOrChats() = workflowTest {
        val openSummary = service.summary
        val cachedSummary =
            openSummary.copy(
                id = "b2222222-2222-4222-8222-222222222222",
                name = "cached-workflow",
                displayName = "Cached workflow",
            )
        val directoryOnlySummary =
            openSummary.copy(
                id = "c3333333-3333-4333-8333-333333333333",
                name = "directory-only",
                displayName = "Directory only",
            )
        val chatSummary =
            openSummary.copy(
                id = "d4444444-4444-4444-8444-444444444444",
                name = "chat-workflow",
                displayName = "Chat workflow",
            )
        val openRule = service.weeklyRule().copy(id = "open-rule")
        val cachedRule = service.weeklyRule().copy(id = "cached-rule")
        val directoryOnlyRule =
            service.weeklyRule().copy(id = "dir-only-rule", chatThreadId = "unloaded-chat")
        val chatRule =
            service
                .boundRule()
                .copy(
                    id = "chat-rule",
                    chatThreadId = "cached-chat",
                    workflow =
                        ChatWorkflow(
                            chatSummary.id,
                            chatSummary.name,
                            chatSummary.displayName,
                            chatSummary.description,
                        ),
                )
        val openDetail = service.detail.copy(automations = listOf(openRule))
        val cachedDetail =
            service.detail.copy(
                id = cachedSummary.id,
                name = cachedSummary.name,
                displayName = cachedSummary.displayName,
                automations = listOf(cachedRule),
            )

        service.catalogRead = {
            listOf(openSummary, cachedSummary, directoryOnlySummary, chatSummary)
        }
        service.detailRead = { id -> if (id == cachedSummary.id) cachedDetail else openDetail }
        service.rulesRead = {
            listOf(
                service.automationItem(openRule, openSummary),
                service.automationItem(cachedRule, cachedSummary),
                service.automationItem(directoryOnlyRule, directoryOnlySummary),
                service.automationItem(chatRule.copy(workflow = null), chatSummary),
            )
        }
        service.chatRead = { listOf(chatRule) }

        showChat("cached-chat")
        showChat(null)
        openDetail(cachedSummary.id, WorkflowTab.Automations)
        selectAndRun(openSummary.id, WorkflowTab.Automations)
        assertEquals(listOf(openRule), automations)
        assertEquals(listOf(directoryOnlyRule), ui.rules?.get(directoryOnlySummary.id))

        val heldRules = service.holdRules()
        val readsBefore403 = service.ruleReads
        selectAndRun(null)
        selectAndRun(openSummary.id, WorkflowTab.Automations)
        selectAndRun(null)
        selectAndRun(openSummary.id, WorkflowTab.Automations)
        failAndRun(heldRules, httpError(403))

        assertEquals(readsBefore403 + 1, service.ruleReads)
        assertNull(ui.rules)
        assertEquals(WorkflowReadFailure.Unavailable, ui.rulesFailure)
        assertEquals(listOf(openRule), automations)

        val _ = service.holdDetail()
        model.select(cachedSummary.id, WorkflowTab.Automations)
        assertEquals(listOf(cachedRule), automations)

        service.chatRead = { CompletableDeferred<List<WorkflowAutomation>>().await() }
        model.showChatAutomations("cached-chat")
        assertEquals(listOf(chatRule.copy(workflow = null)), model.chatAutomations.value.rules)

        val store = WorkflowRuleStore(8, monotonicTimeSource { currentTime })
        store.replaceChat("cached-chat", listOf(chatRule), WorkflowRuleOwners())
        store.replaceDirectory(
            listOf(
                service.automationItem(openRule, openSummary),
                service.automationItem(cachedRule, cachedSummary),
                service.automationItem(directoryOnlyRule, directoryOnlySummary),
                service.automationItem(chatRule.copy(workflow = null), chatSummary),
            ),
            WorkflowRuleOwners(),
            emptySet(),
        )
        store.prune(directoryLoaded = false) { id ->
            id == openSummary.id || id == cachedSummary.id
        }
        assertEquals(listOf(openRule), store.forWorkflow(openSummary.id))
        assertEquals(listOf(cachedRule), store.forWorkflow(cachedSummary.id))
        assertEquals(emptyList<WorkflowAutomation>(), store.forWorkflow(directoryOnlySummary.id))
        assertEquals(
            listOf(chatRule.copy(workflow = null)),
            store.cachedChat("cached-chat")?.values?.flatten(),
        )
    }

    @Test
    fun loadDetailCoalescesSuppressesTransientFailureAndStopsOn403404AndSessionFailure() {
        val sessionFailures = mutableListOf<Exception>()
        workflowTest(onSessionFailure = sessionFailures::add) {
            val firstDetail = CompletableDeferred<WorkflowDetail>()
            val secondDetail = CompletableDeferred<WorkflowDetail>()
            service.detailRead = {
                if (service.detailReads == 1) firstDetail.await() else secondDetail.await()
            }
            openDetail(workflowId, WorkflowTab.Instructions)
            val readStart = checkNotNull(ui.detailReadStart)
            selectAndRun(workflowId, WorkflowTab.Automations)
            assertEquals(1, service.detailReads)

            failAndRun(firstDetail, httpError(400))
            assertEquals(2, service.detailReads)
            assertNull(ui.detailFailure)
            assertSame(readStart, ui.detailReadStart)

            val refreshed = service.detail.copy(displayName = "Coalesced detail")
            completeAndRun(secondDetail, refreshed)
            assertEquals("Coalesced detail", ui.detail?.displayName)
            assertNull(ui.detailFailure)
            assertNull(ui.detailReadStart)

            for (terminal in
                listOf(
                    httpError(403),
                    httpError(404),
                    ApiFailure.UpdateRequired(RequiredUpdate("2.0.0")),
                )) {
                val held = service.holdDetail()
                val readsBefore = service.detailReads
                if (ui.detail == null) {
                    selectAndRun(null)
                    service.detailRead = { held.await() }
                    selectAndRun(workflowId, WorkflowTab.Instructions)
                } else {
                    model.visibilityChanged(false, retainCurrentVisit = true)
                    model.visibilityChanged(true, retainCurrentVisit = true)
                    runCurrent()
                }
                val otherTab =
                    if (ui.detail != null) WorkflowTab.Instructions else WorkflowTab.Automations
                selectAndRun(workflowId, otherTab)
                selectAndRun(
                    workflowId,
                    if (otherTab == WorkflowTab.Automations) WorkflowTab.Instructions
                    else WorkflowTab.Automations,
                )
                failAndRun(held, terminal)
                assertEquals(readsBefore + 1, service.detailReads)
                assertNull(ui.detailReadStart)
                if (terminal is ApiFailure.UpdateRequired) {
                    assertEquals(1, sessionFailures.size)
                    assertTrue(ui.detailFailure is WorkflowReadFailure.Failed)
                } else {
                    assertEquals(WorkflowReadFailure.Unavailable, ui.detailFailure)
                    assertNull(ui.detail)
                }
            }
        }
    }

    @Test
    fun refreshRangeSuppressesFailureWhileQueuedAndStopsOnUpdateRequired() {
        val sessionFailures = mutableListOf<Exception>()
        workflowTest(onSessionFailure = sessionFailures::add) {
            val firstCatalog = CompletableDeferred<List<WorkflowSummary>>()
            val secondCatalog = CompletableDeferred<List<WorkflowSummary>>()
            service.catalogRead = {
                if (service.catalogReads == 1) firstCatalog.await() else secondCatalog.await()
            }
            showDirectory()
            val startedAt = checkNotNull(ui.catalogStartedAt)
            openSearch()
            assertEquals(1, service.catalogReads)

            failAndRun(firstCatalog, httpError(400))
            assertEquals(2, service.catalogReads)
            assertNull(ui.catalogFailure)
            assertSame(startedAt, ui.catalogStartedAt)

            completeAndRun(secondCatalog, summaryList)
            assertEquals(catalogList, ui.catalog)
            assertNull(ui.catalogFailure)
            assertNull(ui.catalogStartedAt)

            // First catalog succeeding while a trailing refresh is queued keeps catalogRefreshing
            // true.
            val firstSuccess = CompletableDeferred<List<WorkflowSummary>>()
            val trailingCatalog = CompletableDeferred<List<WorkflowSummary>>()
            val readsBeforeCoalescedSuccess = service.catalogReads
            service.catalogRead = {
                if (service.catalogReads == readsBeforeCoalescedSuccess + 1) firstSuccess.await()
                else trailingCatalog.await()
            }
            model.searchVisibilityChanged(false)
            openSearch()
            model.visibilityChanged(false)
            model.visibilityChanged(true)
            runCurrent()
            val coalescedStart = checkNotNull(ui.catalogStartedAt)
            completeAndRun(firstSuccess, summaryList)
            assertEquals(readsBeforeCoalescedSuccess + 2, service.catalogReads)
            assertTrue(ui.catalogRefreshing)
            assertSame(coalescedStart, ui.catalogStartedAt)
            completeAndRun(trailingCatalog, summaryList)
            assertFalse(ui.catalogRefreshing)
            assertNull(ui.catalogStartedAt)

            val heldCatalog = service.holdCatalog()
            val readsBefore = service.catalogReads
            model.searchVisibilityChanged(false)
            openSearch()
            model.visibilityChanged(false)
            model.visibilityChanged(true)
            runCurrent()
            failAndRun(heldCatalog, ApiFailure.UpdateRequired(RequiredUpdate("2.0.0")))
            assertEquals(readsBefore + 1, service.catalogReads)
            assertEquals(1, sessionFailures.size)
            assertTrue(ui.catalogFailure is WorkflowReadFailure.Failed)
            assertNull(ui.catalogStartedAt)
        }
    }
}
