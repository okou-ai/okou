package ai.okou.android.push

import ai.okou.android.TestChatService
import ai.okou.android.TestOkouApplication
import ai.okou.android.TestRealtimeService
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.ProjectSnapshotVariant1
import ai.okou.android.api.generated.ProjectSnapshotVariant1ProjectsItem
import ai.okou.android.api.generated.ReadState
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.canMarkAllRead
import ai.okou.android.chatEventWire
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ChatListNotificationReconcileTest {
    @get:Rule val temporary = TemporaryFolder()

    @After
    fun resetMain() {
        Dispatchers.resetMain()
    }

    @Test
    fun chatListMutationsAndAblySignalsTriggerNotificationReconciliation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val threadId = "11111111-1111-4111-8111-111111111111"
        val triggers = mutableListOf<Long>()
        val events =
            mutableListOf(
                1L to
                    chatEventWire(
                        id = "10000000-0000-4000-8000-000000000001",
                        seq = 1L,
                        thread = threadId,
                        kind = "created",
                        title = "Test",
                    ),
            )
        var nextSeq = 1L
        fun appendEvent(id: String, kind: String, extra: String = "") {
            val seq = ++nextSeq
            events +=
                seq to
                    chatEventWire(id = id, seq = seq, thread = threadId, kind = kind, extra = extra)
        }
        val realtime = TestRealtimeService()
        val service =
            object : TestChatService() {
                override suspend fun chatEvents(since: Long?): ChatEvents {
                    val floor = since ?: 0L
                    val raw = events.filter { it.first > floor }.joinToString(",") { it.second }
                    return Json.decodeFromString("""{"events":[$raw],"hasMore":false}""")
                }

                override suspend fun indicators(): Indicators =
                    Indicators(
                        threads = mapOf(threadId to IndicatorsThreadsValue.UNREAD),
                        unreadAt = mapOf(threadId to "2026-01-01T00:00:00Z"),
                    )

                override suspend fun markRead(
                    threadId: String,
                    throughEventId: String?,
                ): ReadState = ReadState("2026-01-02T00:00:00Z")

                override suspend fun markAllRead() = Unit

                override suspend fun setMuted(threadId: String, muted: Boolean, eventId: String) {
                    appendEvent(eventId, "sort_touched", ""","muted":$muted""")
                }

                override suspend fun setArchived(
                    threadId: String,
                    archived: Boolean,
                    eventId: String,
                ) {
                    appendEvent(eventId, if (archived) "archived" else "unarchived")
                }

                override suspend fun deleteThread(threadId: String, eventId: String) {
                    appendEvent(eventId, "deleted")
                }

                override suspend fun projectSnapshot() =
                    ProjectSnapshotVariant1(
                        listOf(
                            ProjectSnapshotVariant1ProjectsItem(
                                "22222222-2222-4222-8222-222222222222",
                                "Project A",
                                "2026-01-01T00:00:00Z",
                                "2026-01-01T00:00:00Z",
                            ),
                        ),
                        null,
                        0,
                    )

                override suspend fun deleteProject(projectId: String, eventId: String) = Unit
            }
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val cache = ChatCacheStore(app, temporary.newFolder(), dispatcher)
        val store = ViewModelStore()
        try {
            val model =
                ViewModelProvider(
                    store,
                    viewModelFactory {
                        initializer {
                            ChatListModel(
                                service = service,
                                cacheStore = cache,
                                identity =
                                    WorkspaceIdentity(
                                        "https://api.okou.ai",
                                        "user-a",
                                        "s",
                                        "org-a",
                                    ),
                                authorized = { true },
                                onFailure = {},
                                dispatcher = dispatcher,
                                realtime = realtime,
                                onNotificationsMayBeRead = { triggers += it },
                            )
                        }
                    },
                )[ChatListModel::class.java]

            model.refresh()
            runCurrent()

            // MarkRead triggers immediate reconcile (0L).
            assertTrue(model.performRowAction(threadId, ChatRowAction.MarkRead))
            runCurrent()
            assertTrue(0L in triggers)

            // MarkAllRead triggers immediate reconcile (0L).
            triggers.clear()
            model.refresh()
            runCurrent()
            assertTrue(model.uiState.value.canMarkAllRead())
            model.markAllRead()
            runCurrent()
            assertEquals(listOf(0L), triggers)

            // Mute triggers immediate reconcile (0L).
            triggers.clear()
            assertTrue(model.performRowAction(threadId, ChatRowAction.Mute))
            runCurrent()
            assertEquals(listOf(0L), triggers)

            // Archive triggers immediate reconcile (0L).
            triggers.clear()
            assertTrue(model.performRowAction(threadId, ChatRowAction.Archive))
            runCurrent()
            assertEquals(listOf(0L), triggers)

            // Undoing Unarchive (re-archiving via undoRequest) also triggers immediate reconcile.
            triggers.clear()
            assertTrue(model.performRowAction(threadId, ChatRowAction.Unarchive))
            runCurrent()
            assertTrue(triggers.isEmpty())
            assertTrue(model.undoRowAction(checkNotNull(model.uiState.value.rowUndo)))
            runCurrent()
            assertEquals(listOf(0L), triggers)

            // Delete triggers immediate reconcile (0L).
            triggers.clear()
            assertTrue(model.performRowAction(threadId, ChatRowAction.Delete))
            runCurrent()
            assertEquals(listOf(0L), triggers)

            // Deleting a Project triggers immediate reconcile (0L) for its deleted child chats.
            triggers.clear()
            model.deleteProject("22222222-2222-4222-8222-222222222222")
            runCurrent()
            assertEquals(listOf(0L), triggers)

            // Ably read-cursor invalidation triggers debounced reconcile (350L).
            triggers.clear()
            model.updates.foreground(true)
            runCurrent()
            realtime.invalidate(ChatChanges(readCursor = true))
            runCurrent()
            assertTrue(AndroidNotificationReconciler.ABLY_RECONCILE_DEBOUNCE_MILLIS in triggers)
            model.updates.foreground(false)
            runCurrent()
        } finally {
            store.clear()
            cache.close()
            runCurrent()
        }
    }
}
