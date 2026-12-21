package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.ProjectEventsEventsItemKind.*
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
        wrapped: ChatListService = service,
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
            assertEquals(1_700_000_000_000L, model.cache.loadProjects()?.confirmedAt)

            wallNow = 1_700_000_123_000L
            model.warming.warmThread(CHAT_IN_PROJECT)
            assertEquals(1_700_000_123_000L, model.cache.loadHistory(CHAT_IN_PROJECT)?.confirmedAt)
        }
    }
}
