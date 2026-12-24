@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue as IndicatorValue
import ai.okou.android.api.generated.ProjectEventsEventsItemKind as ProjectEventKind
import ai.okou.android.api.generated.ProjectSnapshot
import ai.okou.android.api.generated.ProjectSnapshotVariant1
import ai.okou.android.api.generated.ReadState
import ai.okou.android.chat.ChatListFilter as Filter
import ai.okou.android.chat.ChatReadPhase as Phase
import ai.okou.android.chat.ChatRowAction as Action
import ai.okou.android.chatEventWire
import ai.okou.android.runStep
import android.database.SQLException
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

internal class ChatListDiskCacheIntegrationTest : ChatListWorkspaceTestFixture() {
    private fun researchProjectService() =
        Service().apply {
            projectSnapshotRead = { singleProjectSnapshot("Research") }
            projectEventsRead = { EmptyProjectEvents }
        }

    @Test
    fun nonCooperativeRetiredResponseCannotPublishOrOverwriteTheReplacementCache() = runTest {
        val oldStore = ViewModelStore()
        val newStore = ViewModelStore()
        val response = deferred<ChatEvents>()
        withMainDispatcher(oldStore, newStore, onFinally = { response.complete(page()) }) {
            dispatcher ->
            val cache = cache(temporary.newFolder(), dispatcher)
            val oldService =
                Service().apply { listRead = { withContext(NonCancellable) { response.await() } } }
            val old = createModel(oldStore, oldService, cache, dispatcher)
            refreshAll(old)
            oldStore.clear()
            val replacement =
                createModel(
                    newStore,
                    Service().apply { listRead = { page(23) } },
                    cache,
                    dispatcher,
                    workspace = identity.copy(sessionId = "new-session"),
                )
            refreshAll(replacement, settle = true)
            assertEquals(ChatListSource.Network, replacement.state.source)
            complete(response, page(), settle = true)
            assertNull(old.state.confirmedAt)
            assertEquals("Personal chat", replacement.singleThread.title)
            newStore.clear()
            cache.withLease { assertEquals(23L, checkNotNull(it.load()).checkpoint.cursor.seqId) }
        }
    }

    @Test
    fun cachedChatsStayInTheirScopeUntilProjectMetadataAndChatMembershipConverge() = runTest {
        val root = temporary.newFolder()
        val cache = testCache(root)
        val project = confirmedProject()
        val cachedPage = page(chatEventWire(), projectMemberEvent(18, id = AltEventId))
        cache.withLease { it.save(checkpointOf(cachedPage), 100) }
        cache.saveProjectCheckpoint(project)
        execute(root, "UPDATE project_snapshot SET payload = 'invalid JSON'")
        val projectResponse = deferred<ProjectSnapshot>()
        val chatResponse = deferred<ChatEvents>()
        var projectTail = EmptyProjectEvents
        val service =
            Service().apply {
                eventsRead = { chatResponse.await() }
                projectSnapshotRead = { projectResponse.await() }
                projectEventsRead = { projectTail }
            }
        withRefreshedModel(service, chatCache = cache) { model ->
            val cached = model.state
            assertEquals(ChatListSource.Cache, cached.source)
            assertEquals(Phase.Loading, cached.projectsPhase)
            assertNull(cached.projectsSource)
            val (awaitingProject, outside) = chatListGroups(cached)
            assertNull(awaitingProject.project)
            assertEquals(CHAT_PROJECT, awaitingProject.projectId)
            assertEquals(CHAT_IN_PROJECT, awaitingProject.threads.single().id)
            assertEquals(CHAT_PERSONAL, outside.threads.single().id)
            complete(projectResponse, singleProjectSnapshot("Research"))
            val ready = model.state
            assertEquals(project, chatListGroups(ready).first().project)
            assertEquals(ChatListSource.Cache, ready.source)
            projectTail =
                projectEvents(
                    projectEvent(
                        kind = ProjectEventKind.DELETED,
                        name = project.name,
                        id = "99999999-9999-4999-8999-999999999999",
                    ),
                )
            refreshMetadata(model)
            val afterDeletion = model.state
            assertEquals(Phase.Ready, afterDeletion.projectsPhase)
            assertEquals(ChatListSource.Network, afterDeletion.projectsSource)
            assertEquals(awaitingProject, chatListGroups(afterDeletion).first())
            assertEquals(outside, chatListGroups(afterDeletion).last())
            complete(
                chatResponse,
                page(
                    projectMemberEvent(
                        19,
                        projectId = null,
                        id = HISTORY_LAST_EVENT,
                        kind = "project_updated",
                    ),
                ),
            )
            val detached = chatListGroups(model.state).single()
            assertNull(detached.projectId)
            assertEquals(bothChats.toSet(), detached.threads.map { it.id }.toSet())
        }
    }

    @Test
    fun relaunchRestoresUnreadAndAnInFlightRefreshCannotUndoALocalRead() = runTest {
        val root = temporary.newFolder()
        val originalStore = ViewModelStore()
        val relaunchedStore = ViewModelStore()
        val initial =
            Indicators(
                mapOf(
                    CHAT_PERSONAL to IndicatorValue.UNREAD,
                    CHAT_IN_PROJECT to IndicatorValue.ACTIVE,
                ),
                mapOf(CHAT_PERSONAL to CHAT_DATE),
            )
        val stale = deferred<Indicators>()
        val readback = deferred<Indicators>()
        var indicatorReads = 0
        var readWrites = 0
        val service =
            Service().apply {
                readWrite = { threadId, _ ->
                    assertEquals(CHAT_PERSONAL, threadId)
                    readWrites++
                    ReadState(CHAT_DATE)
                }
                statusRead = {
                    when (++indicatorReads) {
                        1 -> initial
                        2 -> stale.await()
                        else -> readback.await()
                    }
                }
            }
        withMainDispatcher(originalStore, relaunchedStore) { dispatcher ->
            val cache = cache(root, dispatcher)
            val original = unreadModel(originalStore, cache, service, dispatcher) { 1_000_000L }
            refreshAll(original)
            assertEquals(initial, original.state.indicators)
            runStep { originalStore.clear() }
            cache.close()
            val relaunched =
                unreadModel(relaunchedStore, cache(root, dispatcher), service, dispatcher) {
                    1_010_000L
                }
            relaunched.refresh()
            runStep { relaunched.selectFilter(Filter.Unread) }
            val restored = relaunched.state
            assertEquals(Phase.Loading, restored.indicatorsPhase)
            assertNull(restored.indicators)
            assertEquals(setOf(CHAT_PERSONAL), restored.unreadChatIds())
            assertEquals(listOf(CHAT_PERSONAL), restored.groupThreadIds())
            assertFalse(restored.canMarkAllRead())
            runRowAction(relaunched, Action.MarkRead)
            assertEquals(1, readWrites)
            assertFalse(relaunched.isUnread())
            complete(stale, initial)
            assertFalse(relaunched.isUnread())
            assertEquals(3, indicatorReads)
            val newer = "2099-01-01T00:00:00.000Z"
            complete(readback, initial.copy(unreadAt = mapOf(CHAT_PERSONAL to newer)))
            assertEquals(newer, relaunched.state.displayUnreadAt?.get(CHAT_PERSONAL))
            assertTrue(relaunched.isUnread())
            assertTrue(relaunched.state.readIntents.isEmpty())
            assertNull(relaunched.state.cachedUnread)
        }
    }

    @Test
    fun anOldUnreadSnapshotAndItsConfirmedEmptyReplacementSurviveRelaunch() = runTest {
        val first = ViewModelStore()
        val next = ViewModelStore()
        val afterConfirmation = ViewModelStore()
        val confirmedAt = 1_000_000L
        val unread = mapOf(CHAT_PERSONAL to CHAT_DATE)
        val service = Service().apply { statusRead = { throw IOException("offline") } }
        val wallMillis = { confirmedAt + 86_400_000L + testScheduler.currentTime }
        withMainDispatcher(first, next, afterConfirmation) { dispatcher ->
            val cache = cache(temporary.newFolder(), dispatcher)
            cache.withLease { assertTrue(it.saveUnread(CachedUnread(confirmedAt, unread))) }
            fun launch(
                store: ViewModelStore,
                prev: ViewModelStore? = null,
                unreadTab: Boolean = false,
            ): ChatListModel {
                prev?.clear()
                return unreadModel(store, cache, service, dispatcher, wallMillis).also {
                    it.refresh()
                    if (unreadTab) it.selectFilter(Filter.Unread)
                    runCurrent()
                }
            }
            val model = launch(first)
            assertEquals(Phase.Failed, model.state.indicatorsPhase)
            assertEquals(unread, model.state.displayUnreadAt)
            val relaunched = launch(next, first)
            assertEquals(Phase.Failed, relaunched.state.indicatorsPhase)
            assertEquals(unread, relaunched.state.displayUnreadAt)
            service.statusRead = { EmptyIndicators }
            refreshIndicators(relaunched)
            assertEquals(Phase.Ready, relaunched.state.indicatorsPhase)
            val emptyUnread = emptyMap<String, String>()
            assertEquals(emptyUnread, relaunched.state.displayUnreadAt)
            val pendingReply = deferred<Indicators>()
            service.statusRead = { pendingReply.await() }
            val reopened = launch(afterConfirmation, next, unreadTab = true)
            val restored = reopened.state
            assertEquals(Phase.Loading, restored.indicatorsPhase)
            assertEquals(emptyUnread, restored.displayUnreadAt)
            assertFalse(restored.waitingForUnreadIndicators)
        }
    }

    @Test
    fun legacyProjectCacheRendersThenRepairsArchiveMetadataAtTheSameCursor() = runTest {
        val root = temporary.newFolder()
        val oldCache = testCache(root)
        val project = confirmedProject(sortOrder = "a0")
        oldCache.saveProjectCheckpoint(project, 1234, CHAT_EVENT, 17)
        oldCache.close()
        execute(root, "ALTER TABLE project_scopes DROP COLUMN hasArchiveMetadata")
        execute(root, "PRAGMA user_version = 6")
        val snapshot = gate()
        var snapshotReads = 0
        val service =
            Service().apply {
                projectSnapshotRead = {
                    snapshotReads++
                    snapshot.await()
                    json.decodeFromString<ProjectSnapshot>(
                        """{"projects":[{"id":"$CHAT_PROJECT","name":"Research","sortOrder":"a0","archived":true,"lastArchivedAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":"$CHAT_EVENT","latestSeqId":17}""",
                    )
                }
            }
        val upgraded = testCache(root)
        withRefreshedModel(service, chatCache = upgraded, settle = true) { model ->
            val cached = model.state
            assertEquals(ChatListSource.Cache, cached.projectsSource)
            assertEquals(listOf(project), cached.projects)
            assertFalse(cached.projectList.canOrganize(CHAT_PROJECT))
            assertEquals(1, snapshotReads)
            release(snapshot, settle = true)
            val updated = model.state
            assertEquals(ChatListSource.Network, updated.projectsSource)
            assertEquals(
                project.copy(archived = true, lastArchivedAt = CHAT_DATE),
                updated.projects.single(),
            )
            assertTrue(updated.projectList.canOrganize(CHAT_PROJECT))
            refreshMetadata(model, settle = true)
            assertEquals(1, snapshotReads)
        }
        upgraded.withLease {
            val saved = checkNotNull(it.loadProjects())
            assertTrue(saved.hasArchiveMetadata)
            assertEquals(17L, saved.checkpoint.cursor.seqId)
            assertEquals(true, saved.checkpoint.archive.projects.single().archived)
        }
    }

    @Test
    fun unchangedProjectsSkipDiskButRetryAnEarlierFailedCommit() = runTest {
        val root = temporary.newFolder()
        val cache = testCache(root)
        val disk = testCache(root)
        var page = EmptyProjectEvents
        val service =
            Service().apply {
                projectSnapshotRead = { singleProjectSnapshot("Before") }
                projectEventsRead = { page }
            }
        withRefreshedModel(service, settle = true, chatCache = cache) { model ->
            assertEquals("Before", model.singleProject.name)
            page =
                projectEvents(
                    projectEvent(seqId = 17, projectId = CHAT_IN_PROJECT, name = "Missing project"),
                )
            refreshMetadata(model, settle = true)
            assertEquals(Phase.Failed, model.state.projectsPhase)
            assertEquals("Before", model.singleProject.name)
            page = EmptyProjectEvents
            execute(root, "UPDATE project_scopes SET confirmedAt = 1")
            refreshMetadata(model, settle = true)
            assertEquals(Phase.Ready, model.state.projectsPhase)
            disk.withLease { assertEquals(1L, it.loadProjects()?.confirmedAt) }
            execute(root, failWriteTrigger("fail_project_write", "project_scopes"))
            page = projectEvents(projectEvent(seqId = 17, name = "After"))
            refreshMetadata(model, settle = true)
            assertEquals(Phase.Ready, model.state.projectsPhase)
            assertEquals("After", model.singleProject.name)
            disk.withLease {
                val saved = checkNotNull(it.loadProjects())
                assertEquals(0L, saved.checkpoint.cursor.seqId)
                assertEquals("Before", checkNotNull(saved.rows).single().name)
            }
            execute(root, "DROP TRIGGER fail_project_write")
            page = EmptyProjectEvents
            refreshMetadata(model, settle = true)
            assertEquals("After", model.singleProject.name)
            disk.withLease {
                val saved = checkNotNull(it.loadProjects())
                assertEquals(17L, saved.checkpoint.cursor.seqId)
                assertEquals("After", checkNotNull(saved.rows).single().name)
            }
        }
    }

    @Test
    fun unchangedSyncRestoresBothListsAfterTheSharedDatabaseIsRecreated() = runTest {
        var corruptNextHistoryRead = false
        val service = researchProjectService()
        withInterceptedCache(
            onPrepare = { sql ->
                if (corruptNextHistoryRead && sql.startsWith("SELECT * FROM history_scopes")) {
                    corruptNextHistoryRead = false
                    throw SQLException("Error code: 11, message: malformed database")
                }
            },
        ) { cache ->
            withRefreshedModel(service, chatCache = cache, settle = true) { model ->
                val chats = checkNotNull(workspaceCache.load()).checkpoint
                val projects = checkNotNull(workspaceCache.loadProjects()).checkpoint
                corruptNextHistoryRead = true
                assertNull(workspaceCache.loadHistory(CHAT_PERSONAL))
                assertNull(workspaceCache.load())
                assertNull(workspaceCache.loadProjects())
                assertEquals("Personal chat", model.singleThread.title)
                assertEquals("Research", model.singleProject.name)
                service.listRead = { EmptyChatEvents }
                refreshAll(model, settle = true)
                assertEquals(chats, workspaceCache.load()?.checkpoint)
                assertEquals(projects, workspaceCache.loadProjects()?.checkpoint)
            }
        }
    }

    @Test
    fun corruptWriteRecoveryRecordsTheNewEpochForLaterUnchangedSyncs() = runTest {
        var corruptNextChatWrite = false
        var corruptNextProjectWrite = false
        var chatScopeInserts = 0
        var projectScopeInserts = 0
        val service = researchProjectService()
        withInterceptedCache(
            onPrepare = { sql ->
                if (sql.contains("INSERT") && sql.contains("chat_scopes")) {
                    if (corruptNextChatWrite) {
                        corruptNextChatWrite = false
                        throw SQLException("Error code: 11, message: malformed database")
                    }
                    chatScopeInserts++
                }
                if (sql.contains("INSERT") && sql.contains("project_scopes")) {
                    if (corruptNextProjectWrite) {
                        corruptNextProjectWrite = false
                        throw SQLException("Error code: 11, message: malformed database")
                    }
                    projectScopeInserts++
                }
            },
        ) { cache ->
            withCatchUpModel(service, chatCache = cache) { model ->
                corruptNextChatWrite = true
                refreshList(model, settle = true)
                assertEquals(1, chatScopeInserts)
                val chats = checkNotNull(workspaceCache.load()).checkpoint
                service.listRead = { EmptyChatEvents }
                chatScopeInserts = 0
                refreshList(model, settle = true)
                assertEquals(0, chatScopeInserts)
                corruptNextProjectWrite = true
                refreshMetadata(model, settle = true)
                assertEquals(1, projectScopeInserts)
                val projects = checkNotNull(workspaceCache.loadProjects()).checkpoint
                projectScopeInserts = 0
                refreshMetadata(model, settle = true)
                assertEquals(0, projectScopeInserts)
                // Project write corruption recreated the shared DB, so the next unchanged chat
                // sync repopulates chats once and returns to the fast path afterward.
                refreshList(model, settle = true)
                assertEquals(1, chatScopeInserts)
                assertEquals(chats, workspaceCache.load()?.checkpoint)
                assertEquals(projects, workspaceCache.loadProjects()?.checkpoint)
                chatScopeInserts = 0
                refreshList(model, settle = true)
                assertEquals(0, chatScopeInserts)
            }
        }
    }

    @Test
    fun projectRefreshPrefersNewerDiskCheckpoint() = runTest {
        val root = temporary.newFolder()
        val modelCache = testCache(root)
        val diskCache = testCache(root)
        val fromDisk = confirmedProject("From disk")
        val service =
            Service().apply {
                projectSnapshotRead = {
                    diskCache.saveProjectCheckpoint(fromDisk, 100, CHAT_EVENT, 17)
                    ProjectSnapshotVariant1(emptyList(), null, 0)
                }
                projectEventsRead = { EmptyProjectEvents }
            }
        withRefreshedModel(service, settle = true, chatCache = modelCache) { model ->
            assertEquals(listOf(fromDisk), model.state.projects)
        }
    }

    @Test
    fun unchangedRefreshRenewsTimeAndRetriesUnsavedRows() = runTest {
        val root = temporary.newFolder()
        val cache = testCache(root)
        val disk = testCache(root)
        var confirmedAt = 10_000L
        val service = Service()
        withRefreshedModel(
            service,
            settle = true,
            chatCache = cache,
            wallMillis = { confirmedAt },
        ) { model ->
            val initial = model.state
            assertEquals(Phase.Ready, initial.listPhase)
            execute(root, failWriteTrigger("fail_chat_write", "chat_scopes"))
            confirmedAt += 1_000L
            refreshAll(model, settle = true)
            assertEquals(Phase.Ready, model.state.listPhase)
            assertEquals(confirmedAt, model.state.confirmedAt)
            assertSame(initial.threads, model.state.threads)
            assertSame(initial.threadsByRecency, model.state.threadsByRecency)
            disk.withLease { assertEquals(confirmedAt, it.load()?.confirmedAt) }
            service.listRead = { page(renamedEvent(23, "Updated", AltEventId)) }
            refreshList(model, settle = true)
            val unsaved = model.state
            assertEquals(Phase.Ready, unsaved.listPhase)
            assertEquals("Updated", unsaved.threads.single().title)
            disk.withLease { assertEquals("Personal chat", it.savedChatTitle()) }
            execute(root, "DROP TRIGGER fail_chat_write")
            service.listRead = { EmptyChatEvents }
            confirmedAt += 1_000L
            refreshList(model, settle = true)
            assertSame(unsaved.threads, model.state.threads)
            assertEquals(confirmedAt, model.state.confirmedAt)
            disk.withLease {
                assertEquals(23L, checkNotNull(it.load()).checkpoint.cursor.seqId)
                assertEquals("Updated", it.savedChatTitle())
            }
        }
    }

    @Test
    fun cacheStartupUsesNewerStoredCheckpointAndToleratesFirstWriteFailure() = runTest {
        val cache = testCache()
        val checkpoint = checkpointOf(page(chatEventWire(seq = 23, title = "Newer on disk")))
        cache.withLease { it.save(checkpoint, 1234) }
        withCatchUpModel(Service(), chatCache = cache) { model ->
            refreshList(model, settle = true)
            val state = model.state
            assertEquals(Phase.Ready, state.listPhase)
            assertEquals(listOf("Newer on disk"), state.threads.map { it.title })
            assertEquals(1234L, state.confirmedAt)
        }
        val blocked = testCache(temporary.newFile())
        withRefreshedModel(
            Service(),
            settle = true,
            chatCache = blocked,
            onFailure = { fail("Cache failure must not retire the workspace") },
        ) { model ->
            assertEquals(Phase.Ready, model.state.listPhase)
            assertEquals("Personal chat", model.singleThread.title)
            assertEquals(ChatListSource.Network, model.state.source)
        }
    }

    @Test
    fun networkListBecomesVisibleOnlyAfterTheDiskWriteCommits() = runTest {
        val store = ViewModelStore()
        val entered = gate()
        val release = CountDownLatch(1)
        val holdWrite = AtomicBoolean(false)
        var owner: Job? = null
        withMainDispatcher(
            store,
            onFinally = { release.countDown() },
            afterClear = { owner?.join() },
        ) { dispatcher ->
            val cache = cache(temporary.newFolder())
            val service = Service().apply { listRead = { page().also { holdWrite.set(true) } } }
            val authorized = {
                if (
                    Thread.currentThread().name.startsWith("DefaultDispatcher") &&
                        holdWrite.compareAndSet(true, false)
                ) {
                    entered.complete(Unit)
                    release.await()
                }
                true
            }
            val model = createModel(store, service, cache, dispatcher, authorized = authorized)
            owner = model.viewModelScope.coroutineContext[Job]
            model.refreshList()
            entered.await()
            assertEquals(Phase.Loading, model.state.listPhase)
            assertNull(model.state.source)
            assertTrue(model.state.threads.isEmpty())
            release.countDown()
            val published = model.uiState.first { it.listPhase == Phase.Ready }
            assertEquals(ChatListSource.Network, published.source)
            assertEquals("Personal chat", published.threads.single().title)
            store.clear()
            owner?.join()
            cache.withLease {
                assertEquals(published.confirmedAt, it.load()?.confirmedAt)
                assertEquals(published.threads, replayChats(checkNotNull(it.load()).checkpoint))
            }
        }
    }
}
