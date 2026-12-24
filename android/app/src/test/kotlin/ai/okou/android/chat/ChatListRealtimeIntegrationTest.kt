@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.TestRealtimeService
import ai.okou.android.advanceAndRun
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.ProjectEvents
import ai.okou.android.api.generated.ProjectEventsEventsItem
import ai.okou.android.api.generated.ProjectEventsEventsItemKind as ProjectEventKind
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.api.httpError
import ai.okou.android.chat.ChatListFilter as Filter
import ai.okou.android.chat.ChatReadPhase as Phase
import ai.okou.android.chat.ChatRowAction as Action
import ai.okou.android.chatEventWire
import ai.okou.android.push.AndroidNotificationReconciler
import ai.okou.android.runStep
import ai.okou.android.settleAfter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ChatListRealtimeIntegrationTest : ChatListWorkspaceTestFixture() {
    @Test
    fun matchingProjectEventConfirmsHeldRequestAndPreventsReplayAfterLookup() = runTest {
        for (lookupPending in listOf(false, true)) {
            val pendingReceipt = deferred<ConfirmedProject>()
            val realtime = TestRealtimeService()
            val calls = mutableListOf<String>()
            var receipt: ProjectEventsEventsItem? = null
            val service =
                Service().apply {
                    createProjectWrite = { _, _, _ ->
                        calls += "POST"
                        if (lookupPending) throw httpError(503)
                        pendingReceipt.await()
                    }
                    projectDetailRead = {
                        calls += "GET"
                        pendingReceipt.await()
                    }
                    projectEventsRead = { since ->
                        ProjectEvents(listOfNotNull(receipt).filter { it.seqId > since }, false)
                    }
                }
            withCatchUpModel(service, realtime) { model ->
                settleAfter { updates.foreground(true) }
                settleAfter { model.createProject("Research") }
                val attempt = checkNotNull(model.state.projectList.creation)
                val expectedCalls = if (lookupPending) listOf("POST", "GET") else listOf("POST")
                assertEquals(expectedCalls, calls)
                receipt =
                    projectEvent(
                        kind = ProjectEventKind.CREATED,
                        name = "Research",
                        id = attempt.id,
                        projectId = attempt.id,
                        sortOrder = "a0",
                    )
                settleAfter { realtime.invalidate(ChatChanges(list = true)) }
                assertEquals(ProjectCreatePhase.Confirmed, model.state.projectList.creation?.phase)
                assertEquals("Research", model.singleProject.name)
                model.dismissProjectCreation()
                if (lookupPending) reject(pendingReceipt, httpError(404), settle = true)
                else
                    complete(
                        pendingReceipt,
                        confirmedProject("Research", attempt.id, "a0"),
                        settle = true,
                    )
                assertNull(model.state.projectList.creation)
                assertEquals(attempt.id, model.singleProject.id)
                assertEquals(expectedCalls, calls)
            }
        }
    }

    @Test
    fun lostReadResponseRollsBackAndLaterAcceptsAnAuthoritativeWatermark() {
        var confirmedAt: String? = null
        var writes = 0
        foregroundModelTest(
            setup = {
                statusRead = { unreadIndicators() }
                readWrite = { _, _ ->
                    writes++
                    throw lostResponse()
                }
                detailRead = { ThreadDetail(confirmedAt) }
            },
        ) { _, realtime, model ->
            model.selectFilter(Filter.Unread)
            runRowAction(model, Action.MarkRead, settle = true)
            val pending = model.state
            assertTrue(pending.isUnread(CHAT_PERSONAL))
            assertTrue(pending.readIntents.isEmpty())
            assertEquals(Action.MarkRead, pending.failedRowAction?.action)
            assertNull(pending.rowUndo)
            model.dismissRowActionFailure(checkNotNull(pending.failedRowAction))
            confirmedAt = CHAT_DATE
            settleAfter { realtime.invalidate(ChatChanges(readCursor = true)) }
            val confirmed = model.state
            assertEquals(1, writes)
            assertFalse(confirmed.isUnread(CHAT_PERSONAL))
            confirmed.assertRowIdle(checkUndo = true, checkReadIntents = true)
        }
    }

    @Test
    fun realtimeReadStartedBeforeWriteResponseCanConfirmWithoutAnotherListRead() {
        val events = mutableListOf(chatEventWire())
        val writeResponse = gate()
        val readResponse = gate()
        val statusResponse = deferred<Indicators>()
        var reads = 0
        foregroundModelTest(
            setup = {
                listRead = {
                    reads++
                    page(events)
                }
                muteWrite = { threadId, muted, eventId ->
                    events.add(mutedEvent(18, muted, eventId, threadId))
                    writeResponse.await()
                }
            },
        ) { source, realtime, model ->
            val initialReads = reads
            source.statusRead = { statusResponse.await() }
            model.refreshIndicators()
            runRowAction(model, Action.Mute)
            source.listRead = {
                reads++
                val captured = page(events)
                readResponse.await()
                captured
            }
            runStep { realtime.invalidate(ChatChanges(list = true)) }
            assertEquals(initialReads + 1, reads)
            release(writeResponse)
            release(readResponse)
            model.assertPhases(list = Phase.Ready, indicators = Phase.Loading)
            complete(statusResponse, EmptyIndicators, settle = true)
            assertEquals(initialReads + 1, reads)
            val state = model.state
            assertEquals(true, state.threads.single().muted)
            state.assertRowIdle()
        }
    }

    @Test
    fun chatListMutationsAndAblySignalsTriggerNotificationReconciliation() {
        val triggers = mutableListOf<Long>()
        val events = mutableListOf(17L to chatEventWire())
        var nextSeq = 17L
        fun append(event: (Long) -> String) {
            val seq = ++nextSeq
            events += seq to event(seq)
        }
        val realtime = TestRealtimeService()
        refreshedModelTest(
            realtime = realtime,
            onNotificationsMayBeRead = { triggers += it },
            setup = {
                eventsRead = { since ->
                    page(events.filter { it.first > (since ?: 0L) }.map { it.second })
                }
                statusRead = { unreadIndicators() }
                readWrite = { _, _ -> ReadState(newerReadAt) }
                markAllReadWrite = {}
                muteWrite = { _, muted, eventId -> append { mutedEvent(it, muted, eventId) } }
                archiveWrite = { _, archived, eventId ->
                    append { archiveEvent(it, archived, eventId) }
                }
                deleteWrite = { _, eventId -> append { deletedEvent(it, eventId) } }
                deleteProjectWrite = { _, _ -> }
                projectSnapshotRead = { singleProjectSnapshot("Project A") }
            },
        ) { _, model ->
            fun assertImmediate(action: () -> Unit) {
                triggers.clear()
                action()
                assertEquals(listOf(0L), triggers)
            }
            // MarkRead triggers immediate reconcile (0L).
            runRowAction(model, Action.MarkRead)
            assertTrue(0L in triggers)
            // MarkAllRead triggers immediate reconcile (0L).
            assertImmediate {
                refreshAll(model)
                assertTrue(model.state.canMarkAllRead())
                runStep { model.markAllRead() }
            }
            for (action in listOf(Action.Mute, Action.Archive)) {
                assertImmediate { runRowAction(model, action) }
            }
            // Undoing Unarchive (re-archiving via undoRequest) also triggers immediate reconcile.
            triggers.clear()
            runRowAction(model, Action.Unarchive)
            assertTrue(triggers.isEmpty())
            assertImmediate { undoRow(model) }
            assertImmediate { runRowAction(model, Action.Delete) }
            assertImmediate { deleteProject(model) }
            // Ably read-cursor invalidation triggers debounced reconcile (350L).
            runStep { updates.foreground(true) }
            triggers.clear()
            runStep { realtime.invalidate(ChatChanges(readCursor = true)) }
            assertEquals(
                listOf(AndroidNotificationReconciler.ABLY_RECONCILE_DEBOUNCE_MILLIS),
                triggers,
            )
            runStep { updates.foreground(false) }
        }
    }

    @Test
    fun projectAndIndicatorReadsRecoverIndependentlyAndKeepConfirmedContent() {
        val projectAttempts = mutableListOf<Long>()
        val indicatorAttempts = mutableListOf<Long>()
        var failing = false
        val unread = mapOf(CHAT_PERSONAL to CHAT_DATE)
        foregroundModelTest(settle = false) { service, realtime, model ->
            service.projectEventsRead = {
                if (failing) {
                    projectAttempts.add(testScheduler.currentTime)
                    if (projectAttempts.size == 1) throw httpError(429, retryAfter = 5)
                }
                EmptyProjectEvents
            }
            service.statusRead = {
                if (!failing) Indicators(emptyMap(), unread)
                else {
                    indicatorAttempts.add(testScheduler.currentTime)
                    if (indicatorAttempts.size <= 3) throw lostResponse("No response")
                    EmptyIndicators
                }
            }
            refreshAll(model)
            val confirmed = model.state
            assertNotNull(confirmed.projectsSource)
            assertEquals(unread, confirmed.displayUnreadAt)
            assertFalse(confirmed.threads.isEmpty())
            failing = true
            val start = testScheduler.currentTime
            refreshAll(model)
            runStep { realtime.invalidate(ChatChanges(list = true, indicators = true)) }
            advanceAndRun(2_999)
            assertEquals(listOf(start), projectAttempts)
            assertEquals(listOf(start), indicatorAttempts)
            model.assertPhases(indicators = Phase.Loading, projects = Phase.Loading)
            assertEquals(confirmed.projects, model.state.projects)
            assertEquals(confirmed.threads, model.state.threads)
            assertEquals(unread, model.state.displayUnreadAt)
            advanceAndRun(1)
            assertEquals(listOf(start, start + 3_000), indicatorAttempts)
            assertEquals(listOf(start), projectAttempts)
            advanceAndRun(2_000)
            assertEquals(listOf(start, start + 5_000), projectAttempts)
            model.assertPhases(indicators = Phase.Loading, projects = Phase.Ready)
            advanceAndRun(1_000)
            assertEquals(Phase.Loading, model.state.indicatorsPhase)
            assertEquals(unread, model.state.displayUnreadAt)
            advanceAndRun(9_000)
            assertEquals(listOf(0L, 3_000L, 6_000L, 12_000L), indicatorAttempts.map { it - start })
            assertEquals(Phase.Ready, model.state.indicatorsPhase)
            assertEquals(emptyMap<String, String>(), model.state.displayUnreadAt)
            assertEquals(listOf(start, start + 5_000), projectAttempts)
        }
    }

    @Test
    fun reconnectRetainsTrailingListDemandAndDoesNotBlockProjectsOrIndicators() {
        val events = mutableListOf(chatEventWire())
        val olderRead = gate()
        var listReads = 0
        var projectReads = 0
        var indicatorReads = 0
        foregroundModelTest(
            setup = {
                listRead = {
                    listReads++
                    page(events)
                }
                statusRead = {
                    indicatorReads++
                    EmptyIndicators
                }
                projectEventsRead = {
                    projectReads++
                    EmptyProjectEvents
                }
            },
        ) { source, realtime, model ->
            val initialList = listReads
            val initialProjects = projectReads
            val initialIndicators = indicatorReads
            source.listRead = {
                listReads++
                val captured = page(events)
                if (listReads == initialList + 1) olderRead.await()
                captured
            }
            refreshList(model)
            events.add(renamedEvent(18, "Seen after reconnect", AltEventId))
            realtime.invalidate()
            refreshAll(model)
            assertEquals(initialList + 1, listReads)
            assertTrue(projectReads > initialProjects)
            assertTrue(indicatorReads > initialIndicators)
            release(olderRead, settle = true)
            assertEquals(initialList + 2, listReads)
            assertEquals("Seen after reconnect", model.singleThread.title)
        }
    }
}
