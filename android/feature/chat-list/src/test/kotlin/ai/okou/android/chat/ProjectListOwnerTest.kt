@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.CHAT_EVENT
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.api.generated.ProjectEvents
import ai.okou.android.api.generated.ProjectEventsEventsItemKind as Kind
import ai.okou.android.api.generated.ProjectSnapshotVariant2
import ai.okou.android.api.httpError
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal class ProjectListOwnerTest : ChatListTestSteps {
    private val snapshot = ProjectSnapshotVariant2("https://storage.test/projects", CHAT_EVENT, 2)
    private val service =
        object : FakeChatListService() {
            override suspend fun projectArchive(url: String) =
                ProjectArchive(emptyList(), CHAT_EVENT, 2)
        }
    private var state = ProjectListUiState()

    private fun projectTest(exercise: TestScope.(ProjectListOwner) -> Unit) = runTest {
        service.createProjectWrite = { confirmedProject(it.name, it.id) }
        service.projectSnapshotRead = { throw httpError(503) }
        val owner =
            ProjectListOwner(
                service = service,
                cache = InMemoryChatListCache(),
                scope = this,
                current = { true },
                onFailure = {},
                dispatcher = StandardTestDispatcher(testScheduler),
                wallMillis = System::currentTimeMillis,
                syncChatsAfterDelete = {},
                onChatMembershipChanged = {},
                hasConfirmedProjectChildren = { false },
                isListPaneOpen = { false },
                visibleListFeedbackScope = { null },
                readState = { state },
                publish = { state = it },
            )
        try {
            exercise(owner)
        } finally {
            owner.close()
        }
    }

    private fun TestScope.create(owner: ProjectListOwner): String {
        owner.createProject("Research", null, null, null)
        runCurrent()
        assertTrue(state.hasConfirmedCreation)
        owner.dismissProjectCreation()
        return state.rows.single().id
    }

    private fun assertDeleted(owner: ProjectListOwner, id: String) {
        assertEquals(ChatListSource.Network, state.source)
        assertEquals(ChatReadPhase.Ready, state.phase)
        assertTrue(state.rows.isEmpty())
        assertTrue(owner.authoritativeProjects().isEmpty())
        assertTrue(state.isDeletedForDraft(id))
    }

    @Test
    fun snapshotAfterDeletionRetiresTheReceiptEvenWithoutProjectEvents() = projectTest { owner ->
        owner.refresh()
        advanceUntilIdle()
        val id = create(owner)
        advanceUntilIdle()
        assertEquals(ChatReadPhase.Failed, state.phase)
        assertEquals(id, state.rows.single().id)

        service.projectSnapshotRead = { snapshot }
        owner.refresh()
        advanceUntilIdle()
        assertDeleted(owner, id)
    }

    @Test
    fun retryCanObserveDeletionOfAProjectCreatedDuringBackoff() = projectTest { owner ->
        owner.refresh()
        runCurrent()
        val id = create(owner)
        service.projectSnapshotRead = { snapshot }
        advanceUntilIdle()
        assertDeleted(owner, id)
    }

    @Test
    fun replayFromZeroRetiresTheReceiptWhenCreationAndDeletionArriveTogether() =
        projectTest { owner ->
            val id = create(owner)
            service.projectSnapshotRead = { EmptyProjectSnapshot }
            service.projectEventsRead = {
                projectEvents(
                    projectEvent(Kind.CREATED, "Research", id = id, projectId = id),
                    projectEvent(Kind.DELETED, seqId = 2, projectId = id),
                )
            }
            advanceUntilIdle()
            assertDeleted(owner, id)
        }

    @Test
    fun olderReadKeepsTheReceiptUntilTheLiveRowArrives() = projectTest { owner ->
        val older = deferred<ProjectEvents>()
        val catchUp = deferred<ProjectEvents>()
        service.projectSnapshotRead = { snapshot }
        service.projectEventsRead = { older.await() }
        owner.refresh()
        runCurrent()
        val id = create(owner)

        service.projectEventsRead = { catchUp.await() }
        complete(older, EmptyProjectEvents)
        assertEquals(id, state.rows.single().id)
        assertEquals(id, owner.authoritativeProjects().single().id)

        val created = projectEvent(Kind.CREATED, "Research", id = id, seqId = 3, projectId = id)
        val renamed = projectEvent(Kind.RENAMED, "Field notes", AltEventId, 4, id)
        complete(catchUp, projectEvents(created, renamed))
        assertEquals(ChatReadPhase.Ready, state.phase)
        assertEquals("Field notes", state.rows.single().name)
        assertEquals(state.rows, owner.authoritativeProjects())
        assertFalse(state.isDeletedForDraft(id))
    }
}
