package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.CanonicalOptional.Absent
import ai.okou.android.api.generated.CanonicalOptional.Present
import ai.okou.android.api.generated.ProjectEventsEventsItemKind.*
import ai.okou.android.api.generated.SetThreadModelRequestCodexServiceTier as Tier
import ai.okou.android.api.generated.SetThreadModelRequestReasoningEffort as Effort
import ai.okou.android.feature.chatlist.R
import java.net.SocketTimeoutException
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

private fun httpFail(code: Int, retryAfter: Long? = null): Nothing =
    throw ApiFailure.Http(code, null, null, retryAfter)

private fun TestScope.release(g: CompletableDeferred<Unit>) = runStep { g.complete(Unit) }

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class ProjectMutationIsolationModelTest : ChatListTestFixture() {
    private val projectB = "22222222-2222-4222-8222-222222222222"
    private val projectC = "33333333-3333-4333-8333-333333333333"

    private inner class Env(
        val scope: TestScope,
        val service: ProjectService,
        val model: ChatListModel,
    ) {
        fun st() = model.uiState.value

        fun list() = st().projectList

        fun projectIds() = st().projects.map { it.id }

        fun project(id: String) = st().projects.single { it.id == id }

        fun threadProject(id: String) = st().threads.single { it.id == id }.projectId

        fun confirmedProject(id: String) = st().confirmedThreads.single { it.id == id }.projectId

        fun canMove(id: String) =
            ChatRowAction.MoveProject in st().rowActions(st().threads.single { it.id == id })

        fun delete(vararg ids: String) {
            ids.forEach(model::deleteProject)
            scope.runCurrent()
        }

        fun release(g: CompletableDeferred<Unit>) = scope.release(g)

        fun refreshMeta() {
            model.refreshMetadata()
            scope.runCurrent()
        }

        fun runCurrent() = scope.runCurrent()

        inline fun runStep(action: () -> Unit) = scope.runStep(action)
    }

    private fun projectTest(
        service: ProjectService = ProjectService(),
        wrapped: ChatListService = service,
        block: suspend Env.() -> Unit,
    ) = runTest { withRefreshedModel(wrapped) { Env(this, service, it).block() } }

    private inner class ProjectService : Service() {
        private val names =
            linkedMapOf(CHAT_PROJECT to "Research", projectB to "Operations", projectC to "Archive")
        private val projectTail = mutableListOf<ProjectEventsEventsItem>()
        private val chatTail =
            mutableListOf(
                17L to chatEventWire(extra = ""","projectId":"$projectB""""),
                18L to
                    chatEventWire(
                        "77777777-7777-4777-8777-777777777777",
                        18,
                        CHAT_IN_PROJECT,
                        extra = ""","projectId":"$CHAT_PROJECT"""",
                    ),
            )
        val deletes = mutableListOf<Pair<String, String>>()
        val renames = mutableListOf<Pair<String, String>>()
        val reorders = mutableListOf<Pair<String, ReorderProjectRequest>>()
        var beforeChats: suspend () -> Unit = {}
        var beforeRename: suspend () -> Unit = {}
        var deleteResponse: suspend (String, String) -> Unit = { id, ev -> publishDeletion(id, ev) }
        var reorderResponse: suspend (String, ReorderProjectRequest) -> Unit = { _, _ ->
            error("Unexpected reorder")
        }
        var archiveResponse: suspend (String, Boolean, String) -> Unit = { _, _, _ ->
            error("Unexpected archive")
        }

        fun deletedIds() = deletes.map { it.first }

        override suspend fun projectSnapshot() =
            ProjectSnapshotVariant1(
                names.entries.mapIndexed { i, (id, name) ->
                    ProjectSnapshotVariant1ProjectsItem(
                        id,
                        name,
                        CHAT_DATE,
                        CHAT_DATE,
                        sortOrder = "a$i",
                        archived = false,
                    )
                },
                null,
                0,
            )

        override suspend fun projectEvents(since: Long) =
            ProjectEvents(projectTail.filter { it.seqId > since }, false)

        override suspend fun chatEvents(since: Long?): ChatEvents {
            beforeChats()
            return page(chatTail.filter { it.first > (since ?: 0) }.map { it.second })
        }

        override suspend fun deleteProject(projectId: String, eventId: String) {
            deletes += projectId to eventId
            deleteResponse(projectId, eventId)
        }

        override suspend fun renameProject(
            projectId: String,
            name: String,
            eventId: String,
        ): ConfirmedProject {
            renames += projectId to eventId
            beforeRename()
            publishProject(projectId, eventId, RENAMED, name)
            return ConfirmedProject(
                projectId,
                name,
                CHAT_DATE,
                CHAT_DATE,
                "a${names.keys.indexOf(projectId)}",
                archived = false,
            )
        }

        override suspend fun reorderProject(projectId: String, request: ReorderProjectRequest) {
            reorders += projectId to request
            reorderResponse(projectId, request)
        }

        override suspend fun setProjectArchived(
            projectId: String,
            archived: Boolean,
            eventId: String,
        ) = archiveResponse(projectId, archived, eventId)

        fun publishProject(
            projectId: String,
            eventId: String,
            kind: ProjectEventsEventsItemKind,
            name: String? = null,
            sortOrder: String? = null,
            archived: Boolean? = null,
        ) {
            projectTail +=
                projectEvent(
                    kind,
                    name,
                    eventId,
                    projectTail.size + 1L,
                    projectId,
                    archived,
                    CHAT_DATE.takeIf { archived == true },
                    sortOrder,
                )
        }

        fun publishDeletion(projectId: String, eventId: String, detachChildren: Boolean = true) {
            publishProject(projectId, eventId, DELETED)
            if (detachChildren) {
                when (projectId) {
                    CHAT_PROJECT -> detachChild(CHAT_IN_PROJECT)
                    projectB -> detachChild(CHAT_PERSONAL)
                }
            }
        }

        fun detachChild(threadId: String) {
            val seq = chatTail.last().first + 1
            chatTail +=
                seq to
                    chatEventWire(
                        UUID.randomUUID().toString(),
                        seq,
                        threadId,
                        "project_updated",
                        ""","projectId":null""",
                    )
        }
    }

    @Test
    fun rejectionAndRetryKeepOtherDeletionAttemptsAndFeedbackIsolated() = projectTest {
        val first = gate()
        val rejected = gate()
        val retry = gate()
        var secondAttempts = 0
        service.deleteResponse = { id, ev ->
            when {
                id == CHAT_PROJECT -> {
                    first.await()
                    httpFail(409)
                }
                secondAttempts++ == 0 -> {
                    rejected.await()
                    httpFail(409)
                }
                else -> {
                    retry.await()
                    service.publishDeletion(id, ev)
                }
            }
        }
        delete(CHAT_PROJECT, projectB)
        val original = list().pendingDeletes
        assertFalse(canMove(CHAT_IN_PROJECT))
        assertFalse(canMove(CHAT_PERSONAL))
        release(rejected)
        assertEquals(setOf(CHAT_PROJECT), list().pendingDeletes.keys)
        assertEquals(projectB, list().deleteFeedback.single().projectId)
        assertEquals(projectB, threadProject(CHAT_PERSONAL))
        assertNull(threadProject(CHAT_IN_PROJECT))
        assertTrue(canMove(CHAT_PERSONAL))
        assertFalse(canMove(CHAT_IN_PROJECT))

        delete(CHAT_PROJECT, projectB)
        val newer = checkNotNull(list().pendingDeletes[projectB])
        assertNotEquals(original[projectB], newer)
        assertEquals(original[CHAT_PROJECT], list().pendingDeletes[CHAT_PROJECT])
        assertEquals(3, service.deletes.size)
        assertTrue(list().deleteFeedback.isEmpty())

        release(first)
        val firstFailure = list().deleteFeedback.single()
        assertEquals(CHAT_PROJECT, firstFailure.projectId)
        assertEquals(original[CHAT_PROJECT], firstFailure.eventId)
        assertEquals(mapOf(projectB to newer), list().pendingDeletes)
        assertEquals(CHAT_PROJECT, threadProject(CHAT_IN_PROJECT))
        assertTrue(st().projects.none { it.id == projectB })
        assertTrue(canMove(CHAT_IN_PROJECT))
        assertFalse(canMove(CHAT_PERSONAL))

        release(retry)
        assertTrue(list().pendingDeletes.isEmpty())
        assertEquals(listOf(firstFailure), list().deleteFeedback)
        assertNull(confirmedProject(CHAT_PERSONAL))
        assertTrue(canMove(CHAT_PERSONAL))
    }

    @Test
    fun inboxRowActionsSkipConfirmedMembershipUntilManagingAChat() {
        val rows = List(18_000) { testConfirmedChat("chat-$it") }
        val child = rows.last().copy(projectId = CHAT_PROJECT)
        val confirmed = CountingThreads(rows.dropLast(1) + child)
        val projects = ProjectListUiState(source = ChatListSource.Network)
        val group = ChatListGroup(null, rows)
        val state =
            ChatListUiState(
                threads = rows,
                confirmedThreads = confirmed,
                source = ChatListSource.Network,
                projectList = projects,
            )
        val full = state.rowActions(rows.last(), group, rows.lastIndex)
        assertTrue(ChatRowAction.MoveProject in full)
        assertEquals(0, confirmed.reads)
        val expected = full - ChatRowAction.MoveProject

        for (deleting in
            listOf(
                projects.copy(pendingDeletes = mapOf(CHAT_PROJECT to "delete")),
                projects.copy(confirmedDeleteIds = setOf(CHAT_PROJECT)),
            )) {
            val detached = state.copy(projectList = deleting)
            confirmed.reset()
            for (index in rows.size - 100 until rows.size) {
                val actions =
                    detached.rowActions(rows[index], group, index, includeProjectMove = false)
                assertEquals(expected, actions)
            }
            assertEquals(0, confirmed.reads)
            assertFalse(ChatRowAction.MoveProject in detached.rowActions(rows.last()))
            assertTrue(ChatRowAction.MoveProject in detached.rowActions(rows.first()))
        }
    }

    @Test
    fun archiveAllowsUnrelatedDeletesAndRetainsItsLockAfterEarlyFeedConfirmation() = projectTest {
        val deletion = gate()
        val archive = gate()
        service.deleteResponse = { id, ev ->
            if (id == CHAT_PROJECT) deletion.await()
            service.publishDeletion(id, ev)
        }
        service.archiveResponse = { id, archived, ev ->
            service.publishProject(id, ev, RENAMED, "Operations", archived = archived)
            archive.await()
        }
        delete(CHAT_PROJECT)
        assertTrue(model.setProjectArchived(projectB, true))
        runCurrent()
        refreshMeta()
        assertEquals(true, project(projectB).archived)
        assertFalse(model.setProjectArchived(projectC, true))
        assertNull(model.renameProject(projectB, "Blocked"))
        delete(projectB, projectC)
        assertEquals(listOf(CHAT_PROJECT, projectC), service.deletedIds())

        release(deletion)
        assertTrue(list().pendingDeletes.isEmpty())
        assertEquals(setOf(projectB), list().organizingProjectIds)
        release(archive)
        delete(projectB)
        assertEquals(listOf(CHAT_PROJECT, projectC, projectB), service.deletedIds())
        assertTrue(st().projects.isEmpty())
    }

    @Test
    fun aSingleRenameKeepsItsProjectProtectedWhileOtherProjectsDelete() = projectTest {
        val rename = gate()
        service.beforeRename = { rename.await() }
        assertNotNull(model.renameProject(projectB, "Planning"))
        runCurrent()
        assertNull(model.renameProject(projectC, "Not yet"))
        assertFalse(model.stepProject(CHAT_PROJECT, up = false))
        delete(projectB, CHAT_PROJECT, projectC)
        assertEquals(listOf(projectB), service.renames.map { it.first })
        assertEquals(listOf(CHAT_PROJECT, projectC), service.deletedIds())
        assertEquals(projectB, st().renamingProjectId)
        assertEquals("Operations", st().projects.single().name)

        release(rename)
        assertNull(st().renamingProjectId)
        assertEquals("Planning", st().projects.single().name)
        assertTrue(list().deleteFeedback.isEmpty())
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class ConversationModelEditTest : ChatListTestFixture() {
    private fun ConfirmedChat.effortOf(model: String) = modelSettings?.get(model)?.effort?.name

    private fun modelEditTest(
        write: suspend (SetThreadModelRequest) -> Unit = {},
        block: suspend TestScope.(ModelService, ChatListModel) -> Unit,
    ) = runTest {
        val service = ModelService(write)
        withRefreshedModel(service) { model -> block(service, model) }
    }

    private fun ChatListModel.selectModel(
        model: String,
        threadId: String = CHAT_PERSONAL,
        supportedEfforts: List<Effort> = Effort.entries,
    ) = selectConversationModel(threadId, model, supportedEfforts)

    private fun ChatListModel.editModel(
        model: String,
        effort: Effort? = null,
        fast: Boolean? = null,
    ) = saveConversationModel(CHAT_PERSONAL, model, effort, fast)

    private fun ChatListModel.dismissSingleSaveFailure(expected: Int) {
        val failure = checkNotNull(edits).failures.single()
        assertEquals(expected, failure.value)
        dismissConversationModelFailure(CHAT_PERSONAL, failure)
    }

    @Test
    fun replacementSnapshotCanAdvancePastAnAcknowledgedModelWrite() =
        modelEditTest { service, model ->
            runStep { model.selectModel("first-model") }
            assertEquals("first-model", model.confirmedChat.selectedModel)
            val url = "https://example.test/chat-archive"
            service.snapshot = ChatSnapshotVariant1(url, 60L, UUID.randomUUID().toString(), 30L)
            service.archive =
                ChatArchive(listOf(model.confirmedChat.copy(selectedModel = "from-snapshot")))
            service.listRead = { page(emptyList()) }

            refreshList(model)

            assertEquals("from-snapshot", model.confirmedChat.selectedModel)
            assertNull(model.edits)
        }

    @Test
    fun unknownWriteDropsDependentEffortAndKeepsLaterValidChoices() {
        val loseResponse = gate()
        modelEditTest({ request ->
            if (request.model == "lost-model") {
                loseResponse.await()
                throw ApiFailure.Network(SocketTimeoutException())
            }
        }) { service, model ->
            val initialReads = service.reads
            model.selectModel("lost-model")
            model.editModel("lost-model", effort = Effort.HIGH)
            model.selectModel("next-model")
            runStep { model.editModel("next-model", effort = Effort.MEDIUM) }
            assertEquals(listOf("lost-model"), service.models)
            assertEquals("next-model", model.displayedChat.selectedModel)
            assertEquals("MEDIUM", model.displayedChat.effortOf("next-model"))

            release(loseResponse)
            assertEquals(listOf("lost-model", "next-model", "next-model"), service.models)
            assertEquals(initialReads, service.reads)
            assertEquals("next-model", model.confirmedChat.selectedModel)
            assertEquals("MEDIUM", model.confirmedChat.effortOf("next-model"))
            assertTrue(checkNotNull(model.edits).pending.isEmpty())
            model.dismissSingleSaveFailure(R.string.chat_model_save_unconfirmed)
            assertNull(model.edits)
        }
    }

    private fun withHighInFlight(
        loseHighResponse: Boolean = false,
        holdB: CompletableDeferred<Unit>? = null,
        block: TestScope.(ModelService, ChatListModel, CompletableDeferred<Unit>) -> Unit,
    ) {
        val holdHigh = gate()
        modelEditTest({ request ->
            if (request.model == "b") holdB?.await()
            if (request.reasoningEffort == Effort.HIGH) {
                holdHigh.await()
                if (loseHighResponse) throw ApiFailure.Network(SocketTimeoutException())
            }
        }) { service, model ->
            runStep { model.selectModel("a") }
            runStep { model.editModel("a", Effort.MEDIUM) }
            service.requests.clear()

            runStep { model.editModel("a", Effort.HIGH) }
            assertEquals(Effort.HIGH, service.requests.single().reasoningEffort)
            block(service, model, holdHigh)
        }
    }

    @Test
    fun switchingAwayAndBackPreservesTheQueuedEffort() = withHighInFlight { service, model, high ->
        model.editModel("a", Effort.MEDIUM)
        model.selectModel("b")
        assertNull(model.displayedChat.effortOf("b"))
        model.selectModel("a")
        assertEquals("a", model.displayedChat.selectedModel)
        assertEquals("MEDIUM", model.displayedChat.effortOf("a"))

        release(high)
        assertEquals(listOf("a", "a"), service.models)
        assertEquals(Effort.MEDIUM, service.requests.last().reasoningEffort)
        assertEquals(Present(null), service.requests.last().codexServiceTier)
        assertEquals("a", model.confirmedChat.selectedModel)
        assertEquals("MEDIUM", model.confirmedChat.effortOf("a"))
        assertNull(model.edits)
    }

    @Test
    fun returningAfterAnUncertainWriteExplicitlyRestoresTheQueuedEffort() {
        fun checkReturn(chooseBeforeSwitch: Boolean) =
            withHighInFlight(loseHighResponse = true) { service, model, high ->
                if (chooseBeforeSwitch) model.editModel("a", Effort.MEDIUM)
                model.selectModel("b")
                model.selectModel("a")
                if (!chooseBeforeSwitch) model.editModel("a", Effort.MEDIUM)
                assertEquals("MEDIUM", model.displayedChat.effortOf("a"))
                release(high)

                // A return without an effort only confirms the model and Standard speed.
                val efforts =
                    if (chooseBeforeSwitch) listOf(Effort.HIGH, Effort.MEDIUM)
                    else listOf(Effort.HIGH, null, Effort.MEDIUM)
                assertEquals(efforts, service.requests.map { it.reasoningEffort })
                assertTrue(service.models.all { it == "a" })
                assertEquals("MEDIUM", model.confirmedChat.effortOf("a"))
                model.dismissSingleSaveFailure(R.string.chat_model_save_unconfirmed)
                assertNull(model.edits)
            }

        checkReturn(chooseBeforeSwitch = true)
        checkReturn(chooseBeforeSwitch = false)
    }

    @Test
    fun aNewerEffortReplacesTheRestoredChoiceBeforeDispatch() =
        withHighInFlight { service, model, high ->
            model.editModel("a", Effort.MEDIUM)
            model.selectModel("b")
            model.selectModel("a")
            model.editModel("a", Effort.LOW)
            assertEquals("LOW", model.displayedChat.effortOf("a"))

            release(high)
            assertEquals(listOf("a", "a"), service.models)
            assertEquals(Effort.LOW, service.requests.last().reasoningEffort)
            assertEquals("LOW", model.confirmedChat.effortOf("a"))
            assertNull(model.edits)
        }

    @Test
    fun returningDuringBackoffDoesNotRetryAnUnsupportedEffort() {
        modelEditTest({ request ->
            if (request.reasoningEffort == Effort.MEDIUM) httpFail(429, 10L)
        }) { service, model ->
            runStep { model.selectModel("a") }
            runStep { model.editModel("a", Effort.HIGH) }
            service.requests.clear()
            runStep { model.editModel("a", Effort.MEDIUM) }

            model.selectModel("b")
            runStep { model.selectModel("a", supportedEfforts = listOf(Effort.HIGH)) }

            assertEquals(Effort.MEDIUM, service.requests.single().reasoningEffort)
            assertEquals("HIGH", model.confirmedChat.effortOf("a"))
            assertNull(model.edits)
        }
    }

    @Test
    fun revertingDuringThrottledRetrySettlesWithoutExtraWriteButConvergesAfterUncertainWrite() {
        var holdUncertain: CompletableDeferred<Unit>? = null
        modelEditTest({ request ->
            if (request.codexServiceTier == Present(Tier.FAST)) {
                val hold = holdUncertain ?: httpFail(429, 10L)
                hold.await()
                throw ApiFailure.Network(SocketTimeoutException())
            }
        }) { service, model ->
            runStep { model.selectModel("gpt-test") }
            service.requests.clear()

            // Toggle Fast on -> 429 backoff -> toggle back to Standard -> settles silently.
            runStep { model.editModel("gpt-test", fast = true) }
            assertEquals(1, service.requests.size)

            runStep { model.editModel("gpt-test", fast = false) }
            advanceTimeBy(10_000L)
            runCurrent()
            assertEquals(1, service.requests.size)
            assertAllNull(model.confirmedChat.serviceTier, model.edits)

            fun checkTimeout(changeEffort: Boolean) {
                service.requests.clear()
                val hold = gate()
                holdUncertain = hold
                runStep { model.editModel("gpt-test", fast = true) }
                if (changeEffort) model.editModel("gpt-test", Effort.LOW)
                model.editModel("gpt-test", fast = false)
                release(hold)

                val tiers =
                    if (changeEffort) listOf(Present(Tier.FAST), Absent, Present(null))
                    else listOf(Present(Tier.FAST), Present(null))
                assertEquals(tiers, service.requests.map { it.codexServiceTier })
                assertNull(model.confirmedChat.serviceTier)
                model.dismissSingleSaveFailure(R.string.chat_model_save_unconfirmed)
                assertNull(model.edits)
            }

            checkTimeout(changeEffort = false)
            checkTimeout(changeEffort = true)
        }
    }

    private inner class ModelService(private val write: suspend (SetThreadModelRequest) -> Unit) :
        Service() {
        var reads = 0
            private set

        val requests = mutableListOf<SetThreadModelRequest>()
        val models: List<String?>
            get() = requests.map { it.model }

        var snapshot: ChatSnapshotVariant1? = null
        var archive: ChatArchive? = null

        override suspend fun chatSnapshot() = snapshot ?: super.chatSnapshot()

        override suspend fun chatArchive(url: String) = checkNotNull(archive)

        override suspend fun chatEvents(since: Long?): ChatEvents {
            reads++
            if (snapshot != null && since == 17L) httpFail(410)
            return super.chatEvents(since)
        }

        override suspend fun setThreadModel(threadId: String, request: SetThreadModelRequest) {
            assertEquals(CHAT_PERSONAL, threadId)
            requests += request
            write(request)
        }
    }

    private val ChatListModel.confirmedChat
        get() = uiState.value.confirmedThreads.single()

    private val ChatListModel.edits
        get() = uiState.value.conversationModelEdits[CHAT_PERSONAL]

    private val ChatListModel.displayedChat
        get() = confirmedChat.withModelEdits(edits)
}
