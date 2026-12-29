package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.CanonicalOptional.Absent
import ai.okou.android.api.generated.CanonicalOptional.Present
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier.PRIORITY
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
    fun heldDeletionAllowsAnotherProjectToRenameAndDeleteInReverseCompletionOrder() = projectTest {
        val first = gate()
        val second = gate()
        service.deleteResponse = { id, ev ->
            if (id == CHAT_PROJECT) first.await() else second.await()
            service.publishDeletion(id, ev)
        }
        delete(CHAT_PROJECT)
        assertNull(threadProject(CHAT_IN_PROJECT))
        assertNotNull(model.renameProject(projectB, "Planning"))
        runCurrent()
        assertEquals("Planning", project(projectB).name)

        delete(projectB, CHAT_PROJECT)
        assertEquals(listOf(CHAT_PROJECT, projectB), service.deletedIds())
        assertEquals(setOf(CHAT_PROJECT, projectB), list().pendingDeletes.keys)
        assertEquals(listOf(projectC), projectIds())

        release(second)
        assertEquals(setOf(CHAT_PROJECT), list().pendingDeletes.keys)
        assertNull(confirmedProject(CHAT_PERSONAL))
        assertEquals(CHAT_PROJECT, confirmedProject(CHAT_IN_PROJECT))

        release(first)
        assertTrue(list().pendingDeletes.isEmpty())
        assertTrue(list().deleteFeedback.isEmpty())
        assertTrue(st().confirmedThreads.all { it.projectId == null })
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
    fun deletingProjectBlocksItsDetachedChatAndAllowsAnUnrelatedMove() {
        val service = ProjectService()
        val delete = gate()
        val children = gate()
        val startedMoves = mutableListOf<Pair<String, String?>>()
        val wrapped =
            object : ChatListService by service {
                override suspend fun moveThreadToProject(
                    threadId: String,
                    projectId: String?,
                    eventId: String,
                ) {
                    startedMoves += threadId to projectId
                    awaitCancellation()
                }
            }
        service.deleteResponse = { id, ev ->
            delete.await()
            service.publishDeletion(id, ev, detachChildren = false)
        }
        projectTest(service, wrapped) {
            assertTrue(canMove(CHAT_IN_PROJECT))
            delete(CHAT_PROJECT)
            assertNull(threadProject(CHAT_IN_PROJECT))
            assertFalse(canMove(CHAT_IN_PROJECT))
            assertFalse(model.moveThreadToProject(CHAT_IN_PROJECT, projectC))
            assertTrue(canMove(CHAT_PERSONAL))
            assertTrue(model.moveThreadToProject(CHAT_PERSONAL, projectC))
            runCurrent()
            assertEquals(listOf(CHAT_PERSONAL to projectC), startedMoves)

            service.beforeChats = { children.await() }
            release(delete)
            assertTrue(list().pendingDeletes.isEmpty())
            assertTrue(list().isDeleting(CHAT_PROJECT))
            assertFalse(canMove(CHAT_IN_PROJECT))
            assertFalse(model.moveThreadToProject(CHAT_IN_PROJECT, projectC))

            service.detachChild(CHAT_IN_PROJECT)
            release(children)
            assertFalse(list().isDeleting(CHAT_PROJECT))
            assertTrue(canMove(CHAT_IN_PROJECT))
        }
    }

    @Test
    fun lateDeletionFeedsRetainOtherProjectChangesAndPendingChildren() = projectTest {
        val children = gate()
        val second = gate()
        service.deleteResponse = { id, ev ->
            if (id == projectB) {
                second.await()
                service.publishDeletion(id, ev)
            }
        }
        service.beforeChats = { children.await() }
        delete(CHAT_PROJECT)
        val firstEvent = service.deletes.single().second
        assertTrue(list().pendingDeletes.isEmpty())
        assertTrue(list().isDeleting(CHAT_PROJECT))
        assertEquals(CHAT_PROJECT, confirmedProject(CHAT_IN_PROJECT))

        assertNotNull(model.renameProject(projectB, "Planning"))
        runCurrent()
        service.publishDeletion(CHAT_PROJECT, firstEvent, detachChildren = false)
        refreshMeta()
        assertTrue(list().isDeleting(CHAT_PROJECT))
        assertEquals("Planning", project(projectB).name)

        delete(projectB)
        val secondEvent = checkNotNull(list().pendingDeletes[projectB])
        service.detachChild(CHAT_IN_PROJECT)
        release(children)
        assertFalse(list().isDeleting(CHAT_PROJECT))
        assertEquals(mapOf(projectB to secondEvent), list().pendingDeletes)
        assertEquals(projectB, confirmedProject(CHAT_PERSONAL))
        assertTrue(st().threads.all { it.projectId == null })
        assertEquals(listOf(projectC), projectIds())

        release(second)
        assertTrue(list().deletingProjectIds.isEmpty())
        assertTrue(st().confirmedThreads.all { it.projectId == null })
    }

    @Test
    fun reorderRetainsBothOperandLocksAfterEarlyFeedConfirmation() = projectTest {
        val response = gate()
        service.reorderResponse = { id, req ->
            service.publishProject(id, req.eventId, SORT_UPDATED, sortOrder = "a3")
            response.await()
        }
        assertTrue(model.stepProject(projectB, up = false))
        runCurrent()
        assertEquals(projectC, service.reorders.single().second.targetId)
        refreshMeta()
        assertEquals(listOf(CHAT_PROJECT, projectC, projectB), projectIds())

        assertFalse(model.stepProject(projectC, up = true))
        assertFalse(model.setProjectArchived(CHAT_PROJECT, true))
        assertNull(model.renameProject(projectB, "Blocked"))
        delete(projectB, projectC, CHAT_PROJECT)
        assertEquals(listOf(CHAT_PROJECT), service.deletedIds())
        assertEquals(setOf(projectB, projectC), list().organizingProjectIds)

        release(response)
        delete(projectB)
        assertEquals(listOf(CHAT_PROJECT, projectB), service.deletedIds())
        assertEquals(listOf(projectC), projectIds())
        assertFalse(list().organizing)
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
    fun receiptSurvivesEarlierListReadAndYieldsToCanonicalEvents() {
        val acknowledge = gate()
        val releaseOlderRead = gate()
        modelEditTest({ acknowledge.await() }) { service, model ->
            val initialReads = service.reads
            val rename = renamedChatWire(UUID.randomUUID().toString(), 18, "New title")
            service.listRead = {
                releaseOlderRead.await()
                page(listOf(rename))
            }
            model.selectModel("first-model")
            refreshList(model)
            assertEquals(initialReads + 1, service.reads)
            assertNull(model.confirmedChat.selectedModel)
            assertEquals("first-model", model.displayedChat.selectedModel)

            release(acknowledge)
            assertEquals("first-model", model.confirmedChat.selectedModel)
            assertNull(model.edits)
            assertEquals(initialReads + 1, service.reads)

            release(releaseOlderRead)
            assertEquals(initialReads + 1, service.reads)
            assertEquals("first-model", model.confirmedChat.selectedModel)
            assertEquals("New title", model.confirmedChat.title)
            assertEquals(model.confirmedChat, model.uiState.value.threadsByRecency.single())
            assertNull(
                replayChats(checkNotNull(listCache.load()).checkpoint).single().selectedModel,
            )

            val receipt = service.requests.single()
            service.listRead = { page(confirmedEvents(receipt, seq = 19)) }
            refreshList(model)
            assertEquals("other-client-model", model.confirmedChat.selectedModel)
            assertEquals("New title", model.confirmedChat.title)
        }
    }

    @Test
    fun delayedHttpReceiptKeepsTheNewerCanonicalModel() {
        fun checkReceipt(timeout: Boolean, queueMatchingSwitch: Boolean = false) {
            val response = gate()
            modelEditTest({ response.await() }) { service, model ->
                runStep { model.selectModel("first-model") }
                if (queueMatchingSwitch) model.selectModel("other-client-model")
                service.listRead = { page(confirmedEvents(service.requests.single(), seq = 18)) }
                refreshList(model)
                val reads = service.reads
                assertEquals("other-client-model", model.confirmedChat.selectedModel)
                assertEquals("other-client-model", model.displayedChat.selectedModel)
                if (!queueMatchingSwitch)
                    assertFalse(model.uiState.value.hasPendingModelSwitch(CHAT_PERSONAL))

                if (timeout) reject(response, ApiFailure.Network(SocketTimeoutException()))
                else release(response)

                assertEquals(listOf("first-model"), service.models)
                assertNull(model.edits)
                assertEquals("other-client-model", model.displayedChat.selectedModel)
                assertEquals(reads, service.reads)
            }
        }

        checkReceipt(timeout = false)
        checkReceipt(timeout = true)
        checkReceipt(timeout = true, queueMatchingSwitch = true)

        // An effort picked before HTTP returns belongs to the model now visible in the list.
        val response = gate()
        modelEditTest({ response.await() }) { service, model ->
            runStep { model.selectModel("first-model") }
            service.listRead = { page(confirmedEvents(service.requests.single(), seq = 18)) }
            refreshList(model)
            model.editModel(checkNotNull(model.displayedChat.selectedModel), Effort.LOW)
            assertEquals("LOW", model.displayedChat.effortOf("other-client-model"))

            release(response)
            assertEquals(listOf("first-model", "other-client-model"), service.models)
            assertEquals("LOW", model.confirmedChat.effortOf("other-client-model"))
            assertNull(model.edits)
        }
    }

    @Test
    fun newerSelectionStaysVisibleThroughReplayAndEarlierAcknowledgement() {
        val first = gate()
        val next = gate()
        modelEditTest({ request ->
            if (request.model == "first") first.await() else next.await()
        }) { service, model ->
            runStep { model.selectModel("first") }
            val receipt = service.requests.single()
            model.selectModel("next")
            model.editModel("next", effort = Effort.HIGH)
            service.listRead = { page(confirmedEvents(receipt, seq = 18)) }
            refreshList(model)
            assertEquals("other-client-model", model.confirmedChat.selectedModel)
            assertEquals("next", model.displayedChat.selectedModel)

            release(first)
            assertEquals("other-client-model", model.confirmedChat.selectedModel)
            assertEquals("next", model.displayedChat.selectedModel)
            assertEquals("HIGH", model.displayedChat.effortOf("next"))

            release(next)
            assertEquals("next", model.confirmedChat.selectedModel)
            assertEquals("HIGH", model.confirmedChat.effortOf("next"))
            assertNull(model.edits)
        }
    }

    @Test
    fun rejectedSwitchDropsItsDependentEffortWithoutBlockingAnotherChat() {
        val reject = gate()
        val personalWrites = mutableListOf<SetThreadModelRequest>()
        val service =
            object : ChatListService by ProjectOrganizationService() {
                override suspend fun setThreadModel(
                    threadId: String,
                    request: SetThreadModelRequest,
                ) {
                    if (threadId == CHAT_PERSONAL) {
                        personalWrites += request
                        reject.await()
                        httpFail(400)
                    }
                }
            }
        refreshedModelTest(service) { _, model ->
            fun chat(id: String) = model.uiState.value.confirmedThreads.single { it.id == id }
            runStep { model.selectModel("rejected") }
            model.editModel("rejected", effort = Effort.HIGH)
            runStep { model.selectModel("accepted", CHAT_IN_PROJECT) }
            val pending = chat(CHAT_PERSONAL).withModelEdits(model.edits)
            assertEquals("HIGH", pending.effortOf("rejected"))
            assertEquals("accepted", chat(CHAT_IN_PROJECT).selectedModel)

            release(reject)
            assertNull(personalWrites.single().reasoningEffort)
            assertNull(chat(CHAT_PERSONAL).withModelEdits(model.edits).selectedModel)
            assertEquals("accepted", chat(CHAT_IN_PROJECT).selectedModel)
            assertEquals(setOf(CHAT_PERSONAL), model.uiState.value.conversationModelEdits.keys)
            model.dismissSingleSaveFailure(R.string.chat_model_save_failed)
            assertTrue(model.uiState.value.conversationModelEdits.isEmpty())
        }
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
    fun returningWhileTheSwitchIsInFlightDropsAnEffortNoLongerOffered() {
        val holdB = gate()
        withHighInFlight(holdB = holdB) { service, model, high ->
            model.editModel("a", Effort.MEDIUM)
            model.selectModel("b")
            release(high)
            assertEquals(listOf("a", "b"), service.models)

            model.selectModel("a", supportedEfforts = listOf(Effort.HIGH))
            assertEquals("a", model.displayedChat.selectedModel)
            assertEquals("HIGH", model.displayedChat.effortOf("a"))

            release(holdB)
            assertEquals(listOf("a", "b", "a"), service.models)
            assertNull(service.requests.last().reasoningEffort)
            assertEquals(Present(null), service.requests.last().codexServiceTier)
            assertEquals("a", model.confirmedChat.selectedModel)
            assertEquals("HIGH", model.confirmedChat.effortOf("a"))
            assertNull(model.edits)
        }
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
    fun anEffortThatResetsSpeedSupersedesFastQueuedAfterReturning() =
        withHighInFlight { service, model, high ->
            model.editModel("a", Effort.MEDIUM)
            model.selectModel("b")
            model.selectModel("a")
            model.editModel("a", fast = true)
            assertEquals(PRIORITY, model.displayedChat.serviceTier)

            // The refreshed route no longer offers Fast.
            model.editModel("a", Effort.LOW, fast = false)
            assertNull(model.displayedChat.serviceTier)
            assertEquals("LOW", model.displayedChat.effortOf("a"))

            release(high)
            assertEquals(listOf("a", "a"), service.models)
            assertEquals(Effort.LOW, service.requests.last().reasoningEffort)
            assertEquals(Present(null), service.requests.last().codexServiceTier)
            assertNull(model.confirmedChat.serviceTier)
            assertEquals("LOW", model.confirmedChat.effortOf("a"))
            assertNull(model.edits)
        }

    @Test
    fun anEffortWithoutSpeedKeepsFastQueuedAfterReturning() =
        withHighInFlight { service, model, high ->
            model.editModel("a", Effort.MEDIUM)
            model.selectModel("b")
            model.selectModel("a")
            model.editModel("a", fast = true)
            model.editModel("a", Effort.LOW)
            assertEquals(PRIORITY, model.displayedChat.serviceTier)

            release(high)
            assertEquals(listOf("a", "a", "a"), service.models)
            assertEquals(Effort.LOW, service.requests[1].reasoningEffort)
            assertEquals(Present(null), service.requests[1].codexServiceTier)
            assertEquals(Present(Tier.FAST), service.requests.last().codexServiceTier)
            assertEquals(PRIORITY, model.confirmedChat.serviceTier)
            assertEquals("LOW", model.confirmedChat.effortOf("a"))
            assertNull(model.edits)
        }

    @Test
    fun aThrottledEffortDoesNotResetSpeedChosenAfterIt() {
        modelEditTest({ request ->
            if (request.reasoningEffort == Effort.HIGH) httpFail(429, 10L)
        }) { service, model ->
            runStep { model.selectModel("a") }
            service.requests.clear()
            runStep { model.editModel("a", Effort.HIGH, fast = false) }

            // Fast became available while High was waiting to retry.
            model.editModel("a", fast = true)
            runStep { model.editModel("a", Effort.LOW) }

            assertEquals(
                listOf(Effort.HIGH, null, Effort.LOW),
                service.requests.map { it.reasoningEffort },
            )
            assertEquals(Present(Tier.FAST), service.requests[1].codexServiceTier)
            assertEquals(Absent, service.requests.last().codexServiceTier)
            assertEquals(PRIORITY, model.confirmedChat.serviceTier)
            assertEquals("LOW", model.confirmedChat.effortOf("a"))
            assertNull(model.edits)
        }
    }

    @Test
    fun aThrottledReturnKeepsItsEffortAcrossAnotherRoundTrip() {
        fun checkReturn(beforeThrottle: Boolean) {
            val high = gate()
            val medium = gate()
            val holdC = gate()
            modelEditTest({ request ->
                if (request.reasoningEffort == Effort.HIGH) high.await()
                if (request.reasoningEffort == Effort.MEDIUM && !medium.isCompleted) {
                    medium.await()
                    httpFail(429, 10L)
                }
                if (request.model == "c") holdC.await()
            }) { service, model ->
                runStep { model.selectModel("a") }
                service.requests.clear()
                runStep { model.editModel("a", Effort.HIGH) }
                model.editModel("a", Effort.MEDIUM)
                model.selectModel("b")
                model.selectModel("a")
                release(high)
                val firstReturn = service.requests.last()
                assertEquals(Effort.MEDIUM, firstReturn.reasoningEffort)

                model.selectModel("c")
                if (!beforeThrottle) release(medium)
                model.selectModel("a")
                assertEquals("MEDIUM", model.displayedChat.effortOf("a"))
                if (beforeThrottle) release(medium)
                release(holdC)

                val expected =
                    if (beforeThrottle) listOf("a", "a", "a") else listOf("a", "a", "c", "a")
                assertEquals(expected, service.models)
                val lastReturn = service.requests.last()
                assertNotEquals(firstReturn.eventId, lastReturn.eventId)
                assertEquals(Effort.MEDIUM, lastReturn.reasoningEffort)
                assertEquals(Present(null), lastReturn.codexServiceTier)
                assertEquals("MEDIUM", model.confirmedChat.effortOf("a"))
                assertNull(model.edits)
            }
        }

        checkReturn(beforeThrottle = true)
        checkReturn(beforeThrottle = false)
    }

    @Test
    fun aNewEffortReplacesAThrottledReturnBeforeApplyingFast() {
        val holdB = gate()
        modelEditTest({ request ->
            if (request.model == "b") holdB.await()
            if (request.reasoningEffort == Effort.MEDIUM) httpFail(429, 10L)
        }) { service, model ->
            runStep { model.selectModel("b") }
            model.selectModel("a")
            model.editModel("a", Effort.MEDIUM)
            model.selectModel("b")
            model.selectModel("a")
            release(holdB)
            assertEquals("b", model.confirmedChat.selectedModel)
            val throttled = service.requests.last()
            assertEquals(Effort.MEDIUM, throttled.reasoningEffort)

            model.editModel("a", fast = true)
            runStep { model.editModel("a", Effort.LOW) }

            assertEquals(listOf("b", "a", "a", "a"), service.models)
            val replacement = service.requests[2]
            assertNotEquals(throttled.eventId, replacement.eventId)
            assertEquals(Effort.LOW, replacement.reasoningEffort)
            assertEquals(Present(null), replacement.codexServiceTier)
            assertEquals(Present(Tier.FAST), service.requests.last().codexServiceTier)
            assertEquals("a", model.confirmedChat.selectedModel)
            assertEquals("LOW", model.confirmedChat.effortOf("a"))
            assertEquals(PRIORITY, model.confirmedChat.serviceTier)
            assertNull(model.edits)
        }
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
    fun settlingOnAnotherModelDiscardsTheQueuedEffortAndSpeed() {
        withHighInFlight { service, model, high ->
            model.editModel("a", Effort.MEDIUM)
            model.editModel("a", fast = true)
            model.selectModel("b")
            assertEquals("b", model.displayedChat.selectedModel)
            assertNull(model.displayedChat.serviceTier)

            release(high)
            assertEquals(listOf("a", "b"), service.models)
            assertNull(service.requests.last().reasoningEffort)
            assertEquals(Present(null), service.requests.last().codexServiceTier)
            assertEquals("b", model.confirmedChat.selectedModel)
            assertNull(model.confirmedChat.effortOf("b"))
            assertNull(model.edits)
        }

        // The switch to B can settle by replay before its HTTP response.
        val first = gate()
        val second = gate()
        modelEditTest({ (if (it.model == "b") second else first).await() }) { service, model ->
            runStep { model.selectModel("a") }
            model.editModel("a", Effort.MEDIUM)
            model.selectModel("b")
            release(first)
            val (a, b) = service.requests
            service.listRead = { page(modelEvents(a, seq = 18) + modelEvents(b, seq = 20)) }
            refreshList(model)
            assertEquals("b", model.confirmedChat.selectedModel)

            model.selectModel("a")
            assertNull(model.displayedChat.effortOf("a"))
            release(second)
            assertEquals(listOf("a", "b", "a"), service.models)
            assertNull(service.requests.last().reasoningEffort)
            assertNull(model.edits)
        }
    }

    @Test
    fun rapidModelAndSettingChangesCoalesceWhileAWriteIsInFlight() {
        val holdFirst = gate()
        modelEditTest({ request -> if (request.model == "first-model") holdFirst.await() }) {
            service,
            model ->
            runStep { model.selectModel("first-model") }
            model.selectModel("second-model")
            model.selectModel("third-model")
            model.editModel("third-model", effort = Effort.HIGH)
            model.editModel("third-model", fast = true)
            model.editModel("third-model", effort = Effort.MEDIUM)
            model.editModel("third-model", fast = false)
            model.editModel("third-model", fast = true)
            assertEquals(listOf("first-model"), service.models)
            assertEquals("third-model", model.displayedChat.selectedModel)

            release(holdFirst)
            val expected = listOf("first-model", "third-model", "third-model", "third-model")
            assertEquals(expected, service.models)
            val modelSwitch = service.requests[1]
            assertNull(modelSwitch.reasoningEffort)
            assertEquals(Present(null), modelSwitch.codexServiceTier)
            val effortWrite = service.requests[2]
            assertEquals(Effort.MEDIUM, effortWrite.reasoningEffort)
            assertEquals(Absent, effortWrite.codexServiceTier)
            val tierWrite = service.requests[3]
            assertNull(tierWrite.reasoningEffort)
            assertEquals(Present(Tier.FAST), tierWrite.codexServiceTier)
            assertEquals("third-model", model.confirmedChat.selectedModel)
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

    @Test
    fun consecutiveFailedModelEditsKeepOneNoticeForTheCombinedOutcome() {
        fun checkFailures(first: Int, second: Int, expected: Int) {
            val holdFirst = gate()
            modelEditTest({ request ->
                if (request.model == "first-fail") {
                    holdFirst.await()
                    httpFail(first)
                }
                httpFail(second)
            }) { service, model ->
                runStep { model.selectModel("first-fail") }
                model.selectModel("second-fail")
                release(holdFirst)

                assertEquals(listOf("first-fail", "second-fail"), service.models)
                model.dismissSingleSaveFailure(expected)
                assertNull(model.edits)
            }
        }

        checkFailures(400, 400, R.string.chat_model_save_failed)
        checkFailures(503, 400, R.string.chat_model_save_unconfirmed)
        checkFailures(400, 503, R.string.chat_model_save_unconfirmed)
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

    private fun confirmedEvents(request: SetThreadModelRequest, seq: Long) =
        modelEvents(request, seq) +
            modelEvent(UUID.randomUUID().toString(), seq + 2, "other-client-model")

    private fun modelEvents(request: SetThreadModelRequest, seq: Long) =
        listOf(
            modelEvent(checkNotNull(request.eventId), seq, checkNotNull(request.model)),
            chatEventWire(
                checkNotNull(request.serviceTierEventId),
                seq + 1,
                kind = "service_tier_updated",
            ),
        )

    private fun modelEvent(id: String, seq: Long, model: String) =
        chatEventWire(id, seq, kind = "model_selection_updated")
            .replace("\"selectedModel\":null", "\"selectedModel\":\"$model\"")
}
