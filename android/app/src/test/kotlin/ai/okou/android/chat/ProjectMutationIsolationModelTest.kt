package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.ProjectEventsEventsItemKind.*
import java.net.SocketTimeoutException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ProjectMutationIsolationModelTest : ChatListModelTestFixture() {
    private val projectB = "22222222-2222-4222-8222-222222222222"
    private val projectC = "33333333-3333-4333-8333-333333333333"

    private fun gate() = CompletableDeferred<Unit>()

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

        fun release(g: CompletableDeferred<Unit>) {
            g.complete(Unit)
            scope.runCurrent()
        }

        fun refreshMeta() {
            model.refreshMetadata()
            scope.runCurrent()
        }

        fun runCurrent() = scope.runCurrent()
    }

    private fun projectTest(
        service: ProjectService = ProjectService(),
        wrapped: TestChatBackend = service,
        block: suspend Env.() -> Unit,
    ) = runTest { withRefreshedModel(wrapped) { Env(this, service, it).block() } }

    private open inner class ProjectService : Service() {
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
        val archives = mutableListOf<Pair<String, String>>()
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
        ) {
            archives += projectId to eventId
            archiveResponse(projectId, archived, eventId)
        }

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
                    throw ApiFailure.Http(409, null, null, null)
                }
                secondAttempts++ == 0 -> {
                    rejected.await()
                    throw ApiFailure.Http(409, null, null, null)
                }
                else -> {
                    retry.await()
                    service.publishDeletion(id, ev)
                }
            }
        }
        delete(CHAT_PROJECT, projectB)
        val original = list().pendingDeletes
        release(rejected)
        assertEquals(setOf(CHAT_PROJECT), list().pendingDeletes.keys)
        assertEquals(projectB, list().deleteFeedback.single().projectId)
        assertEquals(projectB, threadProject(CHAT_PERSONAL))
        assertNull(threadProject(CHAT_IN_PROJECT))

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

        release(retry)
        assertTrue(list().pendingDeletes.isEmpty())
        assertEquals(listOf(firstFailure), list().deleteFeedback)
        assertNull(confirmedProject(CHAT_PERSONAL))
    }

    @Test
    fun deletingProjectBlocksItsDetachedChatAndAllowsAnUnrelatedMove() {
        val service = ProjectService()
        val delete = gate()
        val children = gate()
        val startedMoves = mutableListOf<Pair<String, String?>>()
        val wrapped =
            object : TestChatBackend by service {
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

    @Test
    fun projectPersistenceAndHistoryWarmingUseInjectedWallClock() = runTest {
        var wallNow = 1_700_000_000_000L
        val service =
            object : ProjectService() {
                override suspend fun historyCatchUp(
                    cursors: Map<String, HistoryCursor>,
                ): HistoryBatch =
                    HistoryBatch(
                        mapOf(
                            CHAT_IN_PROJECT to
                                listOf(
                                    HistoryEvent.decode(
                                        historyEventWire(thread = CHAT_IN_PROJECT, seq = 42),
                                    ),
                                ),
                        ),
                        emptyList(),
                    )
            }
        withCatchUpModel(service, wallMillis = { wallNow }) { model ->
            model.refresh()
            runCurrent()
            assertEquals(1_700_000_000_000L, workspaceCache.loadProjects()?.confirmedAt)

            wallNow = 1_700_000_123_000L
            model.warming.warmThread(CHAT_IN_PROJECT)
            assertEquals(
                1_700_000_123_000L,
                workspaceCache.loadHistory(CHAT_IN_PROJECT)?.confirmedAt,
            )
        }
    }

    private fun modelEditTest(
        write: suspend (SetThreadModelRequest) -> Unit = {},
        block: suspend TestScope.(ModelService, ChatListModel) -> Unit,
    ) = runTest {
        val service = ModelService(write)
        withCatchUpModel(service) { model ->
            model.refresh()
            runCurrent()
            block(service, model)
        }
    }

    private fun ChatListModel.selectModel(model: String) =
        saveConversationModel(CHAT_PERSONAL, model, null, false, selectingModel = true)

    private fun ChatListModel.editModel(
        model: String,
        effort: SetThreadModelRequestReasoningEffort? = null,
        fast: Boolean? = null,
    ) = saveConversationModel(CHAT_PERSONAL, model, effort, fast)

    @Test
    fun receiptSurvivesEarlierListReadAndYieldsToCanonicalEvents() {
        val acknowledge = CompletableDeferred<Unit>()
        val releaseOlderRead = CompletableDeferred<Unit>()
        modelEditTest({ acknowledge.await() }) { service, model ->
            val initialReads = service.reads
            val rename =
                chatEventWire(
                    UUID.randomUUID().toString(),
                    18,
                    kind = "renamed",
                    title = "New title",
                )
            service.listRead = {
                releaseOlderRead.await()
                page(listOf(rename))
            }
            model.selectModel("first-model")
            model.refreshList()
            runCurrent()
            assertEquals(initialReads + 1, service.reads)
            assertNull(model.confirmedChat.selectedModel)
            assertEquals("first-model", model.displayedChat.selectedModel)

            acknowledge.complete(Unit)
            runCurrent()
            assertEquals("first-model", model.confirmedChat.selectedModel)
            assertNull(model.edits)
            assertEquals(initialReads + 1, service.reads)

            releaseOlderRead.complete(Unit)
            runCurrent()
            assertEquals(initialReads + 1, service.reads)
            assertEquals("first-model", model.confirmedChat.selectedModel)
            assertEquals("New title", model.confirmedChat.title)
            assertEquals(model.confirmedChat, model.uiState.value.threadsByRecency.single())
            assertNull(
                replayChats(checkNotNull(workspaceCache.load()).checkpoint).single().selectedModel,
            )

            val receipt = service.requests.single()
            service.listRead = { page(confirmedEvents(receipt, seq = 19)) }
            model.refreshList()
            runCurrent()
            assertEquals("other-client-model", model.confirmedChat.selectedModel)
            assertEquals("New title", model.confirmedChat.title)
        }
    }

    @Test
    fun delayedHttpReceiptKeepsTheNewerCanonicalModel() {
        val acknowledge = CompletableDeferred<Unit>()
        modelEditTest({ acknowledge.await() }) { service, model ->
            model.selectModel("first-model")
            runCurrent()
            service.listRead = { page(confirmedEvents(service.requests.single(), seq = 18)) }
            model.refreshList()
            runCurrent()
            val reads = service.reads
            assertEquals("other-client-model", model.confirmedChat.selectedModel)

            acknowledge.complete(Unit)
            runCurrent()
            assertNull(model.edits)
            assertEquals("other-client-model", model.displayedChat.selectedModel)
            assertEquals(reads, service.reads)
        }
    }

    @Test
    fun newerSelectionStaysVisibleThroughReplayAndEarlierAcknowledgement() {
        val first = gate()
        val next = gate()
        modelEditTest({ request ->
            if (request.model == "first") first.await() else next.await()
        }) { service, model ->
            model.selectModel("first")
            runCurrent()
            val receipt = service.requests.single()
            model.selectModel("next")
            model.editModel("next", effort = SetThreadModelRequestReasoningEffort.HIGH)
            service.listRead = { page(confirmedEvents(receipt, seq = 18)) }
            model.refreshList()
            runCurrent()
            assertEquals("other-client-model", model.confirmedChat.selectedModel)
            assertEquals("next", model.displayedChat.selectedModel)

            first.complete(Unit)
            runCurrent()
            assertEquals("other-client-model", model.confirmedChat.selectedModel)
            assertEquals("next", model.displayedChat.selectedModel)
            assertEquals("HIGH", model.displayedChat.modelSettings?.get("next")?.effort?.name)

            next.complete(Unit)
            runCurrent()
            assertEquals("next", model.confirmedChat.selectedModel)
            assertEquals("HIGH", model.confirmedChat.modelSettings?.get("next")?.effort?.name)
            assertNull(model.edits)
        }
    }

    @Test
    fun rejectedSwitchDropsItsDependentEffortWithoutBlockingAnotherChat() {
        val reject = gate()
        val personalWrites = mutableListOf<SetThreadModelRequest>()
        val service =
            object : ProjectService() {
                override suspend fun setThreadModel(
                    threadId: String,
                    request: SetThreadModelRequest,
                ) {
                    if (threadId == CHAT_PERSONAL) {
                        personalWrites += request
                        reject.await()
                        throw ApiFailure.Http(400, null, null, null)
                    }
                }
            }
        projectTest(service) {
            fun chat(id: String) = st().confirmedThreads.single { it.id == id }
            model.selectModel("rejected")
            runCurrent()
            model.editModel("rejected", effort = SetThreadModelRequestReasoningEffort.HIGH)
            model.saveConversationModel(
                CHAT_IN_PROJECT,
                "accepted",
                null,
                false,
                selectingModel = true,
            )
            runCurrent()
            val pending = chat(CHAT_PERSONAL).withModelEdits(model.edits)
            assertEquals("HIGH", pending.modelSettings?.get("rejected")?.effort?.name)
            assertEquals("accepted", chat(CHAT_IN_PROJECT).selectedModel)

            release(reject)
            assertNull(personalWrites.single().reasoningEffort)
            assertNull(chat(CHAT_PERSONAL).withModelEdits(model.edits).selectedModel)
            assertEquals("accepted", chat(CHAT_IN_PROJECT).selectedModel)
            assertEquals(setOf(CHAT_PERSONAL), st().conversationModelEdits.keys)
            val failure = checkNotNull(model.edits).failures.single()
            assertEquals(R.string.chat_model_save_failed, failure.value)
            model.dismissConversationModelFailure(CHAT_PERSONAL, failure)
            assertTrue(st().conversationModelEdits.isEmpty())
        }
    }

    @Test
    fun replacementSnapshotCanAdvancePastAnAcknowledgedModelWrite() =
        modelEditTest { service, model ->
            model.selectModel("first-model")
            runCurrent()
            assertEquals("first-model", model.confirmedChat.selectedModel)
            service.snapshot =
                ChatSnapshotVariant1(
                    "https://example.test/chat-archive",
                    60L,
                    UUID.randomUUID().toString(),
                    30L,
                )
            service.archive =
                ChatArchive(listOf(model.confirmedChat.copy(selectedModel = "from-snapshot")))
            service.listRead = { page(emptyList()) }

            model.refreshList()
            runCurrent()

            assertEquals("from-snapshot", model.confirmedChat.selectedModel)
            assertNull(model.edits)
        }

    @Test
    fun unknownWriteDropsDependentEffortAndKeepsLaterValidChoices() {
        val loseResponse = CompletableDeferred<Unit>()
        modelEditTest({ request ->
            if (request.model == "lost-model") {
                loseResponse.await()
                throw ApiFailure.Network(SocketTimeoutException())
            }
        }) { service, model ->
            val initialReads = service.reads
            model.selectModel("lost-model")
            model.editModel("lost-model", effort = SetThreadModelRequestReasoningEffort.HIGH)
            model.selectModel("next-model")
            model.editModel("next-model", effort = SetThreadModelRequestReasoningEffort.MEDIUM)
            runCurrent()
            assertEquals(listOf("lost-model"), service.requests.map { it.model })
            assertEquals("next-model", model.displayedChat.selectedModel)
            assertEquals(
                "MEDIUM",
                model.displayedChat.modelSettings?.get("next-model")?.effort?.name,
            )

            loseResponse.complete(Unit)
            runCurrent()
            assertEquals(
                listOf("lost-model", "next-model", "next-model"),
                service.requests.map { it.model },
            )
            assertEquals(initialReads, service.reads)
            assertEquals("next-model", model.confirmedChat.selectedModel)
            assertEquals(
                "MEDIUM",
                model.confirmedChat.modelSettings?.get("next-model")?.effort?.name,
            )
            val settled = checkNotNull(model.edits)
            assertTrue(settled.pending.isEmpty())
            val failure = settled.failures.single()
            assertEquals(R.string.chat_model_save_failed, failure.value)
            model.dismissConversationModelFailure(CHAT_PERSONAL, failure)
            assertNull(model.edits)
        }
    }

    @Test
    fun rapidModelAndSettingChangesCoalesceWhileAWriteIsInFlight() {
        val holdFirst = CompletableDeferred<Unit>()
        modelEditTest({ request -> if (request.model == "first-model") holdFirst.await() }) {
            service,
            model ->
            model.selectModel("first-model")
            runCurrent()
            model.selectModel("second-model")
            model.selectModel("third-model")
            model.editModel("third-model", effort = SetThreadModelRequestReasoningEffort.HIGH)
            model.editModel("third-model", fast = true)
            model.editModel("third-model", effort = SetThreadModelRequestReasoningEffort.MEDIUM)
            model.editModel("third-model", fast = false)
            model.editModel("third-model", fast = true)
            assertEquals(listOf("first-model"), service.requests.map { it.model })
            assertEquals("third-model", model.displayedChat.selectedModel)

            holdFirst.complete(Unit)
            runCurrent()
            assertEquals(
                listOf("first-model", "third-model", "third-model", "third-model"),
                service.requests.map { it.model },
            )
            val modelSwitch = service.requests[1]
            assertNull(modelSwitch.reasoningEffort)
            assertEquals(CanonicalOptional.Present(null), modelSwitch.codexServiceTier)
            val effortWrite = service.requests[2]
            assertEquals(SetThreadModelRequestReasoningEffort.MEDIUM, effortWrite.reasoningEffort)
            assertEquals(CanonicalOptional.Absent, effortWrite.codexServiceTier)
            val tierWrite = service.requests[3]
            assertNull(tierWrite.reasoningEffort)
            assertEquals(
                CanonicalOptional.Present(SetThreadModelRequestCodexServiceTier.FAST),
                tierWrite.codexServiceTier,
            )
            assertEquals("third-model", model.confirmedChat.selectedModel)
            assertNull(model.edits)
        }
    }

    @Test
    fun revertingDuringThrottledRetrySettlesWithoutExtraWriteButConvergesAfterUncertainWrite() {
        var mode = "seed"
        val holdUncertain = CompletableDeferred<Unit>()
        modelEditTest({ request ->
            when (mode) {
                "seed" -> Unit
                "throttle" -> throw ApiFailure.Http(429, null, null, 10L)
                "uncertain" ->
                    if (
                        request.codexServiceTier ==
                            CanonicalOptional.Present(SetThreadModelRequestCodexServiceTier.FAST)
                    ) {
                        holdUncertain.await()
                        throw ApiFailure.Network(SocketTimeoutException())
                    }
            }
        }) { service, model ->
            model.selectModel("gpt-test")
            runCurrent()
            service.requests.clear()

            // Toggle Fast on -> 429 backoff -> toggle back to Standard -> settles silently.
            mode = "throttle"
            model.editModel("gpt-test", fast = true)
            runCurrent()
            assertEquals(1, service.requests.size)

            model.editModel("gpt-test", fast = false)
            runCurrent()
            advanceTimeBy(10_000L)
            runCurrent()
            assertEquals(1, service.requests.size)
            assertNull(model.confirmedChat.serviceTier)
            assertNull(model.edits)

            // Toggle Fast on -> uncertain timeout while reverted to Standard -> sends follow-up.
            service.requests.clear()
            mode = "uncertain"
            model.editModel("gpt-test", fast = true)
            runCurrent()
            model.editModel("gpt-test", fast = false)
            holdUncertain.complete(Unit)
            runCurrent()
            assertEquals(2, service.requests.size)
            assertEquals(
                CanonicalOptional.Present(null),
                service.requests.last().codexServiceTier,
            )
            assertNull(model.confirmedChat.serviceTier)
        }
    }

    @Test
    fun consecutiveFailedModelEditsDeduplicateRollbackNotices() {
        val holdFirst = CompletableDeferred<Unit>()
        modelEditTest({ request ->
            if (request.model == "first-fail") {
                holdFirst.await()
                throw ApiFailure.Http(503, null, null, null)
            }
            throw ApiFailure.Http(400, null, null, null)
        }) { service, model ->
            model.selectModel("first-fail")
            runCurrent()
            model.selectModel("second-fail")
            holdFirst.complete(Unit)
            runCurrent()

            assertEquals(listOf("first-fail", "second-fail"), service.requests.map { it.model })
            val failures = checkNotNull(model.edits).failures
            assertEquals(1, failures.size)
            assertEquals(R.string.chat_model_save_failed, failures.single().value)
        }
    }

    private inner class ModelService(private val write: suspend (SetThreadModelRequest) -> Unit) :
        Service() {
        var reads = 0
            private set

        val requests = mutableListOf<SetThreadModelRequest>()
        var snapshot: ChatSnapshotVariant1? = null
        var archive: ChatArchive? = null

        override suspend fun chatSnapshot() = snapshot ?: super.chatSnapshot()

        override suspend fun chatArchive(url: String) = checkNotNull(archive)

        override suspend fun chatEvents(since: Long?): ChatEvents {
            reads++
            if (snapshot != null && since == 17L) throw ApiFailure.Http(410, null, null, null)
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
        listOf(
            modelEvent(checkNotNull(request.eventId), seq, checkNotNull(request.model)),
            chatEventWire(
                checkNotNull(request.serviceTierEventId),
                seq + 1,
                kind = "service_tier_updated",
            ),
            modelEvent(UUID.randomUUID().toString(), seq + 2, "other-client-model"),
        )

    private fun modelEvent(id: String, seq: Long, model: String) =
        chatEventWire(id, seq, kind = "model_selection_updated")
            .replace("\"selectedModel\":null", "\"selectedModel\":\"$model\"")
}
