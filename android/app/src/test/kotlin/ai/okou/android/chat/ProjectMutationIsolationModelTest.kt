package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ProjectEvents
import ai.okou.android.api.generated.ProjectEventsEventsItem
import ai.okou.android.api.generated.ProjectEventsEventsItemKind
import ai.okou.android.api.generated.ProjectSnapshotVariant1
import ai.okou.android.api.generated.ProjectSnapshotVariant1ProjectsItem
import ai.okou.android.api.generated.ReorderProjectRequest
import ai.okou.android.chatEventWire
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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

    private inner class ProjectService : Service() {
        private val names =
            linkedMapOf(CHAT_PROJECT to "Research", projectB to "Operations", projectC to "Archive")
        private val projectTail = mutableListOf<ProjectEventsEventsItem>()
        private val chatTail =
            mutableListOf(
                17L to chatEventWire(extra = ",\"projectId\":\"$projectB\""),
                18L to
                    chatEventWire(
                        id = "77777777-7777-4777-8777-777777777777",
                        seq = 18,
                        thread = CHAT_IN_PROJECT,
                        extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                    ),
            )
        val deletes = mutableListOf<Pair<String, String>>()
        val renames = mutableListOf<Pair<String, String>>()
        val reorders = mutableListOf<Pair<String, ReorderProjectRequest>>()
        val archives = mutableListOf<Pair<String, String>>()
        var beforeChats: suspend () -> Unit = {}
        var beforeRename: suspend () -> Unit = {}
        var deleteResponse: suspend (String, String) -> Unit = { id, event ->
            publishDeletion(id, event)
        }
        var reorderResponse: suspend (String, ReorderProjectRequest) -> Unit = { _, _ ->
            error("Unexpected reorder")
        }
        var archiveResponse: suspend (String, Boolean, String) -> Unit = { _, _, _ ->
            error("Unexpected archive")
        }

        override suspend fun projectSnapshot() =
            ProjectSnapshotVariant1(
                names.entries.mapIndexed { index, (id, name) ->
                    ProjectSnapshotVariant1ProjectsItem(
                        id,
                        name,
                        CHAT_DATE,
                        CHAT_DATE,
                        sortOrder = "a$index",
                        archived = false,
                    )
                },
                null,
                0,
            )

        override suspend fun projectEvents(since: Long) =
            ProjectEvents(projectTail.filter { it.seqId > since }, false)

        override suspend fun chatEvents(since: Long?): ai.okou.android.api.generated.ChatEvents {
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
            publishProject(projectId, eventId, ProjectEventsEventsItemKind.RENAMED, name = name)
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
                ProjectEventsEventsItem(
                    id = eventId,
                    seqId = projectTail.size + 1L,
                    projectId = projectId,
                    kind = kind,
                    name = name,
                    sortOrder = sortOrder,
                    archived = archived,
                    lastArchivedAt = if (archived == true) CHAT_DATE else null,
                    createdAt = CHAT_DATE,
                )
        }

        fun publishDeletion(projectId: String, eventId: String, detachChildren: Boolean = true) {
            publishProject(projectId, eventId, ProjectEventsEventsItemKind.DELETED)
            if (detachChildren) {
                when (projectId) {
                    CHAT_PROJECT -> detachChild(CHAT_IN_PROJECT)
                    projectB -> detachChild(CHAT_PERSONAL)
                }
            }
        }

        fun detachChild(threadId: String) {
            val sequence = chatTail.last().first + 1
            chatTail +=
                sequence to
                    chatEventWire(
                        id = UUID.randomUUID().toString(),
                        seq = sequence,
                        thread = threadId,
                        kind = "project_updated",
                        extra = ",\"projectId\":null",
                    )
        }
    }

    @Test
    fun heldDeletionAllowsAnotherProjectToRenameAndDeleteInReverseCompletionOrder() = runTest {
        val service = ProjectService()
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        service.deleteResponse = { id, event ->
            if (id == CHAT_PROJECT) first.await() else second.await()
            service.publishDeletion(id, event)
        }
        withCatchUpModel(service) { model ->
            model.refresh()
            runCurrent()
            model.deleteProject(CHAT_PROJECT)
            runCurrent()
            assertNull(model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }.projectId)
            assertNotNull(model.renameProject(projectB, "Planning"))
            runCurrent()
            assertEquals("Planning", model.uiState.value.projects.single { it.id == projectB }.name)

            model.deleteProject(projectB)
            model.deleteProject(CHAT_PROJECT)
            runCurrent()
            assertEquals(listOf(CHAT_PROJECT, projectB), service.deletes.map { it.first })
            assertEquals(
                setOf(CHAT_PROJECT, projectB),
                model.uiState.value.projectList.pendingDeletes.keys,
            )
            assertEquals(listOf(projectC), model.uiState.value.projects.map { it.id })

            second.complete(Unit)
            runCurrent()
            assertEquals(setOf(CHAT_PROJECT), model.uiState.value.projectList.pendingDeletes.keys)
            assertNull(
                model.uiState.value.confirmedThreads.single { it.id == CHAT_PERSONAL }.projectId,
            )
            assertEquals(
                CHAT_PROJECT,
                model.uiState.value.confirmedThreads.single { it.id == CHAT_IN_PROJECT }.projectId,
            )

            first.complete(Unit)
            runCurrent()
            assertTrue(model.uiState.value.projectList.pendingDeletes.isEmpty())
            assertTrue(model.uiState.value.projectList.deleteFeedback.isEmpty())
            assertTrue(model.uiState.value.confirmedThreads.all { it.projectId == null })
        }
    }

    @Test
    fun rejectionAndRetryKeepOtherDeletionAttemptsAndFeedbackIsolated() = runTest {
        val service = ProjectService()
        val first = CompletableDeferred<Unit>()
        val rejected = CompletableDeferred<Unit>()
        val retry = CompletableDeferred<Unit>()
        var secondAttempts = 0
        service.deleteResponse = { id, event ->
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
                    service.publishDeletion(id, event)
                }
            }
        }
        withCatchUpModel(service) { model ->
            model.refresh()
            runCurrent()
            model.deleteProject(CHAT_PROJECT)
            model.deleteProject(projectB)
            runCurrent()
            val original = model.uiState.value.projectList.pendingDeletes
            rejected.complete(Unit)
            runCurrent()
            assertEquals(setOf(CHAT_PROJECT), model.uiState.value.projectList.pendingDeletes.keys)
            assertEquals(
                projectB,
                model.uiState.value.projectList.deleteFeedback.single().projectId,
            )
            assertEquals(
                projectB,
                model.uiState.value.threads.single { it.id == CHAT_PERSONAL }.projectId,
            )
            assertNull(model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }.projectId)

            model.deleteProject(CHAT_PROJECT)
            model.deleteProject(projectB)
            runCurrent()
            val newer = checkNotNull(model.uiState.value.projectList.pendingDeletes[projectB])
            assertNotEquals(original[projectB], newer)
            assertEquals(
                original[CHAT_PROJECT],
                model.uiState.value.projectList.pendingDeletes[CHAT_PROJECT],
            )
            assertEquals(3, service.deletes.size)
            assertTrue(model.uiState.value.projectList.deleteFeedback.isEmpty())

            first.complete(Unit)
            runCurrent()
            val firstFailure = model.uiState.value.projectList.deleteFeedback.single()
            assertEquals(CHAT_PROJECT, firstFailure.projectId)
            assertEquals(original[CHAT_PROJECT], firstFailure.eventId)
            assertEquals(mapOf(projectB to newer), model.uiState.value.projectList.pendingDeletes)
            assertEquals(
                CHAT_PROJECT,
                model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }.projectId,
            )
            assertTrue(model.uiState.value.projects.none { it.id == projectB })

            retry.complete(Unit)
            runCurrent()
            assertTrue(model.uiState.value.projectList.pendingDeletes.isEmpty())
            assertEquals(listOf(firstFailure), model.uiState.value.projectList.deleteFeedback)
            assertNull(
                model.uiState.value.confirmedThreads.single { it.id == CHAT_PERSONAL }.projectId,
            )
        }
    }

    @Test
    fun deletingProjectBlocksItsDetachedChatAndAllowsAnUnrelatedMove() = runTest {
        val service = ProjectService()
        val delete = CompletableDeferred<Unit>()
        val children = CompletableDeferred<Unit>()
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
        service.deleteResponse = { id, event ->
            delete.await()
            service.publishDeletion(id, event, detachChildren = false)
        }
        withCatchUpModel(wrapped) { model ->
            fun actions(id: String): List<ChatRowAction> {
                val state = model.uiState.value
                return state.rowActions(state.threads.single { it.id == id })
            }

            model.refresh()
            runCurrent()
            assertTrue(ChatRowAction.MoveProject in actions(CHAT_IN_PROJECT))

            model.deleteProject(CHAT_PROJECT)
            runCurrent()
            assertNull(model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT }.projectId)
            assertFalse(ChatRowAction.MoveProject in actions(CHAT_IN_PROJECT))
            assertFalse(model.moveThreadToProject(CHAT_IN_PROJECT, projectC))
            assertTrue(ChatRowAction.MoveProject in actions(CHAT_PERSONAL))
            assertTrue(model.moveThreadToProject(CHAT_PERSONAL, projectC))
            runCurrent()
            assertEquals(listOf(CHAT_PERSONAL to projectC), startedMoves)

            service.beforeChats = { children.await() }
            delete.complete(Unit)
            runCurrent()
            val acknowledged = model.uiState.value
            assertTrue(acknowledged.projectList.pendingDeletes.isEmpty())
            assertTrue(acknowledged.projectList.isDeleting(CHAT_PROJECT))
            assertFalse(ChatRowAction.MoveProject in actions(CHAT_IN_PROJECT))
            assertFalse(model.moveThreadToProject(CHAT_IN_PROJECT, projectC))

            service.detachChild(CHAT_IN_PROJECT)
            children.complete(Unit)
            runCurrent()
            assertFalse(model.uiState.value.projectList.isDeleting(CHAT_PROJECT))
            assertTrue(ChatRowAction.MoveProject in actions(CHAT_IN_PROJECT))
        }
    }

    @Test
    fun lateDeletionFeedsRetainOtherProjectChangesAndPendingChildren() = runTest {
        val service = ProjectService()
        val children = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        service.deleteResponse = { id, event ->
            if (id == projectB) {
                second.await()
                service.publishDeletion(id, event)
            }
        }
        withCatchUpModel(service) { model ->
            model.refresh()
            runCurrent()
            service.beforeChats = { children.await() }
            model.deleteProject(CHAT_PROJECT)
            runCurrent()
            val firstEvent = service.deletes.single().second
            assertTrue(model.uiState.value.projectList.pendingDeletes.isEmpty())
            assertTrue(model.uiState.value.projectList.isDeleting(CHAT_PROJECT))
            assertEquals(
                CHAT_PROJECT,
                model.uiState.value.confirmedThreads.single { it.id == CHAT_IN_PROJECT }.projectId,
            )

            assertNotNull(model.renameProject(projectB, "Planning"))
            runCurrent()
            service.publishDeletion(CHAT_PROJECT, firstEvent, detachChildren = false)
            model.refreshMetadata()
            runCurrent()
            assertTrue(model.uiState.value.projectList.isDeleting(CHAT_PROJECT))
            assertEquals("Planning", model.uiState.value.projects.single { it.id == projectB }.name)

            model.deleteProject(projectB)
            runCurrent()
            val secondEvent = checkNotNull(model.uiState.value.projectList.pendingDeletes[projectB])
            service.detachChild(CHAT_IN_PROJECT)
            children.complete(Unit)
            runCurrent()
            val caughtUp = model.uiState.value
            assertFalse(caughtUp.projectList.isDeleting(CHAT_PROJECT))
            assertEquals(mapOf(projectB to secondEvent), caughtUp.projectList.pendingDeletes)
            assertEquals(
                projectB,
                caughtUp.confirmedThreads.single { it.id == CHAT_PERSONAL }.projectId,
            )
            assertTrue(caughtUp.threads.all { it.projectId == null })
            assertEquals(listOf(projectC), caughtUp.projects.map { it.id })

            second.complete(Unit)
            runCurrent()
            assertTrue(model.uiState.value.projectList.deletingProjectIds.isEmpty())
            assertTrue(model.uiState.value.confirmedThreads.all { it.projectId == null })
        }
    }

    @Test
    fun reorderRetainsBothOperandLocksAfterEarlyFeedConfirmation() = runTest {
        val service = ProjectService()
        val response = CompletableDeferred<Unit>()
        service.reorderResponse = { id, request ->
            service.publishProject(
                id,
                request.eventId,
                ProjectEventsEventsItemKind.SORT_UPDATED,
                sortOrder = "a3",
            )
            response.await()
        }
        withCatchUpModel(service) { model ->
            model.refresh()
            runCurrent()
            assertTrue(model.stepProject(projectB, up = false))
            runCurrent()
            assertEquals(projectC, service.reorders.single().second.targetId)
            model.refreshMetadata()
            runCurrent()
            assertEquals(
                listOf(CHAT_PROJECT, projectC, projectB),
                model.uiState.value.projects.map { it.id },
            )

            assertFalse(model.stepProject(projectC, up = true))
            assertFalse(model.setProjectArchived(CHAT_PROJECT, true))
            assertNull(model.renameProject(projectB, "Blocked"))
            model.deleteProject(projectB)
            model.deleteProject(projectC)
            model.deleteProject(CHAT_PROJECT)
            runCurrent()
            assertEquals(listOf(CHAT_PROJECT), service.deletes.map { it.first })
            assertEquals(
                setOf(projectB, projectC),
                model.uiState.value.projectList.organizingProjectIds,
            )

            response.complete(Unit)
            runCurrent()
            model.deleteProject(projectB)
            runCurrent()
            assertEquals(listOf(CHAT_PROJECT, projectB), service.deletes.map { it.first })
            assertEquals(listOf(projectC), model.uiState.value.projects.map { it.id })
            assertFalse(model.uiState.value.projectList.organizing)
        }
    }

    @Test
    fun archiveAllowsUnrelatedDeletesAndRetainsItsLockAfterEarlyFeedConfirmation() = runTest {
        val service = ProjectService()
        val deletion = CompletableDeferred<Unit>()
        val archive = CompletableDeferred<Unit>()
        service.deleteResponse = { id, event ->
            if (id == CHAT_PROJECT) deletion.await()
            service.publishDeletion(id, event)
        }
        service.archiveResponse = { id, archived, event ->
            service.publishProject(
                id,
                event,
                ProjectEventsEventsItemKind.RENAMED,
                name = "Operations",
                archived = archived,
            )
            archive.await()
        }
        withCatchUpModel(service) { model ->
            model.refresh()
            runCurrent()
            model.deleteProject(CHAT_PROJECT)
            runCurrent()
            assertTrue(model.setProjectArchived(projectB, true))
            runCurrent()
            model.refreshMetadata()
            runCurrent()
            assertEquals(true, model.uiState.value.projects.single { it.id == projectB }.archived)
            assertFalse(model.setProjectArchived(projectC, true))
            assertNull(model.renameProject(projectB, "Blocked"))
            model.deleteProject(projectB)
            model.deleteProject(projectC)
            runCurrent()
            assertEquals(listOf(CHAT_PROJECT, projectC), service.deletes.map { it.first })

            deletion.complete(Unit)
            runCurrent()
            assertTrue(model.uiState.value.projectList.pendingDeletes.isEmpty())
            assertEquals(setOf(projectB), model.uiState.value.projectList.organizingProjectIds)
            archive.complete(Unit)
            runCurrent()
            model.deleteProject(projectB)
            runCurrent()
            assertEquals(listOf(CHAT_PROJECT, projectC, projectB), service.deletes.map { it.first })
            assertTrue(model.uiState.value.projects.isEmpty())
        }
    }

    @Test
    fun aSingleRenameKeepsItsProjectProtectedWhileOtherProjectsDelete() = runTest {
        val service = ProjectService()
        val rename = CompletableDeferred<Unit>()
        service.beforeRename = { rename.await() }
        withCatchUpModel(service) { model ->
            model.refresh()
            runCurrent()
            assertNotNull(model.renameProject(projectB, "Planning"))
            runCurrent()
            assertNull(model.renameProject(projectC, "Not yet"))
            assertFalse(model.stepProject(CHAT_PROJECT, up = false))
            model.deleteProject(projectB)
            model.deleteProject(CHAT_PROJECT)
            model.deleteProject(projectC)
            runCurrent()
            assertEquals(listOf(projectB), service.renames.map { it.first })
            assertEquals(listOf(CHAT_PROJECT, projectC), service.deletes.map { it.first })
            assertEquals(projectB, model.uiState.value.renamingProjectId)
            assertEquals("Operations", model.uiState.value.projects.single().name)

            rename.complete(Unit)
            runCurrent()
            assertNull(model.uiState.value.renamingProjectId)
            assertEquals("Planning", model.uiState.value.projects.single().name)
            assertTrue(model.uiState.value.projectList.deleteFeedback.isEmpty())
        }
    }
}
