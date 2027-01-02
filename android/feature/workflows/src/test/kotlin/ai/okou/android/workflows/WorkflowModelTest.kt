@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.workflows

import ai.okou.android.api.*
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.workflows.*
import ai.okou.android.monotonicTimeSource
import ai.okou.android.state.WorkflowTab as Tab
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.*
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.*
import org.junit.Test

private const val WORKFLOW_TEST_DATE = "2026-04-01T12:00:00.000Z"

internal fun WorkflowEdit.Rule.withSchedule(schedule: ScheduleFields) =
    copy(value = value.copy(schedule = schedule))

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
        val factory = viewModelFactory {
            initializer {
                WorkflowModel(WorkflowService(service), authorized, onSessionFailure) {
                    testScheduler.currentTime
                }
            }
        }
        val model = ViewModelProvider(store, factory)[WorkflowModel::class.java]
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

        val chatState
            get() = model.chatAutomations.value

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

        inline fun act(block: () -> Unit) {
            block()
            runCurrent()
        }

        fun showDirectory(visible: Boolean = true) = act { model.visibilityChanged(visible) }

        fun refreshCommands() = act { model.repository.refresh() }

        fun recordCommandUse(vararg names: String) = act {
            model.repository.recordUse(names.toSet())
        }

        fun openSearch() = act { model.searchVisibilityChanged(true) }

        fun visitChat() {
            showChat("one")
            model.showChatAutomations(null)
        }

        fun awaitFailedChatRefresh() {
            reopenChatOffline()
            advance(6_001)
        }

        fun reopenChatOffline() {
            showDirectory(false)
            service.chatRead = { throw networkError() }
            model.showChatAutomations("one")
        }

        fun holdManagementReads() {
            val _ = service.holdDetail()
            val _ = service.holdRules()
        }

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

        fun openWorkflow(id: String = workflowId, tab: Tab? = null) = act {
            if (tab != null) model.select(id, tab) else model.select(id)
            model.visibilityChanged(true)
        }

        fun openDetail(id: String = workflowId, tab: Tab? = null) {
            model.visibilityChanged(true)
            selectAndRun(id, tab)
        }

        fun selectAndRun(id: String? = workflowId, tab: Tab? = null) = act {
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

        fun editRule(rule: WorkflowAutomation): WorkflowEditSession.Rule {
            model.edit(checkNotNull(rule.editableRule("UTC")))
            return ui.editing as WorkflowEditSession.Rule
        }

        fun openRule(
            rule: WorkflowAutomationVariant1 = service.weeklyRule(),
        ): WorkflowAutomationVariant1 {
            service.setSingleRule(rule)
            showDirectory()
            selectAndRun(workflowId, Tab.Automations)
            return rule
        }
    }

    internal class Service : WorkflowOperations {
        var deleteRule: suspend (String) -> Unit = { error("Unexpected rule deletion") }
        var deleteFlow: suspend (String) -> Unit = { error("Unexpected workflow deletion") }
        var access: suspend (String) -> WorkflowAccess = { id ->
            val owner = id == detail.id && detail.canManage
            val viewer = WorkflowAccessOrganizationRole.VIEWER
            WorkflowAccess(WorkflowAccessVisibility.ORGANIZATION, viewer, owner, owner)
        }
        var share: suspend (UpdateWorkflowAccessRequest) -> WorkflowAccess = {
            error("Unexpected sharing change")
        }

        override suspend fun deleteWorkflow(id: String, beforeWrite: () -> Unit) {
            beforeWrite()
            deleteFlow(id)
        }

        override suspend fun deleteAutomation(id: String) = deleteRule(id)

        override suspend fun workflowAccess(id: String) = access(id)

        override suspend fun updateWorkflowAccess(
            id: String,
            request: UpdateWorkflowAccessRequest,
        ) = share(request)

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
        val runRequests = mutableListOf<String>()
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

        override suspend fun runAutomation(id: String): WorkflowRunResponse {
            runRequests += id
            return manualRun(id)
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

internal fun WorkflowEdit.Instructions.withInstruction(text: String) =
    copy(value = value.copy(instruction = text))

internal class WorkflowRuleStateTest : WorkflowModelTestFixture() {
    @Test
    fun returningWhileAPauseIsPendingCannotOverwriteItsReceipt() = workflowTest {
        val active = service.boundRule()
        var server = active
        service.chatRead = { listOf(server) }
        visitChat()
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
        showChat("one")
        server = active.paused()
        completeAndRun(receipt, rule.paused())
        assertFalse(checkNotNull(chatState.rules).single().enabled)
        release(response)
        assertFalse(checkNotNull(chatState.rules).single().enabled)
        assertEquals(listOf(rule.id to false), service.toggleRequests)
    }

    @Test
    fun oneReceiptCannotMoveUnconfirmedSiblingsIntoAnEmptyChat() = workflowTest {
        val active = service.weeklyRule().copy(chatThreadId = "one")
        val previous = listOf(active, active.copy(id = "sibling"))
        service.detail = service.detail.copy(automations = previous)
        service.rulesRead = { previous.map { service.automationItem(it) } }
        openWorkflow(tab = Tab.Automations)
        showDirectory(false)
        service.chatRead = { emptyList() }
        showChat("one")
        showChat("two")
        model.showChatAutomations(null)

        // The old chat was emptied. Only the edited rule has a confirmed new destination.
        holdManagementReads()
        openWorkflow(tab = Tab.Automations)
        val moved = active.paused().copy(chatThreadId = "two")
        service.toggle = { _, _ -> moved }
        toggleAndRun(active)
        showDirectory(false)
        model.showChatAutomations("one")
        assertEquals(emptyList<WorkflowAutomation>(), chatState.rules)
        model.showChatAutomations("two")
        assertEquals(listOf(moved), chatState.rules)
    }

    @Test
    fun aLostDeleteResponseUsesTheConfirmedListWithoutDeletingAgain() = workflowTest {
        val rule = openRule()
        var attempts = 0
        service.deleteRule = {
            attempts++
            service.detail = service.detail.copy(automations = emptyList())
            throw networkError()
        }
        act { model.deleteAutomation(WorkflowAutomationDeleteTarget(workflowId, rule)) }
        assertEquals(1, attempts)
        assertTrue(checkNotNull(automations).isEmpty())
        assertNull(rulesFor())
        assertNull(ui.issue)
        assertEquals(workflowId, ui.detail?.id)
    }

    @Test
    fun staleAutomationDeleteTargetRejectsScheduleAndTimezoneChangesUntilReconfirmed() =
        workflowTest {
            val weekly = service.boundRule()
            val sibling = weekly.copy(id = "sibling", schedule = cronSchedule("0 11 * * 5"))
            val otherWorkflow =
                service.summary.copy(
                    id = "b2222222-2222-4222-8222-222222222222",
                    name = "other-workflow",
                    displayName = "Other workflow",
                )
            val otherChatRule =
                weekly.copy(
                    id = "other-chat-rule",
                    chatThreadId = "two",
                    workflow =
                        ChatWorkflow(
                            otherWorkflow.id,
                            otherWorkflow.name,
                            otherWorkflow.displayName,
                            otherWorkflow.description,
                        ),
                )
            val deleted = mutableListOf<String>()
            service.deleteRule = { deleted += it }
            service.catalogRead = { listOf(service.summary, otherWorkflow) }

            val weeklyRule = weekly.copy(workflow = null)
            val siblingRule = sibling.copy(workflow = null)
            fun installRules(vararg rules: WorkflowAutomation) {
                val list = rules.toList()
                service.detail = service.detail.copy(automations = list)
                service.rulesRead = {
                    list.map { service.automationItem(it) } +
                        service.automationItem(otherChatRule.copy(workflow = null), otherWorkflow)
                }
            }
            installRules(weeklyRule, siblingRule)
            openWorkflow(tab = Tab.Automations)

            val staleWeekly = WorkflowAutomationDeleteTarget(workflowId, weeklyRule)
            val daily =
                weeklyRule.copy(
                    schedule = cronSchedule("0 18 * * *"),
                    scheduleSummary = "Daily at 18:00",
                )
            installRules(daily, siblingRule)
            act { model.realtimeChanged(resync = true) }
            assertEquals(listOf(daily, siblingRule), automations)
            assertFalse(model.deleteAutomation(staleWeekly))
            runCurrent()
            assertTrue(deleted.isEmpty())
            assertFalse(ui.writing)
            assertNull(ui.issue)

            val staleUtcDaily = WorkflowAutomationDeleteTarget(workflowId, daily)
            val nyDaily =
                daily.copy(
                    schedule =
                        WorkflowAutomationVariant1ScheduleVariant1(
                            WorkflowAutomationVariant1ScheduleVariant1Type.CRON,
                            "0 18 * * *",
                            "America/New_York",
                        ),
                )
            installRules(nyDaily, siblingRule)
            act { model.realtimeChanged(resync = true) }
            assertEquals(listOf(nyDaily, siblingRule), automations)
            assertFalse(model.deleteAutomation(staleUtcDaily))
            runCurrent()
            assertTrue(deleted.isEmpty())
            assertNull(ui.issue)

            showDirectory(false)
            service.chatRead = { threadId ->
                when (threadId) {
                    "one" -> listOf(nyDaily.copy(workflow = weekly.workflow), sibling)
                    "two" -> listOf(otherChatRule)
                    else -> emptyList()
                }
            }
            showChat("one")
            showChat("two")
            model.showChatAutomations(null)
            openWorkflow(tab = Tab.Automations)

            assertTrue(model.deleteAutomation(WorkflowAutomationDeleteTarget(workflowId, nyDaily)))
            runCurrent()
            assertEquals(listOf(weekly.id), deleted)
            assertEquals(listOf(siblingRule), automations)
            assertEquals(listOf(siblingRule), rulesFor())

            showDirectory(false)
            service.chatRead = { throw networkError() }
            model.showChatAutomations("one")
            assertEquals(listOf(siblingRule), chatState.rules)
            model.showChatAutomations("two")
            assertEquals(listOf(otherChatRule.copy(workflow = null)), chatState.rules)
        }

    @Test
    fun staleAutomationDeleteTargetRejectsEventSourceAndConditionChanges() = workflowTest {
        val deleted = mutableListOf<String>()
        service.deleteRule = { deleted += it }
        fun mailFrom(sender: String) =
            service
                .gmailRule(
                    WorkflowAutomationVariant3EventConfigMatch(
                        from = WorkflowAutomationVariant3EventConfigMatchFrom(contains = sender),
                    ),
                )
                .copy(id = "rule-1")
        fun labelRule(name: String, resolvedId: String? = null) =
            WorkflowAutomationVariant4(
                id = "rule-1",
                ownerUserId = service.summary.ownerUserId,
                enabled = true,
                chatThreadId = null,
                nextRunAt = null,
                lastRunAt = null,
                official = null,
                kind = WorkflowAutomationVariant4Kind.EVENT,
                eventType = WorkflowAutomationVariant4EventType.GMAIL_LABEL_APPLIED,
                eventConfig =
                    WorkflowAutomationVariant4EventConfig(
                        provider = WorkflowAutomationVariant4EventConfigProvider.GMAIL,
                        event = WorkflowAutomationVariant4EventConfigEvent.LABEL_APPLIED,
                        labelName = name,
                        resolvedLabelId = resolvedId,
                    ),
                schedule = JsonNull,
                scheduleSummary = JsonNull,
            )
        fun calendarCreated(calendarId: String) =
            WorkflowAutomationVariant11(
                id = "rule-1",
                ownerUserId = service.summary.ownerUserId,
                enabled = true,
                chatThreadId = null,
                nextRunAt = null,
                lastRunAt = null,
                official = null,
                kind = WorkflowAutomationVariant11Kind.EVENT,
                eventType = WorkflowAutomationVariant11EventType.GOOGLE_CALENDAR_EVENT_CREATED,
                eventConfig =
                    WorkflowAutomationVariant11EventConfig(
                        provider = WorkflowAutomationVariant11EventConfigProvider.GOOGLE_CALENDAR,
                        event = WorkflowAutomationVariant11EventConfigEvent.EVENT_CREATED,
                        calendarId = calendarId,
                    ),
                schedule = JsonNull,
                scheduleSummary = JsonNull,
            )
        fun calendarUpdated(calendarId: String) =
            WorkflowAutomationVariant12(
                id = "rule-1",
                ownerUserId = service.summary.ownerUserId,
                enabled = true,
                chatThreadId = null,
                nextRunAt = null,
                lastRunAt = null,
                official = null,
                kind = WorkflowAutomationVariant12Kind.EVENT,
                eventType = WorkflowAutomationVariant12EventType.GOOGLE_CALENDAR_EVENT_UPDATED,
                eventConfig =
                    WorkflowAutomationVariant12EventConfig(
                        provider = WorkflowAutomationVariant12EventConfigProvider.GOOGLE_CALENDAR,
                        event = WorkflowAutomationVariant12EventConfigEvent.EVENT_UPDATED,
                        calendarId = calendarId,
                    ),
                schedule = JsonNull,
                scheduleSummary = JsonNull,
            )

        val alice = mailFrom("alice@example.com")
        service.setSingleRule(alice)
        openWorkflow(tab = Tab.Automations)
        val staleGmail = WorkflowAutomationDeleteTarget(workflowId, alice)

        val bob = mailFrom("bob@example.com")
        service.setSingleRule(bob)
        act { model.realtimeChanged(resync = true) }
        assertFalse(model.deleteAutomation(staleGmail))
        runCurrent()

        val support = labelRule("Support")
        service.setSingleRule(support)
        act { model.realtimeChanged(resync = true) }
        val supportTarget = WorkflowAutomationDeleteTarget(workflowId, support)
        val resolvedSupport =
            labelRule("Support", resolvedId = "Label_123").copy(lastRunAt = WORKFLOW_TEST_DATE)
        assertEquals(supportTarget, WorkflowAutomationDeleteTarget(workflowId, resolvedSupport))

        val urgent = labelRule("Urgent", resolvedId = "Label_456")
        service.setSingleRule(urgent)
        act { model.realtimeChanged(resync = true) }
        assertFalse(model.deleteAutomation(supportTarget))
        runCurrent()

        val primaryCreated = calendarCreated("primary")
        service.setSingleRule(primaryCreated)
        act { model.realtimeChanged(resync = true) }
        val createdTarget = WorkflowAutomationDeleteTarget(workflowId, primaryCreated)

        val teamCreated = calendarCreated("team@group.calendar.google.com")
        service.setSingleRule(teamCreated)
        act { model.realtimeChanged(resync = true) }
        assertFalse(model.deleteAutomation(createdTarget))
        runCurrent()

        val primaryUpdated = calendarUpdated("primary")
        service.setSingleRule(primaryUpdated)
        act { model.realtimeChanged(resync = true) }
        assertFalse(model.deleteAutomation(createdTarget))
        runCurrent()
        assertTrue(deleted.isEmpty())
        assertNull(ui.issue)

        assertTrue(
            model.deleteAutomation(WorkflowAutomationDeleteTarget(workflowId, primaryUpdated)),
        )
        runCurrent()
        assertEquals(listOf("rule-1"), deleted)
        assertTrue(checkNotNull(automations).isEmpty())
    }

    @Test
    fun metadataOnlyUpdatesKeepDeleteUsableWhileExistingGuardsStillBlock() =
        workflowTestWithAuth { auth ->
            val weekly = service.weeklyRule()
            val sibling = weekly.copy(id = "sibling", schedule = cronSchedule("0 11 * * 5"))
            val deleted = mutableListOf<String>()
            val deleteGate = CompletableDeferred<Unit>()
            service.deleteRule = { id ->
                deleted += id
                if (id == weekly.id) deleteGate.await()
            }
            service.detail = service.detail.copy(automations = listOf(weekly, sibling))
            service.rulesRead = {
                listOf(service.automationItem(weekly), service.automationItem(sibling))
            }
            openWorkflow(tab = Tab.Automations)

            val weeklyTarget = WorkflowAutomationDeleteTarget(workflowId, weekly)
            val siblingTarget = WorkflowAutomationDeleteTarget(workflowId, sibling)
            val refreshedWeekly =
                weekly.copy(
                    lastRunAt = "2026-04-06T09:00:00.000Z",
                    nextRunAt = "2026-04-13T09:00:00.000Z",
                    scheduleSummary = "Every Monday at 09:00",
                    lastOccurrence =
                        WorkflowAutomationVariant1LastOccurrence(
                            "2026-04-06T09:00:00.000Z",
                            started = true,
                            WorkflowAutomationVariant1LastOccurrenceStatus.COMPLETED,
                        ),
                    lastRunTimeUnknown = false,
                )
            service.detail = service.detail.copy(automations = listOf(refreshedWeekly, sibling))
            service.rulesRead = {
                listOf(service.automationItem(refreshedWeekly), service.automationItem(sibling))
            }
            act { model.realtimeChanged(resync = true) }

            assertTrue(model.deleteAutomation(weeklyTarget))
            runCurrent()
            assertTrue(ui.writing)
            assertFalse(model.deleteAutomation(weeklyTarget))
            assertFalse(model.deleteAutomation(siblingTarget))
            release(deleteGate)
            assertEquals(listOf(weekly.id), deleted)
            assertEquals(listOf(sibling), automations)

            // Removed rule must issue zero deletes.
            assertFalse(model.deleteAutomation(weeklyTarget))
            runCurrent()
            assertEquals(listOf(weekly.id), deleted)
            assertNull(ui.issue)

            // Pending toggle readback keeps deletion blocked until settled.
            service.toggle = { _, _ -> throw networkError("Lost toggle") }
            val readback = service.holdDetail()
            toggleAndRun(sibling)
            assertDisablingToggle(sibling.id, WorkflowTogglePhase.Checking)
            assertFalse(model.deleteAutomation(siblingTarget))
            runCurrent()
            val pausedSibling = sibling.paused()
            completeAndRun(readback, service.detail.copy(automations = listOf(pausedSibling)))

            // Permission loss (system-managed rule or lost session) keeps deletion blocked.
            val managedSibling =
                pausedSibling.copy(
                    official =
                        WorkflowAutomationRuleOrigin(
                            "managed",
                            "0".repeat(64),
                            WorkflowAutomationRuleOriginReconciliationStatus.CURRENT,
                            true,
                            emptyList(),
                        ),
                )
            service.setSingleRule(managedSibling)
            service.detailRead = { service.detail }
            act { model.realtimeChanged(resync = true) }
            assertFalse(model.deleteAutomation(siblingTarget))
            runCurrent()

            service.setSingleRule(pausedSibling)
            act { model.realtimeChanged(resync = true) }
            auth.authorized = false
            assertFalse(model.deleteAutomation(siblingTarget))
            runCurrent()
            assertEquals(listOf(weekly.id), deleted)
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

        for (workflow in workflows) assertEquals(
            "rule-${workflow.id}",
            ui.rules?.get(workflow.id)?.single()?.id,
        )
    }

    @Test
    fun pauseDoesNotRenewAFullDetailOrChatRead() = workflowTest {
        val active = service.boundRule()
        service.chatRead = { listOf(active) }
        visitChat()
        val rule = openRule(active.copy(workflow = null))
        advance(590_000)
        service.toggle = { _, _ -> rule.paused() }
        toggleAndRun(rule)
        assertEquals(listOf(rule.paused()), automations)
        showDirectory(false)

        advance(10_001)
        model.showChatAutomations("one")
        assertNull(chatState.rules)
        model.showChatAutomations(null)
        val _ = service.holdDetail()
        openWorkflow(tab = Tab.Automations)
        assertNull(ui.detail)
    }
}

internal class WorkflowRunTargetTest : WorkflowModelTestFixture() {
    private fun WorkflowTestScope.leaveChatDuringRun(
        target: WorkflowAutomationVariant1,
        sibling: WorkflowAutomationVariant1? = null,
    ): CompletableDeferred<WorkflowRunResponse> {
        val receipt = CompletableDeferred<WorkflowRunResponse>()
        service.chatRead = { listOfNotNull(target, sibling) }
        service.manualRun = { receipt.await() }
        showChat("one")
        act { model.runChatAutomation("one", target.id) }
        model.showChatAutomations(null)
        return receipt
    }

    @Test
    fun runDeliveredToTheOpenChatSupersedesItsEarlierRead() = workflowTest {
        val target = service.boundRule()
        val receipt = leaveChatDuringRun(target)
        val earlier = CompletableDeferred<List<WorkflowAutomation>>()
        service.chatRead = { earlier.await() }
        showChat("two")

        val moved = target.copy(chatThreadId = "two")
        service.chatRead = { listOf(moved) }
        completeAndRun(receipt, WorkflowRunResponse("two", null))
        completeAndRun(earlier, emptyList())

        assertEquals(listOf(moved), chatState.rules)
        assertNull(chatState.outcome)
    }

    private fun WorkflowTestScope.deliverRunDuringChatRetry(
        target: WorkflowAutomationVariant1,
        read: suspend (String) -> List<WorkflowAutomation>,
    ) {
        val receipt = leaveChatDuringRun(target)
        service.chatRead = read
        showChat("two")
        advance(1_000)
        completeAndRun(receipt, WorkflowRunResponse("two", null))
    }

    @Test
    fun movedRunKeepsTheOpenChatsRetryDeadlineAndAttemptLimit() = workflowTest {
        val target = service.boundRule()
        val attempts = mutableListOf<Long>()
        deliverRunDuringChatRetry(target) {
            attempts += currentTime
            throw httpError(429, retryAfter = 9)
        }
        advance(26_000)

        assertEquals(listOf(0L, 9_000L, 18_000L), attempts)
        assertTrue(chatState.failure is WorkflowReadFailure.Failed)
        assertEquals(listOf(target.id), service.runRequests)
    }

    @Test
    fun aMovedRunWhileHiddenKeepsTheOpenChatsLastRetry() = workflowTest {
        val target = service.boundRule()
        val receipt = leaveChatDuringRun(target)
        val attempts = mutableListOf<Long>()
        service.chatRead = {
            attempts += currentTime
            throw httpError(429, retryAfter = 9)
        }
        showChat("two")
        advance(10_000)
        act { model.foregroundChanged(false) }
        advance(10_000)
        completeAndRun(receipt, WorkflowRunResponse("two", null))
        act {
            model.foregroundChanged(true)
            model.foregroundChanged(false)
        }
        advance(1_000)
        act { model.foregroundChanged(true) }
        advance(30_000)

        assertEquals(listOf(0L, 9_000L, 21_000L), attempts)
        assertTrue(chatState.failure is WorkflowReadFailure.Failed)
        assertEquals(listOf(target.id), service.runRequests)
    }

    @Test
    fun scheduledRetryPublishesTheMovedRule() = workflowTest {
        val target = service.boundRule()
        val moved = target.copy(chatThreadId = "two")
        val attempts = mutableListOf<Long>()
        deliverRunDuringChatRetry(target) {
            attempts += currentTime
            if (attempts.size == 1) throw httpError(429, retryAfter = 9)
            listOf(moved)
        }
        advance(8_000)

        assertEquals(listOf(0L, 9_000L), attempts)
        assertEquals(listOf(moved), chatState.rules)
        assertEquals(listOf(target.id), service.runRequests)
    }

    @Test
    fun switchingChatsAfterAMovedRunDoesNotInheritTheRetryDelay() = workflowTest {
        val target = service.boundRule()
        val other = target.copy(id = "other", chatThreadId = "three")
        deliverRunDuringChatRetry(target) { threadId ->
            if (threadId == "two") throw httpError(429, retryAfter = 9)
            listOf(other)
        }
        showChat("three")

        assertEquals(listOf(other), chatState.rules)
    }

    @Test
    fun lateDetailAndDirectoryCannotRestoreAMissingRunTarget() = workflowTest {
        val target = service.boundRule()
        val sibling = target.copy(id = "remaining")
        val previous = listOf(target, sibling).map { it.copy(workflow = null) }
        val receipt = leaveChatDuringRun(target, sibling)
        val detail = service.holdDetail()
        val directory = service.holdRules()
        openWorkflow(tab = Tab.Automations)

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

        awaitFailedChatRefresh()
        assertEquals(remaining, chatState.rules)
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
        awaitFailedChatRefresh()
        assertEquals(emptyList<WorkflowAutomation>(), chatState.rules)
    }
}

internal class ChatAutomationsModelTest : WorkflowModelTestFixture() {
    @Test
    fun confirmedPauseSurvivesAFailedRefreshWhenReturningFromManagement() = workflowTest {
        val rule = service.boundRule()
        service.chatRead = { listOf(rule) }
        visitChat()
        val active = openRule(rule.copy(workflow = null))
        service.toggle = { _, _ -> active.paused() }
        toggleAndRun(active)
        reopenChatOffline()
        assertFalse(checkNotNull(chatState.rules).single().enabled)
        advance(6_001)
        assertFalse(checkNotNull(chatState.rules).single().enabled)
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
        showChat("one")
        assertEquals(emptyList<WorkflowAutomation>(), chatState.rules)
        model.showChatAutomations(null)

        val added = service.weeklyRule().paused().copy(chatThreadId = "one")
        service.createRule = { _, _ -> added }
        openWorkflow(tab = Tab.Automations)
        editAndSave(WorkflowEdit.Rule(id = null, original = RuleFields(ScheduleFields("UTC"))))
        assertEquals(added.id, ui.savedRuleId)
        reopenChatOffline()
        assertEquals(listOf(added), chatState.rules)
        advance(6_001)
        assertEquals(listOf(added), chatState.rules)
        assertEquals(workflowId, chatState.groups?.keys?.single()?.id)
    }

    @Test
    fun lateDirectoryResultCannotRestoreAGroupRevokedByTheFirstCatalogRead() = workflowTest {
        val rule = service.boundRule()
        service.chatRead = { listOf(rule) }
        visitChat()

        val catalog = service.holdCatalog()
        val directory = service.holdRules()
        showDirectory()
        completeAndRun(catalog, emptyList())
        completeAndRun(directory, listOf(service.automationItem(rule.copy(workflow = null))))
        showDirectory(false)

        model.showChatAutomations("one")
        assertEquals(emptyList<WorkflowAutomation>(), chatState.rules)
    }

    @Test
    fun laterCatalogUpdatesChatHeadingsAndDropsRevokedDirectoryRules() = workflowTest {
        service.chatRead = { emptyList() }
        visitChat()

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
        val groups = checkNotNull(chatState.groups)
        assertEquals(renamed.displayName, groups.keys.single().displayName)
        assertEquals(listOf(rule), groups.values.single())
    }

    @Test
    fun catalogDuringFirstChatReadFiltersHiddenOwnersAndKeepsSystemRules() = workflowTest {
        val stale = CompletableDeferred<List<WorkflowAutomation>>()
        service.chatRead = { stale.await() }
        showChat("one")
        service.catalogRead = { emptyList() }
        openSearch()

        val system = service.systemRule()
        completeAndRun(stale, listOf(service.boundRule(), system))
        assertEquals(listOf(system), chatState.rules)
    }

    @Test
    fun firstCatalogReadRemovesRevokedChatGroupsDespiteAnOlderRefresh() = workflowTest {
        val system = service.systemRule()
        val initial = listOf(service.boundRule(), system)
        service.chatRead = { initial }
        showChat("one")
        val stale = CompletableDeferred<List<WorkflowAutomation>>()
        service.chatRead = { stale.await() }
        act { model.invalidateChatAutomations("one") }
        service.chatRead = { throw networkError() }
        service.catalogRead = { emptyList() }
        openSearch()
        assertEquals(listOf(system), chatState.rules)
        val _ = stale.complete(initial)
        advance(6_001)
        assertEquals(listOf(system), chatState.rules)
        model.showChatAutomations(null)
        model.showChatAutomations("one")
        assertEquals(listOf(system), chatState.rules)
    }

    @Test
    fun runDeliveredElsewhereRemovesItsWorkflowEvenAfterLeavingTheChat() = workflowTest {
        val rule = service.boundRule()
        val system = service.systemRule()
        val receipt = CompletableDeferred<WorkflowRunResponse>()
        service.chatRead = { listOf(rule, rule.copy(id = "sibling"), system) }
        service.manualRun = { receipt.await() }
        showChat("one")
        act { model.runChatAutomation("one", rule.id) }
        model.showChatAutomations(null)
        completeAndRun(receipt, WorkflowRunResponse("two", null))
        service.chatRead = { throw networkError() }
        model.showChatAutomations("one")
        assertEquals(listOf(system), chatState.rules)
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
        act { model.runChatAutomation("one", rule.id) }
        assertFalse(submitted)
        model.forgetChatAutomations("one")
        assertNull(chatState.rules)
        model.showChatAutomations(null)
        model.showChatAutomations("one")
        assertNull(chatState.rules)
    }

    @Test
    fun chatResyncKeepsTheOriginalRetryAfterAndLoadingDeadline() = workflowTest {
        var reads = 0
        val rule = service.boundRule()
        service.chatRead = {
            if (++reads == 1) throw httpError(429, retryAfter = 8)
            listOf(rule)
        }
        showChat("one")
        val started = checkNotNull(chatState.startedAt)
        advance(1_000)
        act { model.realtimeChanged(resync = true) }
        advance(6_999)
        assertSame(started, chatState.startedAt)
        assertEquals(1, reads)
        advance(1)
        assertEquals(2, reads)
        assertEquals(listOf(rule), chatState.rules)
        assertNull(chatState.startedAt)
    }

    @Test
    fun resumingChatStartsANewLoadingDeadline() = workflowTest {
        service.chatRead = { awaitCancellation() }
        showChat("one")
        val first = checkNotNull(chatState.startedAt)
        act { model.foregroundChanged(false) }
        assertNull(chatState.startedAt)
        advance(1_000)
        act { model.foregroundChanged(true) }
        assertNotSame(first, checkNotNull(chatState.startedAt))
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
        act { model.invalidateChatAutomations("one") }
        assertEquals(WorkflowReadFailure.Unavailable, state.value.failure)
        assertNull(state.value.rules)
        model.showChatAutomations(null)
        model.showChatAutomations("one")
        assertNull(state.value.rules)
    }

    @Test
    fun rejectedRunsKeepReadableRulesAndFailuresTakePriorityOverQueueReceipts() = workflowTest {
        val first = service.boundRule()
        val second = first.copy(id = "second")
        val rules = listOf(first, second, first.copy(id = "third"))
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
        val first = checkNotNull(chatState.outcome)
        assertEquals(ChatRunOutcome.Unconfirmed, first.value)
        act { model.runChatAutomation("one", rule.id) }
        assertEquals(2, attempts)
        assertEquals(first, chatState.outcome)
        model.clearChatRunOutcome(first)
        assertEquals(ChatRunOutcome.Rejected, chatState.outcome?.value)
    }
}

internal class WorkflowModelTest : WorkflowModelTestFixture() {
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

        selectAndRun(first.id, Tab.Automations)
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
}

internal class WorkflowWriteModelTest : WorkflowModelTestFixture() {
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
    fun uncertainCreationIgnoresAnotherSaveFromTheSameEditor() {
        val failures =
            listOf(
                networkError("Lost response"),
                ApiFailure.Network(SocketTimeoutException()),
                httpError(408),
                httpError(503),
            )
        for (error in failures) workflowTest {
            openWorkflow()
            service.createRule = { _, _ -> throw error }
            val editor = WorkflowEdit.Rule(id = null, original = RuleFields(ScheduleFields("UTC")))
            editAndSave(editor)

            assertEquals(error.toString(), WorkflowWriteFailure.UncertainCreate, ui.issue?.failure)
            assertFalse(checkNotNull(ui.issue).confirmedFailure)
            assertEquals(editor, ui.editor)
            assertFalse(WorkflowEditStatus(ui, checkNotNull(ui.editing)).canSave)
            assertEquals(2, service.detailReads)
            assertEquals(1, service.catalogReads)
            assertEquals(1, service.ruleReads)
            assertEquals(1, service.connectionReads)
            saveAndRun(editor)
            assertEquals(1, service.createAttempts)
        }
    }

    @Test
    fun rejectedCreationKeepsTheDraftForAnExplicitRetry() {
        val failures =
            listOf(
                ApiFailure.Network(UnknownHostException()) to WorkflowWriteFailure.Network,
                httpError(400) to WorkflowWriteFailure.Failed,
                httpError(409) to WorkflowWriteFailure.Failed,
                httpError(429) to WorkflowWriteFailure.Failed,
            )
        for ((error, failure) in failures) workflowTest {
            openWorkflow()
            service.createRule = { _, _ -> throw error }
            val original = RuleFields(ScheduleFields("UTC"))
            val weekly = ScheduleFields("UTC", RuleFrequency.Weekly, weeklyDays = setOf(1))
            val editor = WorkflowEdit.Rule(id = null, original = original).withSchedule(weekly)
            editAndSave(editor)

            assertEquals(error.toString(), failure, ui.issue?.failure)
            assertTrue(checkNotNull(ui.issue).confirmedFailure)
            assertEquals(editor, ui.editor)
            assertTrue(WorkflowEditStatus(ui, checkNotNull(ui.editing)).canSave)
            assertEquals(1, service.createAttempts)

            val created = service.weeklyRule().paused()
            service.createRule = { _, _ -> created }
            saveAndRun(editor)
            assertEquals(2, service.createAttempts)
            assertEquals(created.id, ui.savedRuleId)
        }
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
    fun unauthorizedReadsAndWritesEvictWorkflowSnapshotsAndReportAfterDeselect() =
        workflowTestWithAuth { auth ->
            val rule = service.weeklyRule()
            service.setSingleRule(rule, connections = setOf("gmail"))
            openDetail(workflowId, Tab.Automations)
            assertSnapshots(present = true)
            model.searchVisibilityChanged(true)
            service.rulesRead = { throw httpError(401) }
            model.select(null)
            reforeground()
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
            selectAndRun(workflowId, Tab.Automations)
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
            selectAndRun(workflowId, Tab.Automations)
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
            selectAndRun(workflowId, Tab.Automations)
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
            openDetail(workflowId, Tab.Automations)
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
    fun directoryRules403EvictsDirectoryOnlyRulesWithoutCorruptingDetailOrChats() = workflowTest {
        val openSummary = service.summary
        val cachedSummary =
            openSummary.copy(
                id = "b2222222-2222-4222-8222-222222222222",
                name = "cached-workflow",
                displayName = "Cached workflow",
            )
        val newId = "c3333333-3333-4333-8333-333333333333"
        val directoryOnlySummary =
            openSummary.copy(id = newId, name = "directory-only", displayName = "Directory only")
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
        openDetail(cachedSummary.id, Tab.Automations)
        selectAndRun(openSummary.id, Tab.Automations)
        assertEquals(listOf(openRule), automations)
        assertEquals(listOf(directoryOnlyRule), ui.rules?.get(directoryOnlySummary.id))

        val heldRules = service.holdRules()
        val readsBefore403 = service.ruleReads
        selectAndRun(null)
        selectAndRun(openSummary.id, Tab.Automations)
        selectAndRun(null)
        selectAndRun(openSummary.id, Tab.Automations)
        failAndRun(heldRules, httpError(403))

        assertEquals(readsBefore403 + 1, service.ruleReads)
        assertNull(ui.rules)
        assertEquals(WorkflowReadFailure.Unavailable, ui.rulesFailure)
        assertEquals(listOf(openRule), automations)

        val _ = service.holdDetail()
        model.select(cachedSummary.id, Tab.Automations)
        assertEquals(listOf(cachedRule), automations)

        service.chatRead = { CompletableDeferred<List<WorkflowAutomation>>().await() }
        model.showChatAutomations("cached-chat")
        assertEquals(listOf(chatRule.copy(workflow = null)), chatState.rules)

        val store = WorkflowRuleStore(8, monotonicTimeSource { currentTime })
        store.replaceChat("cached-chat", listOf(chatRule), WorkflowRuleOwners(start = 0))
        store.replaceDirectory(
            listOf(
                service.automationItem(openRule, openSummary),
                service.automationItem(cachedRule, cachedSummary),
                service.automationItem(directoryOnlyRule, directoryOnlySummary),
                service.automationItem(chatRule.copy(workflow = null), chatSummary),
            ),
            WorkflowRuleOwners(start = 0),
        )
        store.prune(directoryLoaded = false) { id ->
            id == openSummary.id || id == cachedSummary.id
        }
        assertEquals(listOf(openRule), store.forWorkflow(openSummary.id))
        assertEquals(listOf(cachedRule), store.forWorkflow(cachedSummary.id))
        assertEquals(emptyList<WorkflowAutomation>(), store.forWorkflow(directoryOnlySummary.id))
        val expectedList = listOf(chatRule.copy(workflow = null))
        assertEquals(expectedList, store.cachedChat("cached-chat", emptySet())?.values?.flatten())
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
            openDetail(workflowId, Tab.Instructions)
            val readStart = checkNotNull(ui.detailReadStart)
            selectAndRun(workflowId, Tab.Automations)
            assertEquals(1, service.detailReads)

            failAndRun(firstDetail, httpError(400))
            assertEquals(2, service.detailReads)
            assertNull(ui.detailFailure)
            assertSame(readStart, ui.detailReadStart)

            completeAndRun(secondDetail, service.detail.copy(displayName = "Coalesced detail"))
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
                    selectAndRun(workflowId, Tab.Instructions)
                } else {
                    model.visibilityChanged(false, retainCurrentVisit = true)
                    act { model.visibilityChanged(true, retainCurrentVisit = true) }
                }
                val otherTab = if (ui.detail != null) Tab.Instructions else Tab.Automations
                selectAndRun(workflowId, otherTab)
                val tab = if (otherTab == Tab.Automations) Tab.Instructions else Tab.Automations
                selectAndRun(workflowId, tab)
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
}
