@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.widget

import ai.okou.android.AppFilesFixture
import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ChatReplayFixture
import ai.okou.android.SuspendGate
import ai.okou.android.TestChatComposerService
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.ProjectSnapshot
import ai.okou.android.api.generated.ProjectSnapshotVariant1
import ai.okou.android.api.httpError
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatListTestSteps
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.EmptyChatEvents
import ai.okou.android.chat.EmptyIndicators
import ai.okou.android.chat.FakeChatListService
import ai.okou.android.chat.InMemoryChatListCache
import ai.okou.android.chat.ServerDraftTarget
import ai.okou.android.chat.TestJson
import ai.okou.android.chat.activeIndicators
import ai.okou.android.chat.archiveEvent
import ai.okou.android.chat.complete
import ai.okou.android.chat.composerSendActions
import ai.okou.android.chat.deferred
import ai.okou.android.chat.listOnlyModel
import ai.okou.android.chat.plainDraftDocument
import ai.okou.android.chat.projectEvents
import ai.okou.android.chat.projectItem
import ai.okou.android.chat.reject
import ai.okou.android.chat.seqId
import ai.okou.android.chat.singleProject
import ai.okou.android.chat.state
import ai.okou.android.chatEventWire
import ai.okou.android.entry.AndroidDynamicShortcutStore
import ai.okou.android.entry.DynamicShortcutStore
import ai.okou.android.entry.HomeScreenSource
import ai.okou.android.entry.HomeScreenSync
import ai.okou.android.entry.OkouDynamicShortcutPublisher
import ai.okou.android.push.AndroidPushPayload
import ai.okou.android.push.AndroidPushRunStatus
import ai.okou.android.testConfirmedChat
import ai.okou.android.testModel
import ai.okou.android.withTestMain
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class WidgetPushComposerService : ChatComposerService by TestChatComposerService() {
    val drafts = ConcurrentHashMap<ServerDraftTarget, ComposerDraft>()

    override suspend fun composerDraft(target: ServerDraftTarget): ComposerDraft =
        drafts[target] ?: plainDraftDocument("")

    override suspend fun saveComposerDraft(target: ServerDraftTarget, text: String) {
        drafts[target] = plainDraftDocument(text)
    }
}

private class WidgetPushHarness(
    val listService: FakeChatListService,
    val chats: ChatListModel,
    val composer: ChatComposerModel,
    val widgetStore: InMemoryWidgetSnapshotStore,
    val publisher: StatusChatsWidgetPublisher,
    val refreshes: MutableList<StatusChatsWidgetSnapshot?>,
    val setAllowFailure: (Boolean) -> Unit,
)

internal class HomeScreenWidgetPushReconciliationTest : AppFilesFixture(), ChatListTestSteps {
    private val identity =
        WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")

    private fun eventsPage(vararg events: String): ChatEvents =
        TestJson.decodeFromString("""{"events":[${events.joinToString(",")}],"hasMore":false}""")

    private fun pushPayload(
        threadId: String = CHAT_IN_PROJECT,
        userId: String = identity.userId,
        workspaceId: String = identity.workspaceId,
        title: String = "Delayed push title",
        status: AndroidPushRunStatus = AndroidPushRunStatus.Completed,
    ): AndroidPushPayload =
        AndroidPushPayload(
            version = 1,
            userId = userId,
            workspaceId = workspaceId,
            threadId = threadId,
            runId = "run-delayed",
            status = status,
            notificationId = "run-delayed:${status.wireValue}",
            title = title,
            body = "Done",
        )

    private fun initialEvents(archiveSecond: Boolean): ChatEvents {
        val alpha =
            chatEventWire(id = seqId(1), seq = 1, thread = CHAT_PERSONAL, title = "Alpha")
                .replace(CHAT_DATE, "2026-12-17T10:00:00.000Z")
        val zeta =
            chatEventWire(id = seqId(2), seq = 2, thread = CHAT_IN_PROJECT, title = "Zeta")
                .replace(CHAT_DATE, "2026-12-17T09:00:00.000Z")
        return if (archiveSecond) {
            eventsPage(alpha, zeta, archiveEvent(seq = 3, id = seqId(3), thread = CHAT_IN_PROJECT))
        } else {
            eventsPage(alpha, zeta)
        }
    }

    private suspend fun TestScope.runHarness(
        archiveSecond: Boolean = false,
        wallMillis: () -> Long,
        shortcutStore: DynamicShortcutStore? = null,
        prepare: suspend FakeChatListService.(InMemoryChatListCache) -> Unit = {},
        block: suspend WidgetPushHarness.() -> Unit,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = ViewModelStore()
        val journalStore =
            ComposerJournalStore(
                ApplicationProvider.getApplicationContext(),
                temporary.newFolder(),
                dispatcher,
            )
        val widgetStore = InMemoryWidgetSnapshotStore()
        val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
        val publisher =
            StatusChatsWidgetPublisher(
                store = widgetStore,
                untitledLabel = { "New chat" },
                onChanged = { refreshes += it },
                clock = wallMillis,
                ioDispatcher = dispatcher,
            )
        val syncScope = CoroutineScope(SupervisorJob() + dispatcher)
        val shortcuts = shortcutStore?.let {
            OkouDynamicShortcutPublisher(it, dispatcher) { "New chat" }
        }
        val homeSync =
            HomeScreenSync(
                scope = syncScope,
                dynamicShortcuts = { shortcuts },
                widgetSnapshot = { publisher },
                projectionDispatcher = dispatcher,
            )
        val initial = initialEvents(archiveSecond)
        val listService =
            FakeChatListService().apply {
                eventsRead = { since -> if (since == null) initial else EmptyChatEvents }
                statusRead = { EmptyIndicators }
            }
        val composerService = WidgetPushComposerService()
        var allowFailure = false
        withTestMain(dispatcher) {
            try {
                val cache = InMemoryChatListCache()
                listService.prepare(cache)
                val chats = store.testModel {
                    listOnlyModel(
                        service = listService,
                        cache = cache,
                        projectCache = cache,
                        identity = identity,
                        dispatcher = dispatcher,
                        readDetail = { error("Unexpected thread detail") },
                        monotonicMillis = { testScheduler.currentTime },
                        wallMillis = wallMillis,
                        onFailure = { error -> if (!allowFailure) throw error },
                    )
                }
                val composer =
                    ChatComposerModel(
                            service = composerService,
                            store = journalStore,
                            identity = identity,
                            authorized = { true },
                            onFailure = { throw it },
                            accepted = {},
                            sendActions = chats.composerSendActions(),
                        )
                        .also { store.put("composer", it) }
                homeSync.update(this, HomeScreenSource.Active(identity, chats, composer))
                chats.refresh()
                advanceUntilIdle()
                WidgetPushHarness(
                        listService = listService,
                        chats = chats,
                        composer = composer,
                        widgetStore = widgetStore,
                        publisher = publisher,
                        refreshes = refreshes,
                        setAllowFailure = { allowFailure = it },
                    )
                    .block()
            } finally {
                homeSync.close()
                syncScope.cancel()
                store.clear()
                runCurrent()
                journalStore.close()
            }
        }
    }

    @Test
    fun widgetAndShortcutsShowGroupedChatsOnlyWhenTheirProjectIsKnownAndActive() = runTest {
        val chatRead = deferred<ChatEvents>()
        val projectRead = deferred<ProjectSnapshot>()
        var shortcutTitles = emptyList<String>()
        val shortcuts =
            AndroidDynamicShortcutStore(
                ApplicationProvider.getApplicationContext(),
                applyShortcuts = { entries ->
                    shortcutTitles = entries.map { it.shortLabel.toString() }
                    true
                },
                removeAllShortcuts = { shortcutTitles = emptyList() },
                readShortcuts = { emptyList() },
            )
        runHarness(
            wallMillis = { 1_000L },
            shortcutStore = shortcuts,
            prepare = { cache ->
                val rows =
                    listOf(
                        testConfirmedChat(CHAT_PERSONAL, "Outside"),
                        testConfirmedChat(CHAT_IN_PROJECT, "Child", projectId = CHAT_PROJECT),
                    )
                cache.save(ChatReplayFixture.snapshot(rows), confirmedAt = 500L)
                eventsRead = { chatRead.await() }
                projectSnapshotRead = { projectRead.await() }
                statusRead = { activeIndicators(CHAT_IN_PROJECT) }
            },
        ) {
            fun assertPublished(titles: List<String>, working: Int) {
                val widget = checkNotNull(widgetStore.peekCached())
                assertEquals(titles, widget.chats.map { it.title })
                assertEquals(working, widget.workingCount)
                assertEquals(titles, shortcutTitles)
            }

            val outside = listOf("Outside")
            assertEquals(ChatListSource.Cache, chats.state.source)
            assertEquals(ChatReadPhase.Loading, chats.state.projectsPhase)
            assertEquals(setOf("Outside", "Child"), chats.state.threads.map { it.title }.toSet())
            assertPublished(outside, 0)

            setAllowFailure(true)
            reject(projectRead, IOException("offline"))
            setAllowFailure(false)
            assertEquals(ChatReadPhase.Failed, chats.state.projectsPhase)
            assertPublished(outside, 0)

            complete(chatRead, EmptyChatEvents)
            assertEquals(ChatListSource.Network, chats.state.source)
            assertPublished(outside, 0)

            listService.projectSnapshotRead = {
                ProjectSnapshotVariant1(listOf(projectItem().copy(archived = true)), null, 0)
            }
            refreshMetadata(chats)
            assertEquals(true, chats.singleProject.archived)
            assertPublished(outside, 0)

            listService.projectEventsRead = {
                projectEvents(projectEvent(name = "Research", archived = false))
            }
            refreshMetadata(chats)
            assertPublished(listOf("Child", "Outside"), 1)
        }
    }

    @Test
    fun delayedPushForReadChatReconcilesAfterEquivalentForegroundAndIndicatorConfirmations() =
        runTest {
            var now = 1_000L
            runHarness(archiveSecond = false, wallMillis = { now }) {
                assertEquals(1, refreshes.size)
                assertEquals(0, checkNotNull(widgetStore.read()).unreadCount)
                assertEquals(
                    listOf(CHAT_PERSONAL, CHAT_IN_PROJECT),
                    checkNotNull(widgetStore.read()).chats.map { it.threadId },
                )

                // Delayed completion push marks already-read Zeta unread at the top of the widget.
                assertTrue(publisher.onRunPushReceived(pushPayload(title = "Zeta")))
                assertEquals(2, refreshes.size)
                val pushed = checkNotNull(widgetStore.read())
                assertEquals(1, pushed.unreadCount)
                assertEquals(CHAT_IN_PROJECT, pushed.chats.first().threadId)
                assertEquals(WidgetChatState.Unread, pushed.chats.first().state)

                // Same owner returns to foreground with an equivalent confirmation.
                now = 2_000L
                chats.refresh()
                advanceUntilIdle()

                val reconciled = checkNotNull(widgetStore.read())
                assertEquals(3, refreshes.size)
                assertEquals(reconciled, refreshes.last())
                assertEquals(0, reconciled.unreadCount)
                assertEquals(
                    listOf(CHAT_PERSONAL, CHAT_IN_PROJECT),
                    reconciled.chats.map { it.threadId },
                )
                assertTrue(reconciled.chats.all { it.state == WidgetChatState.Idle })

                // A second delayed push also reconciles on an indicators-only refresh even when
                // wallMillis does not advance.
                assertTrue(
                    publisher.onRunPushReceived(
                        pushPayload(title = "Zeta", status = AndroidPushRunStatus.Failed),
                    ),
                )
                assertEquals(4, refreshes.size)
                assertEquals(1, checkNotNull(widgetStore.read()).unreadCount)

                chats.refreshIndicators()
                advanceUntilIdle()

                val afterIndicatorRefresh = checkNotNull(widgetStore.read())
                assertEquals(5, refreshes.size)
                assertEquals(afterIndicatorRefresh, refreshes.last())
                assertEquals(0, afterIndicatorRefresh.unreadCount)
                assertTrue(afterIndicatorRefresh.chats.all { it.state == WidgetChatState.Idle })
            }
        }

    @Test
    fun delayedPushForArchivedChatDisappearsAfterEquivalentConfirmation() = runTest {
        var now = 1_000L
        runHarness(archiveSecond = true, wallMillis = { now }) {
            assertEquals(1, refreshes.size)
            assertEquals(0, checkNotNull(widgetStore.read()).unreadCount)
            assertEquals(
                listOf(CHAT_PERSONAL),
                checkNotNull(widgetStore.read()).chats.map { it.threadId },
            )

            assertTrue(publisher.onRunPushReceived(pushPayload(title = "Archived Zeta")))
            assertEquals(2, refreshes.size)
            val pushed = checkNotNull(widgetStore.read())
            assertEquals(1, pushed.unreadCount)
            assertEquals(listOf(CHAT_IN_PROJECT, CHAT_PERSONAL), pushed.chats.map { it.threadId })

            // Equivalent confirmation on the same owner removes the archived chat without a rename.
            now = 2_000L
            chats.refresh()
            advanceUntilIdle()

            val reconciled = checkNotNull(widgetStore.read())
            assertEquals(3, refreshes.size)
            assertEquals(reconciled, refreshes.last())
            assertEquals(0, reconciled.unreadCount)
            assertEquals(listOf(CHAT_PERSONAL), reconciled.chats.map { it.threadId })
        }
    }

    @Test
    fun cancelledDelayedPushForArchivedChatReconcilesOnEquivalentConfirmationAndDeduplicates() =
        runTest {
            var now = 1_000L
            runHarness(archiveSecond = true, wallMillis = { now }) {
                assertEquals(1, widgetStore.writeCount)
                assertEquals(1, refreshes.size)
                assertEquals(0, checkNotNull(widgetStore.read()).unreadCount)
                assertEquals(
                    listOf(CHAT_PERSONAL),
                    checkNotNull(widgetStore.read()).chats.map { it.threadId },
                )

                val pushGate = SuspendGate()
                widgetStore.afterCacheUpdate = { pushGate.hold() }
                var cancelled = false
                val pushJob = launch {
                    try {
                        publisher.onRunPushReceived(pushPayload(title = "Archived Zeta"))
                    } catch (error: CancellationException) {
                        cancelled = true
                        throw error
                    }
                }
                pushGate.started.await()
                pushJob.cancel()
                pushJob.join()
                widgetStore.afterCacheUpdate = {}

                assertTrue(cancelled)
                assertEquals(2, widgetStore.writeCount)
                assertEquals(1, refreshes.size)
                val stale = checkNotNull(widgetStore.read())
                assertEquals(1, stale.unreadCount)
                assertEquals(
                    listOf(CHAT_IN_PROJECT, CHAT_PERSONAL),
                    stale.chats.map { it.threadId },
                )

                // First equivalent foreground confirmation overwrites the stale cached push.
                now = 2_000L
                chats.refresh()
                advanceUntilIdle()

                val reconciled = checkNotNull(widgetStore.read())
                assertEquals(3, widgetStore.writeCount)
                assertEquals(2, refreshes.size)
                assertEquals(reconciled, refreshes.last())
                assertEquals(0, reconciled.unreadCount)
                assertEquals(listOf(CHAT_PERSONAL), reconciled.chats.map { it.threadId })

                // Subsequent equivalent confirmation is deduplicated again with no extra write.
                now = 3_000L
                chats.refresh()
                advanceUntilIdle()

                assertEquals(3, widgetStore.writeCount)
                assertEquals(2, refreshes.size)
            }
        }

    @Test
    fun backgroundPushSurvivesFailedRefreshFilterChangesKeystrokesAndRejectsForeignWorkspace() =
        runTest {
            var now = 1_000L
            runHarness(archiveSecond = false, wallMillis = { now }) {
                // Unchanged confirmation without a prior push is a zero-write, zero-callback no-op.
                now = 1_500L
                chats.refresh()
                advanceUntilIdle()
                assertEquals(1, widgetStore.writeCount)
                assertEquals(1, refreshes.size)

                // Foreign workspace or user push is ignored.
                assertFalse(publisher.onRunPushReceived(pushPayload(workspaceId = "org-b")))
                assertFalse(publisher.onRunPushReceived(pushPayload(userId = "user-b")))
                assertEquals(1, widgetStore.writeCount)

                // Matching background push updates the widget.
                assertTrue(publisher.onRunPushReceived(pushPayload(title = "Zeta")))
                assertEquals(2, widgetStore.writeCount)
                assertEquals(2, refreshes.size)
                assertEquals(1, checkNotNull(widgetStore.read()).unreadCount)

                // Non-confirmation filter changes and failed refreshes keep the background push.
                chats.selectFilter(ChatListFilter.Archived)
                advanceUntilIdle()
                setAllowFailure(true)
                listService.eventsRead = { throw httpError(400) }
                listService.statusRead = { throw httpError(400) }
                chats.refresh()
                advanceUntilIdle()
                assertEquals(2, widgetStore.writeCount)
                assertEquals(2, refreshes.size)
                assertEquals(1, checkNotNull(widgetStore.read()).unreadCount)

                // Composer keystrokes in New Chat do not publish or wipe the background push.
                val newChat = ComposerTarget()
                composer.open(newChat)
                composer.edit(newChat, "h")
                composer.edit(newChat, "he")
                composer.edit(newChat, "hel")
                advanceUntilIdle()
                assertEquals(2, widgetStore.writeCount)
                assertEquals(2, refreshes.size)
                assertEquals(1, checkNotNull(widgetStore.read()).unreadCount)

                // Once refresh succeeds again, authoritative state reconciles the widget.
                setAllowFailure(false)
                listService.eventsRead = { EmptyChatEvents }
                listService.statusRead = { EmptyIndicators }
                now = 2_000L
                chats.refresh()
                advanceUntilIdle()
                assertEquals(3, widgetStore.writeCount)
                assertEquals(3, refreshes.size)
                assertEquals(0, checkNotNull(widgetStore.read()).unreadCount)
                assertEquals(widgetStore.read(), refreshes.last())

                // Subsequent keystrokes in an existing thread draft do not publish per keystroke.
                val threadTarget = ComposerTarget(threadId = CHAT_PERSONAL)
                composer.open(threadTarget)
                advanceUntilIdle()
                composer.edit(threadTarget, "a")
                advanceUntilIdle()
                assertEquals(4, widgetStore.writeCount)
                assertEquals(4, refreshes.size)
                assertTrue(checkNotNull(widgetStore.read()).chats.first().hasDraft)
                composer.edit(threadTarget, "ab")
                composer.edit(threadTarget, "abc")
                advanceUntilIdle()
                assertEquals(4, widgetStore.writeCount)
                assertEquals(4, refreshes.size)
            }
        }
}
