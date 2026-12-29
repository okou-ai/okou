package ai.okou.android.widget

import ai.okou.android.LatchGate
import ai.okou.android.SuspendGate
import ai.okou.android.TestAuthentication
import ai.okou.android.api.generated.*
import ai.okou.android.auth.Authentication
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.auth.MembershipAccess
import ai.okou.android.auth.NativeSession
import ai.okou.android.chat.*
import ai.okou.android.completeOnExit
import ai.okou.android.entry.*
import ai.okou.android.push.AndroidPushPayload
import ai.okou.android.push.AndroidPushRunStatus as RunStatus
import ai.okou.android.testAuthenticationState
import ai.okou.android.widget.WidgetChatState as ChatState
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

class StatusChatsWidgetSnapshotTest {
    private val store = InMemoryWidgetSnapshotStore()

    @get:Rule val temp = TemporaryFolder()

    private val identity = homeSurfaceIdentity

    private fun payload(
        userId: String = "user-a",
        workspaceId: String = "org-a",
        threadId: String = "t-pushed",
        status: RunStatus = RunStatus.Completed,
        title: String = "Finished report",
    ): AndroidPushPayload =
        AndroidPushPayload(
            version = 1,
            userId = userId,
            workspaceId = workspaceId,
            threadId = threadId,
            runId = "run-1",
            status = status,
            notificationId = "run-1:${status.wireValue}",
            title = title,
            body = "Done",
        )

    private fun widgetRow(
        threadId: String,
        title: String,
        sortAtMillis: Long,
        state: ChatState = ChatState.Idle,
        hasDraft: Boolean = false,
        untitled: Boolean = false,
    ) = WidgetChatRow(threadId, title, state, hasDraft, sortAtMillis, untitled)

    private fun project(state: ChatListUiState, drafts: Set<String> = emptySet()) =
        projectStatusChatsWidgetSnapshot(identity, state, drafts, { "New chat" }, 5_000L)

    private fun widgetSnapshot(
        unreadThreadIds: Set<String> = emptySet(),
        workingThreadIds: Set<String> = emptySet(),
        updatedAtMillis: Long = 1_000L,
        chats: List<WidgetChatRow> = emptyList(),
        userId: String = "user-a",
        sessionId: String = "session-a",
        workspaceId: String = "org-a",
    ): StatusChatsWidgetSnapshot =
        StatusChatsWidgetSnapshot(
            version = STATUS_CHATS_SNAPSHOT_VERSION,
            userId = userId,
            sessionId = sessionId,
            workspaceId = workspaceId,
            updatedAtMillis = updatedAtMillis,
            chats = chats,
            unreadThreadIds = unreadThreadIds,
            workingThreadIds = workingThreadIds,
        )

    private fun confirmedState(
        unreadCount: Int,
        workingIds: List<String> = emptyList(),
    ): ChatListUiState {
        val threads = buildList {
            for (i in 1..unreadCount) {
                val sec = i.toString().padStart(2, '0')
                add(homeSurfaceChat("unread-$sec", "10:00:$sec", title = "Unread $sec"))
            }
            for ((index, id) in workingIds.withIndex()) {
                val sec = (index + 1).toString().padStart(2, '0')
                add(homeSurfaceChat(id, "09:00:$sec", title = "Working $sec"))
            }
        }
        val indicatorsMap = buildMap {
            for (i in 1..unreadCount) {
                put("unread-${i.toString().padStart(2, '0')}", IndicatorsThreadsValue.UNREAD)
            }
            for (id in workingIds) {
                put(id, IndicatorsThreadsValue.ACTIVE)
            }
        }
        val unreadAtMap =
            indicatorsMap
                .filterValues { it == IndicatorsThreadsValue.UNREAD }
                .mapValues { "2026-12-17T12:00:00Z" }
        return ChatListUiState(
            threads = threads,
            confirmedAt = 1_000L,
            indicators = Indicators(threads = indicatorsMap, unreadAt = unreadAtMap),
        )
    }

    private fun confirmedThread() =
        ChatListUiState(
            threads = listOf(homeSurfaceChat("t1", "10:00:00", title = "Alpha")),
            confirmedAt = 1_000L,
        )

    @Test
    fun widgetSizeSelectorsMatchStatusChatsAndQuickCaptureBreakpoints() {
        for ((widthDp, heightDp, expected) in
            listOf(
                Triple(0, 0, StatusChatsWidgetSize.SizeList),
                Triple(110, 110, StatusChatsWidgetSize.Size2x2),
                Triple(150, 220, StatusChatsWidgetSize.Size2x2),
                Triple(220, 110, StatusChatsWidgetSize.SizeList),
                Triple(220, 180, StatusChatsWidgetSize.SizeList),
                Triple(360, 240, StatusChatsWidgetSize.SizeList),
            )) assertEquals(expected, selectStatusChatsWidgetSize(widthDp, heightDp))
        for ((widthDp, heightDp, expected) in
            listOf(
                Triple(0, 0, QuickCaptureWidgetSize.Size4x1),
                Triple(110, 40, QuickCaptureWidgetSize.Size2x1),
                Triple(110, 109, QuickCaptureWidgetSize.Size2x1),
                Triple(250, 40, QuickCaptureWidgetSize.Size4x1),
                Triple(250, 109, QuickCaptureWidgetSize.Size4x1),
                Triple(320, 40, QuickCaptureWidgetSize.Size5x1),
                Triple(110, 110, QuickCaptureWidgetSize.Size2x2),
                Triple(220, 110, QuickCaptureWidgetSize.Size4x2),
                Triple(250, 110, QuickCaptureWidgetSize.Size4x2),
            )) assertEquals(expected, selectQuickCaptureWidgetSize(widthDp, heightDp))
    }

    @Test
    fun projectSnapshotOrdersPriorityChatsComputesFullCountsFlagsDraftsAndCapsAtTwelve() {
        val projects =
            listOf(
                homeSurfaceProject("proj-active"),
                homeSurfaceProject("proj-arch", archived = true),
            )
        val threads = buildList {
            // 13 unread chats (proves counts track all eligible chats while list caps at 12)
            for (i in 1..13) {
                val sec = i.toString().padStart(2, '0')
                add(homeSurfaceChat("unread-$sec", "10:00:${sec}", title = "Unread $sec"))
            }
            add(homeSurfaceChat("working-1", "11:00:00", title = "Working"))
            add(homeSurfaceChat("archived-unread", "12:00:00", archived = true))
            add(homeSurfaceChat("muted-unread", "12:01:00", muted = true))
            add(homeSurfaceChat("hidden-unread", "12:02:00", hidden = true))
            add(homeSurfaceChat("archived-project-unread", "12:03:00", projectId = "proj-arch"))
            add(
                homeSurfaceChat(
                    "active-project-recent",
                    "09:00:00",
                    title = "  ",
                    projectId = "proj-active",
                ),
            )
        }
        val indicatorsMap = buildMap {
            for (i in 1..13) put(
                "unread-${i.toString().padStart(2, '0')}",
                IndicatorsThreadsValue.UNREAD,
            )
            put("working-1", IndicatorsThreadsValue.ACTIVE)
            put("archived-unread", IndicatorsThreadsValue.UNREAD)
            put("muted-unread", IndicatorsThreadsValue.UNREAD)
            put("hidden-unread", IndicatorsThreadsValue.UNREAD)
            put("archived-project-unread", IndicatorsThreadsValue.UNREAD)
        }
        val unreadAtMap =
            indicatorsMap
                .filterValues { it == IndicatorsThreadsValue.UNREAD }
                .mapValues { "2026-12-17T12:00:00Z" }
        val state =
            ChatListUiState(
                threads = threads,
                confirmedAt = 1_000L,
                projectList = ProjectListUiState(rows = projects),
                indicators = Indicators(threads = indicatorsMap, unreadAt = unreadAtMap),
            )

        val snapshot = project(state, setOf("unread-13"))

        assertEquals(13, snapshot.unreadCount)
        assertEquals(1, snapshot.workingCount)
        assertEquals(12, snapshot.chats.size)
        assertEquals("unread-13", snapshot.chats.first().threadId)
        assertTrue(snapshot.chats.first().hasDraft)
        assertEquals(ChatState.Unread, snapshot.chats.first().state)
        assertFalse(snapshot.chats[1].hasDraft)
    }

    @Test
    fun publisherDeduplicatesUnchangedContentIgnoresUnconfirmedAndClearsOnce() = runTest {
        var refreshCount = 0
        var clock = 1_000L
        val publisher = publisher(store, onChanged = { refreshCount++ }, clock = { clock })
        val threads = listOf(homeSurfaceChat("t1", "10:00:00", title = "Alpha"))

        publisher.publish(identity, ChatListUiState(threads = threads))
        assertEquals(0, store.writeCount)
        assertEquals(0, refreshCount)

        val confirmed = ChatListUiState(threads = threads, confirmedAt = 1_000L)
        publisher.publish(identity, confirmed)
        clock = 2_000L
        publisher.publish(identity, confirmed)
        assertEquals(1, store.writeCount)
        assertEquals(1, refreshCount)

        publisher.clear()
        publisher.clear()
        assertEquals(1, store.clearCount)
        assertEquals(2, refreshCount)
        assertNull(store.read())

        publisher.publish(identity, confirmed)
        assertEquals(2, store.writeCount)
        assertEquals(3, refreshCount)
    }

    @Test
    fun clearIfMismatchPreservesMatchingWorkspaceAndClearsStaleWorkspaceOrUser() = runTest {
        val refreshed = mutableListOf<StatusChatsWidgetSnapshot?>()
        val publisher = publisher(store, onChanged = { refreshed += it })
        val chats = listOf(widgetRow("t-old", "Private org A chat", 900L, ChatState.Unread))
        val storedOrgA = widgetSnapshot(unreadThreadIds = setOf("t-old"), chats = chats)
        store.write(storedOrgA)

        // Matching user + workspace stays intact with no clear or refresh flicker.
        publisher.clearIfMismatch(identity)
        assertEquals(0, store.clearCount)
        assertEquals(0, refreshed.size)
        assertEquals(storedOrgA, store.read())

        // Different workspace clears immediately and refreshes widget with null.
        publisher.clearIfMismatch(identity.copy(workspaceId = "org-b"))
        assertEquals(1, store.clearCount)
        assertEquals(listOf<StatusChatsWidgetSnapshot?>(null), refreshed)
        assertNull(store.read())

        // Different user also clears immediately.
        store.write(storedOrgA)
        publisher.clearIfMismatch(identity.copy(userId = "user-b"))
        assertEquals(2, store.clearCount)
        assertEquals(listOf<StatusChatsWidgetSnapshot?>(null, null), refreshed)
        assertNull(store.read())
    }

    @Test
    fun pushReceiptPromotesWorkingChatInsertsNewChatAndAdjustsCounts() = runTest {
        var lastSnapshot: StatusChatsWidgetSnapshot? = null
        var clock = 10_000L
        val publisher = publisher(store, onChanged = { lastSnapshot = it }, clock = { clock })
        val initial =
            widgetSnapshot(
                workingThreadIds = setOf("t-running"),
                updatedAtMillis = 5_000L,
                chats =
                    listOf(
                        widgetRow(
                            "t-running",
                            "Build report",
                            4_000L,
                            ChatState.Working,
                            hasDraft = true,
                        ),
                        widgetRow("t-pinned-old", "Pinned spec", sortAtMillis = 1_000L),
                        widgetRow("t-recent-new", "Recent note", sortAtMillis = 3_000L),
                    ),
            )
        store.write(initial)

        // Existing working chat finishes via FCM completed push -> promoted to Unread, draft kept.
        assertTrue(
            publisher.onRunPushReceived(
                payload(threadId = "t-running", title = "Ignored fallback title"),
            ),
        )
        val afterComplete = checkNotNull(lastSnapshot)
        assertEquals(1, afterComplete.unreadCount)
        assertEquals(0, afterComplete.workingCount)
        val expectedList = listOf("t-running", "t-pinned-old", "t-recent-new")
        assertEquals(expectedList, afterComplete.chats.map { it.threadId })
        assertEquals("Build report", afterComplete.chats.first().title)
        assertEquals(ChatState.Unread, afterComplete.chats.first().state)
        assertTrue(afterComplete.chats.first().hasDraft)

        // Unseen thread fails in background -> inserted at top as Unread while keeping pinned
        // order.
        clock = 20_000L
        assertTrue(
            publisher.onRunPushReceived(
                payload(threadId = "t-failed", status = RunStatus.Failed, title = "Nightly check"),
            ),
        )
        val afterFailed = checkNotNull(lastSnapshot)
        assertEquals(2, afterFailed.unreadCount)
        assertEquals(0, afterFailed.workingCount)
        val expected = listOf("t-failed", "t-running", "t-pinned-old", "t-recent-new")
        assertEquals(expected, afterFailed.chats.map { it.threadId })
        assertEquals("Nightly check", afterFailed.chats.first().title)
    }

    @Test
    fun pushReceiptAfterProjectionHandlesOffScreenWorkingAndEvictedRows() = runTest {
        for (status in RunStatus.entries) {
            val localStore = InMemoryWidgetSnapshotStore()
            var clock = 10_000L
            val publisher = publisher(localStore, clock = { clock })

            publisher.publish(
                identity,
                confirmedState(unreadCount = 12, workingIds = listOf("working-13")),
            )
            val before = checkNotNull(localStore.read())
            assertEquals(12, before.unreadCount)
            assertEquals(1, before.workingCount)
            assertEquals(MAX_WIDGET_CHATS, before.chats.size)
            assertFalse("working-13" in before.chats.map { it.threadId })

            // Off-screen working chat finishes/fails -> 13 unread, 0 working, promoted to top.
            clock = 20_000L
            assertTrue(
                publisher.onRunPushReceived(
                    payload(threadId = "working-13", status = status, title = "Off-screen done"),
                ),
            )
            val afterWorking = checkNotNull(localStore.read())
            assertEquals(13, afterWorking.unreadCount)
            assertEquals(0, afterWorking.workingCount)
            assertEquals(MAX_WIDGET_CHATS, afterWorking.chats.size)
            assertEquals("working-13", afterWorking.chats.first().threadId)
            assertEquals(ChatState.Unread, afterWorking.chats.first().state)
            assertFalse("unread-01" in afterWorking.chats.map { it.threadId })

            // Delayed push for the evicted unread row must not double-count.
            clock = 30_000L
            assertTrue(
                publisher.onRunPushReceived(
                    payload(threadId = "unread-01", status = status, title = "Unread 01"),
                ),
            )
            val afterEvictedUnread = checkNotNull(localStore.read())
            assertEquals(13, afterEvictedUnread.unreadCount)
            assertEquals(0, afterEvictedUnread.workingCount)
            assertEquals(MAX_WIDGET_CHATS, afterEvictedUnread.chats.size)
            assertEquals("unread-01", afterEvictedUnread.chats.first().threadId)

            // Push 12 genuinely new chats so working-13 leaves the visible 12-row set.
            for (i in 1..MAX_WIDGET_CHATS) {
                clock += 1_000L
                val id = "new-${i.toString().padStart(2, '0')}"
                assertTrue(
                    publisher.onRunPushReceived(
                        payload(threadId = id, status = status, title = "New $i"),
                    ),
                )
            }
            val afterNewPushes = checkNotNull(localStore.read())
            assertEquals(25, afterNewPushes.unreadCount)
            assertEquals(0, afterNewPushes.workingCount)
            assertEquals(MAX_WIDGET_CHATS, afterNewPushes.chats.size)
            assertFalse("working-13" in afterNewPushes.chats.map { it.threadId })

            // Duplicate push for working-13 after it left the visible set must not double-count.
            clock += 1_000L
            assertTrue(
                publisher.onRunPushReceived(
                    payload(threadId = "working-13", status = status, title = "Off-screen done"),
                ),
            )
            val afterDuplicate = checkNotNull(localStore.read())
            assertEquals(25, afterDuplicate.unreadCount)
            assertEquals(0, afterDuplicate.workingCount)
            assertEquals(MAX_WIDGET_CHATS, afterDuplicate.chats.size)
            assertEquals("working-13", afterDuplicate.chats.first().threadId)

            // A visible working row evicted by a new push still decrements workingCount on finish.
            clock += 1_000L
            publisher.publish(
                identity,
                confirmedState(unreadCount = 11, workingIds = listOf("working-12")),
            )
            val visibleWorking = checkNotNull(localStore.read())
            assertEquals("working-12", visibleWorking.chats.last().threadId)
            clock += 1_000L
            assertTrue(
                publisher.onRunPushReceived(
                    payload(threadId = "new-top", status = status, title = "New top"),
                ),
            )
            val afterEviction = checkNotNull(localStore.read())
            assertEquals(12, afterEviction.unreadCount)
            assertEquals(1, afterEviction.workingCount)
            assertFalse("working-12" in afterEviction.chats.map { it.threadId })

            clock += 1_000L
            assertTrue(
                publisher.onRunPushReceived(
                    payload(threadId = "working-12", status = status, title = "Working 12"),
                ),
            )
            val afterEvictedWorking = checkNotNull(localStore.read())
            assertEquals(13, afterEvictedWorking.unreadCount)
            assertEquals(0, afterEvictedWorking.workingCount)
            assertEquals(MAX_WIDGET_CHATS, afterEvictedWorking.chats.size)
            assertEquals("working-12", afterEvictedWorking.chats.first().threadId)
        }
    }

    @Test
    fun pushReceiptAfterConfirmedUpdateDoesNotDoubleCountOffScreenUnreadOrNewChat() = runTest {
        for (status in RunStatus.entries) {
            val localStore = InMemoryWidgetSnapshotStore()
            var clock = 10_000L
            val publisher = publisher(localStore, clock = { clock })

            publisher.publish(identity, confirmedState(unreadCount = 13))
            val before = checkNotNull(localStore.read())
            assertEquals(13, before.unreadCount)
            assertEquals(0, before.workingCount)
            assertEquals(MAX_WIDGET_CHATS, before.chats.size)
            assertFalse("unread-01" in before.chats.map { it.threadId })

            // Delayed push for the off-screen unread chat stays at 13 unread, 0 working.
            clock = 20_000L
            assertTrue(
                publisher.onRunPushReceived(
                    payload(threadId = "unread-01", status = status, title = "Unread 01"),
                ),
            )
            val afterDelayed = checkNotNull(localStore.read())
            assertEquals(13, afterDelayed.unreadCount)
            assertEquals(0, afterDelayed.workingCount)
            assertEquals(MAX_WIDGET_CHATS, afterDelayed.chats.size)
            assertEquals("unread-01", afterDelayed.chats.first().threadId)
            assertEquals("unread-13", afterDelayed.chats[1].threadId)

            // Genuinely new chat contributes once and ignores duplicates after leaving top 12.
            clock = 30_000L
            assertTrue(
                publisher.onRunPushReceived(
                    payload(threadId = "new-chat", status = status, title = "Brand new"),
                ),
            )
            val afterNew = checkNotNull(localStore.read())
            assertEquals(14, afterNew.unreadCount)
            assertEquals(0, afterNew.workingCount)
            assertEquals("new-chat", afterNew.chats.first().threadId)

            clock = 40_000L
            assertTrue(
                publisher.onRunPushReceived(
                    payload(threadId = "new-chat", status = status, title = "Brand new"),
                ),
            )
            assertEquals(14, checkNotNull(localStore.read()).unreadCount)

            for (i in 2..13) {
                clock += 1_000L
                val id = "unread-${i.toString().padStart(2, '0')}"
                assertTrue(
                    publisher.onRunPushReceived(
                        payload(threadId = id, status = status, title = "Unread $i"),
                    ),
                )
            }
            val afterPushOut = checkNotNull(localStore.read())
            assertEquals(14, afterPushOut.unreadCount)
            assertEquals(0, afterPushOut.workingCount)
            assertFalse("new-chat" in afterPushOut.chats.map { it.threadId })

            clock += 1_000L
            assertTrue(
                publisher.onRunPushReceived(
                    payload(threadId = "new-chat", status = status, title = "Brand new"),
                ),
            )
            val afterLateDuplicate = checkNotNull(localStore.read())
            assertEquals(14, afterLateDuplicate.unreadCount)
            assertEquals(0, afterLateDuplicate.workingCount)
            assertEquals(MAX_WIDGET_CHATS, afterLateDuplicate.chats.size)
            assertEquals("new-chat", afterLateDuplicate.chats.first().threadId)

            // Mismatched identity remains ignored.
            assertFalse(
                publisher.onRunPushReceived(
                    payload(userId = "user-b", threadId = "other-user-chat", status = status),
                ),
            )
            assertFalse(
                publisher.onRunPushReceived(
                    payload(workspaceId = "org-b", threadId = "other-org-chat", status = status),
                ),
            )
            assertEquals(14, checkNotNull(localStore.read()).unreadCount)
        }
    }

    @Test
    fun publisherRepublishesWhenOffScreenWorkingMembershipChangesWithIdenticalRows() = runTest {
        val localStore = InMemoryWidgetSnapshotStore()
        var clock = 10_000L
        val publisher = publisher(localStore, clock = { clock })

        publisher.publish(
            identity,
            confirmedState(unreadCount = 12, workingIds = listOf("working-13")),
        )
        assertEquals(1, localStore.writeCount)

        clock = 20_000L
        publisher.publish(
            identity,
            confirmedState(unreadCount = 12, workingIds = listOf("working-14")),
        )
        assertEquals(2, localStore.writeCount)

        clock = 30_000L
        assertTrue(
            publisher.onRunPushReceived(
                payload(threadId = "working-14", title = "Working 14 done"),
            ),
        )
        val after = checkNotNull(localStore.read())
        assertEquals(13, after.unreadCount)
        assertEquals(0, after.workingCount)
        assertEquals("working-14", after.chats.first().threadId)
    }

    @Test
    fun pushReceiptIgnoresSignedOutOrMismatchedUserOrWorkspace() = runTest {
        var refreshes = 0
        val publisher = publisher(store, onChanged = { refreshes++ })

        assertFalse(publisher.onRunPushReceived(payload()))
        assertEquals(0, refreshes)

        store.write(widgetSnapshot())
        assertFalse(publisher.onRunPushReceived(payload(userId = "user-b")))
        assertFalse(publisher.onRunPushReceived(payload(workspaceId = "org-b")))
        assertEquals(0, refreshes)
    }

    @Test
    fun pushReceiptUpgradesUntitledChatTitleAcrossLocaleChangeWhilePreservingExplicitTitles() {
        val state =
            ChatListUiState(
                threads =
                    listOf(
                        homeSurfaceChat("t-untitled", "10:00:00", title = "  "),
                        homeSurfaceChat("t-explicit", "09:00:00", title = "New chat"),
                    ),
                confirmedAt = 1_000L,
                indicators =
                    Indicators(mapOf("t-untitled" to IndicatorsThreadsValue.ACTIVE), emptyMap()),
            )
        val snapshot = project(state)
        val untitledRow = snapshot.chats.first { it.threadId == "t-untitled" }
        val explicitRow = snapshot.chats.first { it.threadId == "t-explicit" }
        assertEquals("New chat", untitledRow.title)
        assertTrue(untitledRow.untitled)
        assertEquals("New chat", explicitRow.title)
        assertFalse(explicitRow.untitled)

        fun StatusChatsWidgetSnapshot.receive(threadId: String, title: String, time: Long) =
            checkNotNull(
                applyPushReceiptToSnapshot(
                    this,
                    payload(threadId = threadId, title = title),
                    { "新对话" },
                    time,
                ),
            )

        // Blank push title refreshes the localized untitled label and keeps untitled = true.
        val afterBlankPush = snapshot.receive("t-untitled", "   ", 6_000L)
        val refreshedUntitled = afterBlankPush.chats.first { it.threadId == "t-untitled" }
        assertEquals("新对话", refreshedUntitled.title)
        assertTrue(refreshedUntitled.untitled)

        // Real generated title upgrades the untitled row even though the locale changed.
        val afterGeneratedTitle = afterBlankPush.receive("t-untitled", "Q4 Launch Plan", 7_000L)
        val upgraded = afterGeneratedTitle.chats.first { it.threadId == "t-untitled" }
        assertEquals("Q4 Launch Plan", upgraded.title)
        assertFalse(upgraded.untitled)

        // An explicitly titled chat named "New chat" keeps its explicit title.
        val afterExplicitPush =
            afterGeneratedTitle.receive("t-explicit", "Ignored push title", 8_000L)
        val preserved = afterExplicitPush.chats.first { it.threadId == "t-explicit" }
        assertEquals("New chat", preserved.title)
        assertFalse(preserved.untitled)
    }

    @Test
    fun publisherClearCompletesUnderNonCancellableEvenWhenCallerCancelsWaitingForLock() = runTest {
        val writeGate = SuspendGate()
        val store = InMemoryWidgetSnapshotStore { writeGate.hold() }
        val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
        val publisher =
            publisher(store, onChanged = { refreshes += it }, ioDispatcher = Dispatchers.Unconfined)
        val confirmed = confirmedThread()

        val publishJob =
            launch(start = CoroutineStart.UNDISPATCHED) { publisher.publish(identity, confirmed) }
        writeGate.started.await()

        val clearJob = launch(start = CoroutineStart.UNDISPATCHED) { publisher.clear() }
        clearJob.cancel()

        writeGate.release.complete(Unit)
        publishJob.join()
        clearJob.join()

        assertEquals(1, store.clearCount)
        assertNull(store.read())
        assertNull(refreshes.last())
    }

    @Test
    fun publishCancellationDuringStoreWriteDoesNotPoisonDedupCache() = runTest {
        val writeGate = SuspendGate()
        var writeCalls = 0
        val store = InMemoryWidgetSnapshotStore {
            if (++writeCalls == 1) writeGate.hold()
        }
        val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
        val publisher =
            publisher(store, onChanged = { refreshes += it }, ioDispatcher = Dispatchers.Unconfined)
        val confirmed = confirmedThread()

        val firstPublish =
            launch(start = CoroutineStart.UNDISPATCHED) { publisher.publish(identity, confirmed) }
        writeGate.started.await()
        firstPublish.cancel()
        firstPublish.join()

        assertNull(store.read())
        assertTrue(refreshes.isEmpty())

        publisher.publish(identity, confirmed)

        assertEquals(2, writeCalls)
        assertEquals(listOf("t1"), store.read()?.chats?.map { it.threadId })
        assertEquals(1, refreshes.size)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancelledPushAndPublishKeepDeduplicationCacheAndClearConsistent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val idleA = confirmedThread()
        val stateB =
            ChatListUiState(
                threads = listOf(homeSurfaceChat("t2", "11:00:00", title = "Beta")),
                confirmedAt = 2_000L,
            )

        // 1. Real DataStoreWidgetSnapshotStore: push cancelled before DataStore commits must
        // propagate cancellation, not leak into cached reads, reconcile on next confirmation,
        // and skip redundant writes once synchronized.
        val file = temp.newFolder().resolve("widget-cancel-push.preferences_pb")
        withFaultStore(file) { faultStore, snapshotStore ->
            val auth = TestAuthentication(testAuthenticationState())
            val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
            var clock = 1_000L
            val subject =
                publisher(
                    snapshotStore,
                    onChanged = { refreshes += it },
                    clock = { clock },
                    ioDispatcher = dispatcher,
                    authentication = auth,
                )

            subject.publish(identity, idleA)
            assertEquals(1, faultStore.updateCalls)
            assertEquals(listOf(0), refreshes.map { it?.unreadCount })

            val pushGate = SuspendGate()
            faultStore.beforeUpdate = { call -> if (call == 2) pushGate.hold() }
            clock = 2_000L
            var pushCancelled = false
            val pushJob = launch {
                try {
                    subject.onRunPushReceived(
                        payload(threadId = "t-archived", title = "Archived B"),
                    )
                } catch (cancelled: CancellationException) {
                    pushCancelled = true
                    throw cancelled
                }
            }
            pushGate.started.await()
            pushJob.cancel()
            pushJob.join()
            faultStore.beforeUpdate = {}

            assertTrue(pushCancelled)
            assertEquals(2, faultStore.updateCalls)
            assertEquals(listOf(0), refreshes.map { it?.unreadCount })
            assertFalse(snapshotStore.hasCachedValue)
            assertNull(snapshotStore.peekCached())

            // Intermediate renderCurrent reads persisted A, never the uncommitted cancelled push.
            var midRender: StatusChatsWidgetSnapshot? = null
            subject.renderCurrent { midRender = it }
            assertEquals(listOf("t1"), midRender?.chats?.map { it.threadId })
            assertEquals(0, midRender?.unreadCount)

            // First equivalent confirmation writes A; the second is skipped as redundant.
            clock = 3_000L
            subject.publish(identity, idleA)
            clock = 4_000L
            subject.publish(identity, idleA)

            assertEquals(3, faultStore.updateCalls)
            assertEquals(listOf(0, 0), refreshes.map { it?.unreadCount })
            var finalRender: StatusChatsWidgetSnapshot? = null
            subject.renderCurrent { finalRender = it }
            assertEquals(listOf("t1"), finalRender?.chats?.map { it.threadId })
            assertEquals(0, finalRender?.unreadCount)
            assertEquals(1_000L, finalRender?.updatedAtMillis)
        }
        withStore(file) { fresh ->
            val persisted = checkNotNull(fresh.read())
            assertEquals(listOf("t1"), persisted.chats.map { it.threadId })
            assertEquals(0, persisted.unreadCount)
            assertEquals(1_000L, persisted.updatedAtMillis)
        }

        // 2. A cancelled push or publish can mutate the cache before persistence.
        // The next confirmation or clear must still reconcile it.
        val cacheStore = InMemoryWidgetSnapshotStore()
        val cacheRefreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
        val cachePublisher =
            publisher(cacheStore, onChanged = { cacheRefreshes += it }, ioDispatcher = dispatcher)
        cachePublisher.publish(identity, idleA)
        assertEquals(1, cacheStore.writeCount)
        assertEquals(listOf(0), cacheRefreshes.map { it?.unreadCount })

        val pushCacheGate = SuspendGate()
        cacheStore.afterCacheUpdate = { pushCacheGate.hold() }
        var cachePushCancelled = false
        val cachePushJob = launch {
            try {
                cachePublisher.onRunPushReceived(
                    payload(threadId = "t-archived", title = "Archived B"),
                )
            } catch (cancelled: CancellationException) {
                cachePushCancelled = true
                throw cancelled
            }
        }
        pushCacheGate.started.await()
        cachePushJob.cancel()
        cachePushJob.join()
        cacheStore.afterCacheUpdate = {}

        assertTrue(cachePushCancelled)
        assertEquals(2, cacheStore.writeCount)
        assertEquals(listOf(0), cacheRefreshes.map { it?.unreadCount })
        assertEquals(listOf("t-archived", "t1"), cacheStore.read()?.chats?.map { it.threadId })
        assertEquals(1, cacheStore.read()?.unreadCount)
        assertEquals(cacheRefreshes.single(), cachePublisher.readCurrent())

        cachePublisher.publish(identity, idleA)
        cachePublisher.publish(identity, idleA)
        assertEquals(3, cacheStore.writeCount)
        assertEquals(listOf(0, 0), cacheRefreshes.map { it?.unreadCount })
        var reconciledPushRender: StatusChatsWidgetSnapshot? = null
        cachePublisher.renderCurrent { reconciledPushRender = it }
        assertEquals(listOf("t1"), reconciledPushRender?.chats?.map { it.threadId })
        assertEquals(0, reconciledPushRender?.unreadCount)

        // A cancelled regular publish also leaves the cache unconfirmed.
        val publishCacheGate = SuspendGate()
        cacheStore.afterCacheUpdate = { publishCacheGate.hold() }
        var publishCancelled = false
        val publishJob = launch {
            try {
                cachePublisher.publish(identity, stateB)
            } catch (cancelled: CancellationException) {
                publishCancelled = true
                throw cancelled
            }
        }
        publishCacheGate.started.await()
        publishJob.cancel()
        publishJob.join()
        cacheStore.afterCacheUpdate = {}

        assertTrue(publishCancelled)
        assertEquals(4, cacheStore.writeCount)
        assertEquals(listOf("t2"), cacheStore.read()?.chats?.map { it.threadId })

        cachePublisher.publish(identity, idleA)
        cachePublisher.publish(identity, idleA)
        assertEquals(5, cacheStore.writeCount)
        assertEquals(listOf("t1"), cacheStore.read()?.chats?.map { it.threadId })
        assertEquals(3, cacheRefreshes.size)

        // Cancelled publish after a completed clear must not leave clear() skipping the wipe.
        assertTrue(cachePublisher.clear())
        assertEquals(1, cacheStore.clearCount)
        val afterClearGate = SuspendGate()
        cacheStore.afterCacheUpdate = { afterClearGate.hold() }
        val publishAfterClear = launch { cachePublisher.publish(identity, idleA) }
        afterClearGate.started.await()
        publishAfterClear.cancel()
        publishAfterClear.join()
        cacheStore.afterCacheUpdate = {}
        assertEquals(listOf("t1"), cacheStore.read()?.chats?.map { it.threadId })

        assertTrue(cachePublisher.clear())
        assertEquals(2, cacheStore.clearCount)
        assertNull(cacheStore.read())
        assertNull(cacheRefreshes.last())

        // 3. Failed clear followed by a cancelled write on DataStoreWidgetSnapshotStore still
        // retries the pending disk wipe instead of resurrecting pre-clear disk state.
        val pendingClearFile = temp.newFolder().resolve("cancel-after-clear.preferences_pb")
        withFaultStore(pendingClearFile) { faultStore, snapshotStore ->
            val subject = publisher(snapshotStore, ioDispatcher = dispatcher)
            subject.publish(identity, idleA)
            faultStore.failWrites = true
            assertFalse(subject.clear())
            faultStore.failWrites = false

            val retryGate = SuspendGate()
            faultStore.beforeUpdate = { retryGate.hold() }
            val cancelledWrite = launch { subject.publish(identity, stateB) }
            retryGate.started.await()
            cancelledWrite.cancel()
            cancelledWrite.join()
            faultStore.beforeUpdate = {}

            assertFalse(snapshotStore.hasCachedValue)
            assertNull(subject.readCurrent())
        }
        withStore(pendingClearFile) { fresh -> assertNull(fresh.read()) }
    }

    @Test
    fun dataStorePersistsRoundTripRecoversCorruptFileAndClears() = runTest {
        val file = temp.newFolder().resolve("status-chats-widget.preferences_pb")
        val expected =
            widgetSnapshot(
                unreadThreadIds = setOf("t1", "t-offscreen"),
                workingThreadIds = setOf("t2"),
                updatedAtMillis = 123_456L,
                chats =
                    listOf(
                        widgetRow("t1", "Alpha", 120_000L, ChatState.Unread, hasDraft = true),
                        widgetRow("t2", "New chat", 121_000L, ChatState.Working, untitled = true),
                    ),
            )
        withStore(file) { writer ->
            writer.write(expected)
            assertEquals(expected, writer.read())
        }

        withStore(file) { reader ->
            assertFalse(reader.hasCachedValue)
            assertEquals(expected, reader.read())
            assertTrue(reader.hasCachedValue)

            reader.clear()
            assertNull(reader.read())
        }

        withStore(file) { afterClear -> assertNull(afterClear.read()) }

        val corruptFile = temp.newFolder().resolve("corrupt.preferences_pb")
        corruptFile.writeBytes(byteArrayOf(0x00, 0x01, 0x7f, 0x55))
        withStore(corruptFile) { recovered -> assertNull(recovered.read()) }

        val legacyV1File = temp.newFolder().resolve("legacy-v1.preferences_pb")
        withFaultStore(legacyV1File) { raw, _ ->
            raw.edit { prefs ->
                prefs[stringPreferencesKey("snapshot")] =
                    """
                    {
                      "version": 1,
                      "userId": "user-a",
                      "workspaceId": "org-a",
                      "unreadCount": 1,
                      "workingCount": 0,
                      "updatedAtMillis": 1000,
                      "chats": []
                    }
                    """
                        .trimIndent()
            }
        }
        withStore(legacyV1File) { legacy -> assertNull(legacy.read()) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun renderCurrentSerializesPastReadWithClearAndReleasesLockOnFailure() = runTest {
        val privateA =
            widgetSnapshot(
                unreadThreadIds = setOf("t-a"),
                chats = listOf(widgetRow("t-a", "private-A", 1_000L, ChatState.Unread)),
            )
        store.write(privateA)
        val rendered = Collections.synchronizedList(mutableListOf<StatusChatsWidgetSnapshot?>())
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val renderGate = LatchGate()
        val publisher =
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { renderDispatcher ->
                val activeDispatcher = AtomicReference<CoroutineDispatcher>(renderDispatcher)
                val dispatcher =
                    object : CoroutineDispatcher() {
                        override fun dispatch(context: CoroutineContext, block: Runnable) {
                            activeDispatcher.get().dispatch(context, block)
                        }
                    }
                val subject =
                    publisher(store, onChanged = { rendered += it }, ioDispatcher = dispatcher)
                val renderJob =
                    launch(renderDispatcher) {
                        subject.renderCurrent { snapshot ->
                            renderGate.hold(5)
                            rendered += snapshot
                        }
                    }
                val jobs = mutableListOf(renderJob)
                try {
                    assertTrue(renderGate.started.await(5, TimeUnit.SECONDS))
                    activeDispatcher.set(testDispatcher)
                    val clearJob = launch(testDispatcher) { subject.clear() }
                    jobs += clearJob
                    runCurrent()
                    assertTrue(clearJob.isActive)
                    assertEquals(0, store.clearCount)
                    assertTrue(rendered.isEmpty())
                } finally {
                    renderGate.release.countDown()
                    withContext(NonCancellable) { renderJob.join() }
                    runCurrent()
                    withContext(NonCancellable) { jobs.joinAll() }
                }
                subject
            }

        assertEquals(listOf(privateA, null), rendered.toList())
        assertNull(store.read())

        val result = runCatching {
            publisher.renderCurrent { throw IllegalStateException("ipc failed") }
        }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        publisher.publish(identity, confirmedThread())
        assertEquals(listOf("t1"), store.read()?.chats?.map { it.threadId })
    }

    @Test
    fun failedClearClearsVisiblyDoesNotBlockSignOutAndRecoversAfterStorageRestores() = runTest {
        val file = temp.newFolder().resolve("widget-clear-recovery.preferences_pb")
        val privateChats =
            ChatListUiState(
                threads = listOf(homeSurfaceChat("t-private", "10:00:00", title = "private-A")),
                confirmedAt = 1_000L,
                indicators =
                    Indicators(
                        threads = mapOf("t-private" to IndicatorsThreadsValue.UNREAD),
                        unreadAt = mapOf("t-private" to "2026-12-17T10:00:00Z"),
                    ),
            )
        val dispatcher = StandardTestDispatcher(testScheduler)
        val owner = Any()

        // Scenario 1: direct publisher.clear() retry after HomeScreenSync.clearAndAwait failed I/O.
        withFaultStore(file) { faultStore, snapshotStore ->
            val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
            val publisher =
                publisher(snapshotStore, onChanged = { refreshes += it }, ioDispatcher = dispatcher)
            val syncScope = CoroutineScope(SupervisorJob() + dispatcher)
            val sync =
                HomeScreenSync(
                    scope = syncScope,
                    dynamicShortcuts = { null },
                    widgetSnapshot = { publisher },
                    projectionDispatcher = dispatcher,
                )
            try {
                publisher.publish(identity, privateChats)
                assertEquals(1, faultStore.updateCalls)
                assertEquals("private-A", snapshotStore.read()?.chats?.single()?.title)

                faultStore.failWrites = true
                sync.clearAndAwait(owner)
                assertEquals(2, faultStore.updateCalls)
                assertNull(refreshes.last())
                assertNull(snapshotStore.peekCached())
                assertNull(snapshotStore.read())

                // Once I/O recovers, publisher.clear() retries persistence and deduplicates after.
                faultStore.failWrites = false
                assertTrue(publisher.clear())
                assertEquals(3, faultStore.updateCalls)
                assertTrue(publisher.clear())
                assertEquals(3, faultStore.updateCalls)
                assertEquals(
                    listOf("private-A", null),
                    refreshes.map { it?.chats?.single()?.title },
                )
            } finally {
                sync.close()
                syncScope.cancel()
            }
        }
        withStore(file) { reopened -> assertNull(reopened.read()) }

        // Scenario 2: repeated HomeScreenSync Clear (e.g. signingOut -> SignIn) retries disk wipe.
        val syncRetryFile = temp.newFolder().resolve("widget-sync-retry.preferences_pb")
        withFaultStore(syncRetryFile) { faultStore, snapshotStore ->
            val publisher = publisher(snapshotStore, ioDispatcher = dispatcher)
            val syncScope = CoroutineScope(SupervisorJob() + dispatcher)
            val sync =
                HomeScreenSync(
                    scope = syncScope,
                    dynamicShortcuts = { null },
                    widgetSnapshot = { publisher },
                    projectionDispatcher = dispatcher,
                )
            try {
                publisher.publish(identity, privateChats)
                faultStore.failWrites = true
                sync.clearAndAwait(owner)
                assertEquals(2, faultStore.updateCalls)

                faultStore.failWrites = false
                sync.clearAndAwait(owner)
                assertEquals(3, faultStore.updateCalls)
            } finally {
                sync.close()
                syncScope.cancel()
            }
        }
        withStore(syncRetryFile) { reopened -> assertNull(reopened.read()) }
    }

    @Test
    fun clearIfMismatchRetriesFailedClearsAndRejectsSessionMismatchAfterReadFailure() = runTest {
        val file = temp.newFolder().resolve("widget-mismatch-recovery.preferences_pb")
        val confirmed = confirmedThread()
        val dispatcher = StandardTestDispatcher(testScheduler)

        // Failed clear leaves persistence dirty; clearIfMismatch retries despite cached null.
        withFaultStore(file) { faultStore, snapshotStore ->
            val publisher = publisher(snapshotStore, ioDispatcher = dispatcher)
            publisher.publish(identity, confirmed)
            faultStore.failWrites = true
            assertFalse(publisher.clear())
            assertNull(snapshotStore.read())

            faultStore.failWrites = false
            assertTrue(publisher.clearIfMismatch(identity.copy(workspaceId = "org-b")))
            assertEquals(3, faultStore.updateCalls)
        }
        withStore(file) { reopened -> assertNull(reopened.read()) }

        // Transient read failure must not cache null as confirmed empty; mismatch clears disk.
        val readFailFile = temp.newFolder().resolve("widget-read-fail.preferences_pb")
        withStore(readFailFile) { writer ->
            writer.write(widgetSnapshot(chats = listOf(widgetRow("t1", "Alpha", 1_000L))))
        }
        withFaultStore(readFailFile) { faultStore, snapshotStore ->
            faultStore.failReads = true
            assertNull(snapshotStore.read())
            assertFalse(snapshotStore.hasCachedValue)

            faultStore.failReads = false
            val publisher = publisher(snapshotStore, ioDispatcher = dispatcher)
            assertTrue(publisher.clearIfMismatch(identity.copy(sessionId = "session-b")))
            assertEquals(1, faultStore.updateCalls)
        }
        withStore(readFailFile) { reopened -> assertNull(reopened.read()) }
    }

    @Test
    fun pushReceiptRejectsAndClearsUnauthorizedPersistedSnapshot() = runTest {
        val file = temp.newFolder().resolve("widget-push-auth.preferences_pb")
        val initial =
            widgetSnapshot(
                unreadThreadIds = setOf("t-private"),
                chats = listOf(widgetRow("t-private", "private-A", 1_000L, ChatState.Unread)),
            )
        withStore(file) { writer -> assertTrue(writer.write(initial)) }

        val auth = TestAuthentication(testAuthenticationState(workspace = "org-b"))
        val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
        val dispatcher = StandardTestDispatcher(testScheduler)
        withStore(file) { reopened ->
            val failedAuth = TestAuthentication(AuthenticationState(failed = true))
            val failedPublisher =
                publisher(
                    reopened,
                    onChanged = { refreshes += it },
                    ioDispatcher = dispatcher,
                    authentication = failedAuth,
                )
            assertFalse(
                failedPublisher.onRunPushReceived(
                    payload(userId = "user-a", workspaceId = "org-a", title = "Secret update"),
                ),
            )
            assertTrue(refreshes.isEmpty())
            assertEquals(initial, reopened.read())
        }
        withStore(file) { reopened ->
            val publisher =
                publisher(
                    reopened,
                    onChanged = { refreshes += it },
                    ioDispatcher = dispatcher,
                    authentication = auth,
                )
            assertFalse(
                publisher.onRunPushReceived(
                    payload(userId = "user-a", workspaceId = "org-a", title = "Secret update"),
                ),
            )
            assertEquals(listOf<StatusChatsWidgetSnapshot?>(null), refreshes)
            assertNull(reopened.read())
        }
        withStore(file) { afterClear -> assertNull(afterClear.read()) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun readCurrentEnforcesAuthClearsStaleDiskAndFailsClosedOnAuthErrors() = runTest {
        val file = temp.newFolder().resolve("widget-cold-auth.preferences_pb")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val expected =
            widgetSnapshot(
                unreadThreadIds = setOf("t-private"),
                chats = listOf(widgetRow("t-private", "private-A", 1_000L, ChatState.Unread)),
            )

        // Authorized match with membershipAccess = null or containing org-a displays titles.
        withStore(file) { writer -> assertTrue(writer.write(expected)) }
        for (authorizedState in
            listOf(
                testAuthenticationState(),
                testAuthenticationState()
                    .copy(
                        membershipAccess =
                            listOf(MembershipAccess("org-a", "org:member", emptyList())),
                    ),
            )) {
            withStore(file) { reopened ->
                val auth = TestAuthentication(authorizedState)
                val subject = publisher(reopened, ioDispatcher = dispatcher, authentication = auth)
                assertEquals(expected, subject.readCurrent())
            }
        }

        // Auth init failure and timeout fail closed without deleting persisted data.
        withStore(file) { reopened ->
            val failedAuth = TestAuthentication(AuthenticationState(failed = true))
            val subject =
                publisher(reopened, ioDispatcher = dispatcher, authentication = failedAuth)
            assertNull(subject.readCurrent())
        }
        withStore(file) { reopened ->
            val pendingAuth = TestAuthentication(AuthenticationState(initialized = false))
            val subject =
                publisher(reopened, ioDispatcher = dispatcher, authentication = pendingAuth)
            val deferred = async { subject.readCurrent(authReadyTimeoutMillis = 50L) }
            advanceTimeBy(50L)
            runCurrent()
            assertNull(deferred.await())
        }
        withStore(file) { stillPersisted -> assertEquals(expected, stillPersisted.read()) }

        // Definitively unauthorized states reject private titles and wipe stale persistence.
        val unauthorizedStates =
            listOf(
                AuthenticationState(initialized = true),
                testAuthenticationState().copy(complete = false),
                testAuthenticationState()
                    .copy(
                        session = NativeSession("user-a", "session-a", "org-a", active = false),
                    ),
                testAuthenticationState()
                    .copy(
                        session =
                            NativeSession(
                                "user-a",
                                "session-a",
                                "org-a",
                                active = true,
                                choosingWorkspace = true,
                            ),
                    ),
                testAuthenticationState(user = "user-b"),
                testAuthenticationState(session = "session-b"),
                testAuthenticationState(workspace = "org-b"),
                testAuthenticationState(workspace = null),
                testAuthenticationState().copy(membershipAccess = emptyList()),
                testAuthenticationState()
                    .copy(
                        membershipAccess =
                            listOf(MembershipAccess("org-b", "org:member", emptyList())),
                    ),
            )
        for (unauthorized in unauthorizedStates) {
            withStore(file) { writer -> assertTrue(writer.write(expected)) }
            var clearedCallback = 0
            withStore(file) { reopened ->
                val auth = TestAuthentication(unauthorized)
                val subject =
                    publisher(
                        reopened,
                        onChanged = { if (it == null) clearedCallback++ },
                        ioDispatcher = dispatcher,
                        authentication = auth,
                    )
                assertNull(subject.readCurrent())
                assertEquals(1, clearedCallback)
                assertNull(reopened.read())
            }
            withStore(file) { afterClear -> assertNull(afterClear.read()) }
        }

        // Uninitialized auth settling to signed out while waiting also rejects and clears disk.
        withStore(file) { writer -> assertTrue(writer.write(expected)) }
        withStore(file) { reopened ->
            val auth = TestAuthentication(AuthenticationState(initialized = false))
            val subject = publisher(reopened, ioDispatcher = dispatcher, authentication = auth)
            val readJob = async { subject.readCurrent() }
            runCurrent()
            auth.state.value = AuthenticationState(initialized = true)
            assertNull(readJob.await())
        }
        withStore(file) { afterClear -> assertNull(afterClear.read()) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun coldClearRetriesAfterIoFailureAndPublisherRewritesAfterUnauthorizedRead() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val confirmed = confirmedThread()
        val privateSnapshot =
            widgetSnapshot(
                unreadThreadIds = setOf("t-private"),
                chats = listOf(widgetRow("t-private", "private-A", 1_000L, ChatState.Unread)),
            )

        // Failed clear inside readCurrent stays pending and retries on next read/render once I/O
        // recovers, without extra writes afterward.
        val retryFile = temp.newFolder().resolve("cold-clear-retry.preferences_pb")
        withStore(retryFile) { writer -> assertTrue(writer.write(privateSnapshot)) }
        withFaultStore(retryFile) { faultStore, snapshotStore ->
            val signedOut = TestAuthentication(AuthenticationState(initialized = true))
            val subject =
                publisher(snapshotStore, ioDispatcher = dispatcher, authentication = signedOut)
            faultStore.failWrites = true
            assertNull(subject.readCurrent())
            assertEquals(1, faultStore.updateCalls)

            faultStore.failWrites = false
            var rendered: StatusChatsWidgetSnapshot? = privateSnapshot
            subject.renderCurrent { rendered = it }
            assertNull(rendered)
            assertEquals(2, faultStore.updateCalls)

            assertNull(subject.readCurrent())
            assertEquals(2, faultStore.updateCalls)
        }
        withStore(retryFile) { afterRetry -> assertNull(afterRetry.read()) }

        // Failed cold clear is also retried by clearIfMismatch and onRunPushReceived after I/O
        // recovers.
        val mismatchFile = temp.newFolder().resolve("cold-clear-mismatch.preferences_pb")
        withStore(mismatchFile) { writer -> assertTrue(writer.write(privateSnapshot)) }
        withFaultStore(mismatchFile) { faultStore, snapshotStore ->
            val orgBAuth = TestAuthentication(testAuthenticationState(workspace = "org-b"))
            val subject =
                publisher(snapshotStore, ioDispatcher = dispatcher, authentication = orgBAuth)
            faultStore.failWrites = true
            assertNull(subject.readCurrent())
            assertEquals(1, faultStore.updateCalls)

            faultStore.failWrites = false
            assertTrue(subject.clearIfMismatch(identity.copy(workspaceId = "org-b")))
            assertEquals(2, faultStore.updateCalls)
        }
        withStore(mismatchFile) { afterMismatch -> assertNull(afterMismatch.read()) }

        val pushRetryFile = temp.newFolder().resolve("cold-clear-push-retry.preferences_pb")
        withStore(pushRetryFile) { writer -> assertTrue(writer.write(privateSnapshot)) }
        withFaultStore(pushRetryFile) { faultStore, snapshotStore ->
            val signedOut = TestAuthentication(AuthenticationState(initialized = true))
            val subject =
                publisher(snapshotStore, ioDispatcher = dispatcher, authentication = signedOut)
            faultStore.failWrites = true
            assertFalse(subject.clear())
            assertEquals(1, faultStore.updateCalls)

            faultStore.failWrites = false
            assertFalse(subject.onRunPushReceived(payload()))
            assertEquals(2, faultStore.updateCalls)
        }
        withStore(pushRetryFile) { afterPush -> assertNull(afterPush.read()) }

        // A newer authorized publish supersedes a pending clear and stays readable afterward.
        val writeWinsFile = temp.newFolder().resolve("pending-clear-write-wins.preferences_pb")
        withStore(writeWinsFile) { writer -> assertTrue(writer.write(privateSnapshot)) }
        withFaultStore(writeWinsFile) { faultStore, snapshotStore ->
            val auth = TestAuthentication(testAuthenticationState(workspace = "org-b"))
            val subject = publisher(snapshotStore, ioDispatcher = dispatcher, authentication = auth)
            faultStore.failWrites = true
            assertFalse(subject.clear())

            faultStore.failWrites = false
            val orgBIdentity = identity.copy(workspaceId = "org-b")
            subject.publish(orgBIdentity, confirmed)
            assertEquals("org-b", subject.readCurrent()?.workspaceId)
            // A late confirmation from the previous workspace cannot replace or clear this one.
            subject.publish(identity, confirmed)
            assertEquals("org-b", subject.readCurrent()?.workspaceId)
        }
        withStore(writeWinsFile) { check -> assertEquals("org-b", check.read()?.workspaceId) }

        // Unauthorized readCurrent clearing the store must not leave publish skipping an identical
        // subsequent publish once authorized again.
        val republishFile = temp.newFolder().resolve("unauthorized-republish.preferences_pb")
        withStore(republishFile) { snapshotStore ->
            val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
            val auth = TestAuthentication(testAuthenticationState())
            val subject =
                publisher(
                    snapshotStore,
                    onChanged = { refreshes += it },
                    ioDispatcher = dispatcher,
                    authentication = auth,
                )
            subject.publish(identity, confirmed)
            assertEquals(1, refreshes.size)

            auth.state.value = AuthenticationState(initialized = true)
            assertNull(subject.readCurrent())
            assertEquals(2, refreshes.size)
            assertNull(refreshes.last())

            auth.state.value = testAuthenticationState()
            subject.publish(identity, confirmed)
            assertEquals(3, refreshes.size)
            assertEquals(listOf("t1"), snapshotStore.read()?.chats?.map { it.threadId })
        }
        withStore(republishFile) { reopened ->
            assertEquals(listOf("t1"), reopened.read()?.chats?.map { it.threadId })
        }

        // Waiting for auth initialization must not block concurrent publish, and readCurrent
        // must see the newer authorized snapshot without erasing it.
        val concurrentFile = temp.newFolder().resolve("concurrent-authorized-write.preferences_pb")
        withStore(concurrentFile) { writer -> assertTrue(writer.write(privateSnapshot)) }
        withStore(concurrentFile) { reopened ->
            val pendingAuth = TestAuthentication(AuthenticationState(initialized = false))
            val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
            val subject =
                publisher(
                    reopened,
                    onChanged = { refreshes += it },
                    ioDispatcher = dispatcher,
                    authentication = pendingAuth,
                )
            val readJob = async { subject.readCurrent() }
            runCurrent()
            assertTrue(readJob.isActive)

            val orgBIdentity = identity.copy(workspaceId = "org-b")
            subject.publish(orgBIdentity, confirmed)
            assertEquals("org-b", reopened.read()?.workspaceId)

            pendingAuth.state.value = testAuthenticationState(workspace = "org-b")
            val resolved = readJob.await()
            assertEquals("org-b", resolved?.workspaceId)
            assertEquals(listOf("t1"), resolved?.chats?.map { it.threadId })
            assertEquals(1, refreshes.size)
            assertEquals("org-b", refreshes.single()?.workspaceId)
        }
        withStore(concurrentFile) { check -> assertEquals("org-b", check.read()?.workspaceId) }
    }

    private suspend fun TestScope.withStore(
        file: File,
        block: suspend (DataStoreWidgetSnapshotStore) -> Unit,
    ) {
        val job = SupervisorJob(backgroundScope.coroutineContext[Job])
        val scope = CoroutineScope(backgroundScope.coroutineContext + job)
        try {
            block(DataStoreWidgetSnapshotStore.create(scope) { file })
        } finally {
            withContext(NonCancellable) { job.cancelAndJoin() }
        }
    }
}

private suspend fun TestScope.withFaultStore(
    file: File,
    block: suspend (FaultInjectingDataStore, DataStoreWidgetSnapshotStore) -> Unit,
) {
    val job = SupervisorJob(backgroundScope.coroutineContext[Job])
    val scope = CoroutineScope(backgroundScope.coroutineContext + job)
    try {
        val raw =
            PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                scope = scope,
                produceFile = { file },
            )
        val faultStore = FaultInjectingDataStore(raw)
        block(faultStore, DataStoreWidgetSnapshotStore(faultStore))
    } finally {
        withContext(NonCancellable) { job.cancelAndJoin() }
    }
}

private suspend fun StatusChatsWidgetPublisher.readCurrent(
    authReadyTimeoutMillis: Long = WIDGET_AUTH_READY_TIMEOUT_MS,
): StatusChatsWidgetSnapshot? {
    val rendered = mutableListOf<StatusChatsWidgetSnapshot?>()
    renderCurrent(authReadyTimeoutMillis) { rendered += it }
    return rendered.single()
}

private fun publisher(
    store: WidgetSnapshotStore,
    onChanged: (StatusChatsWidgetSnapshot?) -> Unit = {},
    clock: () -> Long = System::currentTimeMillis,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    authentication: Authentication? = null,
) =
    StatusChatsWidgetPublisher(
        store,
        { "New chat" },
        onChanged,
        clock,
        ioDispatcher,
        authentication,
    )

class StatusChatsWidgetDisplayRefreshTest {
    @get:Rule val temp = TemporaryFolder()

    private fun confirmed(at: Long) =
        ChatListUiState(
            threads = listOf(homeSurfaceChat("t1", "10:00:00", title = "Alpha")),
            confirmedAt = at,
            indicators =
                Indicators(
                    threads = mapOf("t1" to IndicatorsThreadsValue.ACTIVE),
                    unreadAt = emptyMap(),
                ),
        )

    @Test
    fun firstConfirmationAfterRestartRefreshesOnceWithTheStoredUpdateTime() = runTest {
        val file = temp.newFolder().resolve("widget-restart.preferences_pb")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val auth = TestAuthentication(testAuthenticationState())
        val firstUpdate = 1_000L
        val nextDay = firstUpdate + TimeUnit.DAYS.toMillis(1)

        withFaultStore(file) { _, store ->
            publisher(
                    store,
                    clock = { firstUpdate },
                    ioDispatcher = dispatcher,
                    authentication = auth,
                )
                .publish(homeSurfaceIdentity, confirmed(firstUpdate))
        }

        withFaultStore(file) { writes, store ->
            val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
            val subject =
                publisher(
                    store,
                    onChanged = { refreshes += it },
                    clock = { nextDay },
                    ioDispatcher = dispatcher,
                    authentication = auth,
                )
            assertFalse(store.hasCachedValue)
            assertTrue(subject.clearIfMismatch(homeSurfaceIdentity))
            subject.publish(homeSurfaceIdentity, confirmed(nextDay))
            subject.publish(homeSurfaceIdentity, confirmed(nextDay + 1))

            val displayed = checkNotNull(refreshes.single())
            assertEquals(1, displayed.workingCount)
            assertEquals(firstUpdate, displayed.updatedAtMillis)
            assertEquals(displayed, store.read())
            assertEquals(0, writes.updateCalls)
        }
    }

    @Test
    fun partialLauncherUpdateRetriesEvenIfTheClockFormatSwitchesBack() = runTest {
        val store = InMemoryWidgetSnapshotStore()
        var use24Hour = true
        val first = mutableListOf<Boolean>()
        val second = mutableListOf<Boolean>()
        var failSecond = false
        val subject =
            StatusChatsWidgetPublisher(
                store = store,
                untitledLabel = { "New chat" },
                onChanged = {
                    first += use24Hour
                    if (failSecond) error("Second widget update failed")
                    second += use24Hour
                },
                clock = { 1_000L },
                ioDispatcher = StandardTestDispatcher(testScheduler),
                is24HourFormat = { use24Hour },
            )

        subject.publish(homeSurfaceIdentity, confirmed(1))
        use24Hour = false
        failSecond = true
        subject.publish(homeSurfaceIdentity, confirmed(2))
        subject.publish(homeSurfaceIdentity, confirmed(3))
        assertEquals(listOf(true, false, false), first)
        assertEquals(listOf(true), second)

        use24Hour = true
        failSecond = false
        subject.publish(homeSurfaceIdentity, confirmed(4))
        subject.publish(homeSurfaceIdentity, confirmed(5))
        assertEquals(listOf(true, false, false, true), first)
        assertEquals(listOf(true, true), second)
        assertEquals(1, store.writeCount)
    }

    @Test
    fun identicalConfirmationRestoresANewWidgetAfterItsFirstRenderFails() = runTest {
        val store = InMemoryWidgetSnapshotStore()
        val updates = mutableListOf<StatusChatsWidgetSnapshot?>()
        val subject =
            publisher(
                store,
                onChanged = { updates += it },
                clock = { 1_000L },
                ioDispatcher = StandardTestDispatcher(testScheduler),
            )
        subject.publish(homeSurfaceIdentity, confirmed(1))
        val original = checkNotNull(updates.single())
        updates.clear()

        // The launcher adds a widget after the last successful update to all existing widgets.
        val failure = IllegalStateException("New widget update failed")
        val thrown = runCatching { subject.renderCurrent { throw failure } }.exceptionOrNull()
        assertTrue(thrown is IllegalStateException)
        assertEquals(failure.message, thrown?.message)

        subject.publish(homeSurfaceIdentity, confirmed(2))
        assertEquals("Alpha", updates.single()?.chats?.single()?.title)
        subject.renderCurrent { assertEquals(original, it) }
        subject.publish(homeSurfaceIdentity, confirmed(3))
        assertEquals(listOf(original), updates)
        assertEquals(1, store.writeCount)
    }

    @Test
    fun repeatedSignOutRetriesOnlyTheIncompleteLauncherClear() = runTest {
        val store = InMemoryWidgetSnapshotStore()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = mutableListOf<String?>()
        val second = mutableListOf<String?>()
        var failSecond = false
        val subject =
            publisher(
                store,
                onChanged = {
                    val title = it?.chats?.single()?.title
                    first += title
                    if (failSecond) error("Second widget update failed")
                    second += title
                },
                ioDispatcher = dispatcher,
            )
        val sync = HomeScreenSync(backgroundScope, { null }, { subject }, dispatcher)
        val owner = Any()
        try {
            subject.publish(homeSurfaceIdentity, confirmed(1))
            failSecond = true
            sync.clearAndAwait(owner)
            assertNull(store.read())
            assertNull(subject.readCurrent())
            assertNull(first.last())
            assertEquals("Alpha", second.last())

            failSecond = false
            sync.clearAndAwait(owner)
            sync.clearAndAwait(owner)
            assertEquals(listOf("Alpha", null, null), first)
            assertEquals(listOf("Alpha", null), second)
            assertEquals(1, store.clearCount)
        } finally {
            sync.close()
        }
    }

    @Test
    fun retryAfterMidnightPersistsTheTimeAlreadyShownForTheSameContent() = runTest {
        val file = temp.newFolder().resolve("widget-write-fail.preferences_pb")
        val firstUpdate = 1_000L
        var now = firstUpdate
        val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
        withFaultStore(file) { writes, store ->
            val subject =
                publisher(
                    store,
                    onChanged = { refreshes += it },
                    clock = { now },
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                    authentication = TestAuthentication(testAuthenticationState()),
                )
            writes.failWrites = true
            subject.publish(homeSurfaceIdentity, confirmed(now))
            val displayed = checkNotNull(refreshes.single())
            assertEquals(1, displayed.workingCount)
            assertEquals(firstUpdate, displayed.updatedAtMillis)
            assertEquals(1, writes.updateCalls)

            writes.failWrites = false
            now += TimeUnit.DAYS.toMillis(1)
            subject.publish(homeSurfaceIdentity, confirmed(now))
            subject.publish(homeSurfaceIdentity, confirmed(now + 1))
            assertEquals(listOf(displayed, displayed), refreshes)
            assertEquals(2, writes.updateCalls)
        }
        withFaultStore(file) { _, reopened ->
            val saved = checkNotNull(reopened.read())
            assertEquals(listOf("t1"), saved.chats.map { it.threadId })
            assertEquals(firstUpdate, saved.updatedAtMillis)
        }
    }

    @Test
    fun reopeningTheNewWorkspaceRetriesItsSnapshotAfterBothClearAndWriteFail() = runTest {
        val file = temp.newFolder().resolve("widget-switch-retry.preferences_pb")
        val auth = TestAuthentication()
        val next = homeSurfaceIdentity.copy(workspaceId = "org-b")
        val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
        var now = 1_000L
        withFaultStore(file) { writes, store ->
            val subject =
                publisher(
                    store,
                    onChanged = { refreshes += it },
                    clock = { now },
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                    authentication = auth,
                )
            subject.publish(homeSurfaceIdentity, confirmed(now))
            auth.state.value = testAuthenticationState(workspace = next.workspaceId)
            writes.failWrites = true
            assertFalse(subject.clearIfMismatch(next))
            assertNull(refreshes.last())
            refreshes.clear()
            now = 2_000L
            subject.publish(next, confirmed(now))
            val displayed = checkNotNull(refreshes.single())
            assertEquals(next.workspaceId, displayed.workspaceId)
            assertEquals(now, displayed.updatedAtMillis)

            // Reopening the workspace checks its identity before the next chat confirmation.
            assertFalse(subject.clearIfMismatch(next))
            assertEquals(listOf(displayed), refreshes)
            writes.failWrites = false
            now += TimeUnit.DAYS.toMillis(1)
            assertTrue(subject.clearIfMismatch(next))
            assertEquals(displayed, subject.readCurrent())
            subject.publish(next, confirmed(now))
            assertEquals(listOf(displayed, displayed), refreshes)
            assertEquals(5, writes.updateCalls)
        }
        withFaultStore(file) { _, reopened -> assertEquals(refreshes.last(), reopened.read()) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun revocationDuringWorkspaceRecoveryClearsTheWidgetQueuedReadAndDisk() = runTest {
        val file = temp.newFolder().resolve("widget-switch-revoked.preferences_pb")
        val auth = TestAuthentication()
        val next = homeSurfaceIdentity.copy(workspaceId = "org-b")
        val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
        var now = 1_000L
        withFaultStore(file) { writes, store ->
            val subject =
                publisher(
                    store,
                    onChanged = { refreshes += it },
                    clock = { now },
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                    authentication = auth,
                )
            subject.publish(homeSurfaceIdentity, confirmed(now))
            auth.state.value = testAuthenticationState(workspace = next.workspaceId)
            writes.failWrites = true
            assertFalse(subject.clearIfMismatch(next))
            subject.publish(next, confirmed(now))
            assertEquals(next.workspaceId, refreshes.last()?.workspaceId)
            assertEquals("Alpha", refreshes.last()?.chats?.single()?.title)
            refreshes.clear()

            // The old workspace is still on disk when the new one reopens after midnight.
            now += TimeUnit.DAYS.toMillis(1)
            writes.failWrites = false
            val retry = SuspendGate()
            writes.beforeUpdate = { retry.hold() }
            val reopening = async { subject.clearIfMismatch(next) }
            val queuedRead = async {
                retry.started.await()
                subject.readCurrent()
            }
            completeOnExit(retry.release) {
                retry.started.await()
                runCurrent()
                assertFalse(queuedRead.isCompleted)
                auth.state.value = auth.state.value.copy(membershipAccess = emptyList())
            }
            assertTrue(reopening.await())
            assertNull(queuedRead.await())
            subject.publish(next, confirmed(now))
            assertNull(refreshes.single())
            assertNull(store.read())
        }
        withFaultStore(file) { _, reopened -> assertNull(reopened.read()) }
    }

    @Test
    fun identicalConfirmationStillClearsRevokedContentInTheSameTimeContext() = runTest {
        val store = InMemoryWidgetSnapshotStore()
        val auth = TestAuthentication()
        val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
        val subject =
            publisher(
                store,
                onChanged = { refreshes += it },
                clock = { 1_000L },
                ioDispatcher = StandardTestDispatcher(testScheduler),
                authentication = auth,
            )
        subject.publish(homeSurfaceIdentity, confirmed(1_000L))
        auth.state.value = auth.state.value.copy(membershipAccess = emptyList())
        subject.publish(homeSurfaceIdentity, confirmed(2_000L))

        assertEquals(listOf("Alpha", null), refreshes.map { it?.chats?.single()?.title })
        assertNull(store.read())
    }

    @Test
    fun accessLostBeforeOrDuringRetryClearsTheWidgetAndDisk() = runTest {
        val revoked = testAuthenticationState().copy(membershipAccess = emptyList())
        for (duringWrite in listOf(false, true)) {
            val file = temp.newFolder().resolve("widget-revoked.preferences_pb")
            val auth = TestAuthentication(testAuthenticationState())
            val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
            withFaultStore(file) { writes, store ->
                val subject =
                    publisher(
                        store,
                        onChanged = { refreshes += it },
                        ioDispatcher = StandardTestDispatcher(testScheduler),
                        authentication = auth,
                    )
                writes.failWrites = true
                subject.publish(homeSurfaceIdentity, confirmed(1_000L))
                assertEquals("Alpha", refreshes.single()?.chats?.single()?.title)

                writes.failWrites = false
                if (duringWrite) {
                    writes.beforeUpdate = { auth.state.value = revoked }
                } else {
                    auth.state.value = revoked
                }
                subject.publish(homeSurfaceIdentity, confirmed(2_000L))
                subject.publish(homeSurfaceIdentity, confirmed(3_000L))
                assertNull(refreshes.drop(1).single())
                assertNull(store.read())
                assertEquals(if (duringWrite) 3 else 2, writes.updateCalls)
            }
            withFaultStore(file) { _, reopened -> assertNull(reopened.read()) }
        }
    }

    @Test
    fun dateRolloverClearsUnauthorizedRowsAndAllowsRepublishAfterSignIn() = runTest {
        val store = InMemoryWidgetSnapshotStore()
        val auth = TestAuthentication(testAuthenticationState())
        val refreshes = mutableListOf<StatusChatsWidgetSnapshot?>()
        var now = 1_000L
        val subject =
            publisher(
                store = store,
                onChanged = { refreshes += it },
                clock = { now },
                ioDispatcher = StandardTestDispatcher(testScheduler),
                authentication = auth,
            )
        val confirmed =
            ChatListUiState(
                threads = listOf(homeSurfaceChat("t1", "10:00:00", title = "Alpha")),
                confirmedAt = now,
            )
        subject.publish(homeSurfaceIdentity, confirmed)
        assertEquals("Alpha", refreshes.single()?.chats?.single()?.title)

        auth.state.value = AuthenticationState(initialized = true)
        now += TimeUnit.DAYS.toMillis(1)
        subject.publish(homeSurfaceIdentity, confirmed)
        assertNull(refreshes.last())
        assertNull(store.read())
        assertEquals(1, store.writeCount)

        auth.state.value = testAuthenticationState()
        subject.publish(homeSurfaceIdentity, confirmed)
        assertEquals("Alpha", refreshes.last()?.chats?.single()?.title)
        assertEquals(now, store.read()?.updatedAtMillis)
    }
}
