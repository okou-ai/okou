package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ContentReadFreshnessMillis
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.chatEventWire
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ChatRowMutationOwnerTest : ChatListModelTestFixture() {
    @Test
    fun updateRequiredDeleteRollsBackWhileRefreshIsHeldAndReportsFailure() = runTest {
        val refresh = CompletableDeferred<Unit>()
        val rejection = CompletableDeferred<Unit>()
        val failures = mutableListOf<Exception>()
        val events =
            mutableListOf(
                chatEventWire(),
                chatEventWire(id = HISTORY_LAST_EVENT, seq = 18, thread = CHAT_IN_PROJECT),
            )
        var reads = 0
        val source =
            object : Service() {
                override suspend fun chatEvents(since: Long?): ChatEvents {
                    if (since != null && ++reads == 1) {
                        refresh.await()
                        throw ApiFailure.Network(IOException("Unavailable list"))
                    }
                    return page(events)
                }

                override suspend fun deleteThread(threadId: String, eventId: String) {
                    rejection.await()
                    throw ApiFailure.UpdateRequired(RequiredUpdate("0.3.0"))
                }
            }
        withCatchUpModel(source, onFailure = failures::add) { model ->
            model.refresh()
            runCurrent()
            model.refreshList()
            runCurrent()
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.Delete))
            runCurrent()
            assertTrue(model.uiState.value.threads.single { it.id == CHAT_PERSONAL }.hidden == true)

            rejection.complete(Unit)
            runCurrent()
            val rolledBack = model.uiState.value
            assertEquals(ChatReadPhase.Loading, rolledBack.listPhase)
            assertTrue(rolledBack.pendingRowActions.isEmpty())
            assertEquals(ChatRowAction.Delete, rolledBack.rowActionFailures.lastOrNull()?.action)
            assertEquals(
                setOf(CHAT_PERSONAL, CHAT_IN_PROJECT),
                chatListGroups(rolledBack).flatMap { it.threads }.map { it.id }.toSet(),
            )
            val failure = failures.single() as ApiFailure.UpdateRequired
            assertEquals("0.3.0", failure.requirement.minimumSupportedVersion)

            refresh.complete(Unit)
            runCurrent()
        }
    }

    @Test
    fun updateRequiredPinReorderDiscardsRejectedStepsKeepsSubmittedStepAndReportsFailure() =
        runTest {
            val moved = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
            val next = CHAT_IN_PROJECT
            val rejected = "33333333-3333-4333-8333-333333333333"
            val submitted = CHAT_PERSONAL
            val events = pinnedEvents(moved, next, rejected, submitted).toMutableList()
            val hold = CompletableDeferred<Unit>()
            val readback = CompletableDeferred<Unit>()
            val requested = mutableListOf<String>()
            val failures = mutableListOf<Exception>()
            val source =
                object : Service() {
                    override suspend fun chatEvents(since: Long?): ChatEvents {
                        if (since != null) readback.await()
                        return page(events)
                    }

                    override suspend fun reorderPinnedThread(
                        threadId: String,
                        pinOrder: String,
                        eventId: String,
                    ) {
                        requested.add(threadId)
                        if (threadId == rejected) {
                            hold.await()
                            throw ApiFailure.UpdateRequired(RequiredUpdate("0.3.0"))
                        }
                        events.add(
                            chatEventWire(
                                id = eventId,
                                seq = 25,
                                thread = threadId,
                                kind = "sort_touched",
                                extra = ""","pinOrder":"$pinOrder"""",
                            ),
                        )
                    }
                }
            withCatchUpModel(source, onFailure = failures::add) { model ->
                model.refresh()
                runCurrent()
                assertTrue(model.performRowAction(moved, ChatRowAction.MovePinDown))
                runCurrent()
                assertEquals(
                    listOf(next, moved, rejected, submitted),
                    model.uiState.value.threads.map { it.id },
                )

                hold.complete(Unit)
                runCurrent()
                val partial = model.uiState.value
                assertEquals(ChatReadPhase.Loading, partial.listPhase)
                assertEquals(
                    ChatRowAction.MovePinDown,
                    partial.rowActionFailures.lastOrNull()?.action,
                )
                assertEquals(listOf(submitted, rejected), requested)
                assertEquals(
                    mapOf(moved to "a0", next to "a0", rejected to "a0", submitted to "a3"),
                    partial.threads.associate { it.id to it.pinOrder },
                )
                val failure = failures.single() as ApiFailure.UpdateRequired
                assertEquals("0.3.0", failure.requirement.minimumSupportedVersion)

                events.add(
                    chatEventWire(
                        id = HISTORY_LAST_EVENT,
                        seq = 26,
                        thread = submitted,
                        kind = "sort_touched",
                        extra = ""","pinOrder":"a4"""",
                    ),
                )
                readback.complete(Unit)
                runCurrent()
                assertTrue(model.uiState.value.pendingRowActions.isEmpty())
                assertEquals(
                    "a4",
                    model.uiState.value.threads.single { it.id == submitted }.pinOrder,
                )
            }
        }

    @Test
    fun chatListModelIsCacheStaleUsesInjectedWallClockAndRejectsBackwardClockJumps() = runTest {
        val confirmedAt = 1_000_000L
        var now = confirmedAt
        withCatchUpModel(Service(), wallMillis = { now }) { model ->
            assertFalse(model.isCacheStale(confirmedAt))
            now = confirmedAt + ContentReadFreshnessMillis
            assertFalse(model.isCacheStale(confirmedAt))
            now = confirmedAt + ContentReadFreshnessMillis + 1L
            assertTrue(model.isCacheStale(confirmedAt))
            now = confirmedAt - 1L
            assertTrue(model.isCacheStale(confirmedAt))
        }
    }

    @Test
    fun readMutationRollsBackOnUpdateRequiredAndUnauthenticatedButKeeps409ForReadback() = runTest {
        val failures = mutableListOf<Exception>()
        var nextFailure: Exception = ApiFailure.UpdateRequired(RequiredUpdate("0.3.0"))
        var readbackGate: CompletableDeferred<Unit>? = null
        var serverUnread = true
        val source =
            object : Service() {
                override suspend fun indicators(): Indicators {
                    readbackGate?.await()
                    return if (serverUnread) unreadIndicators(CHAT_PERSONAL)
                    else Indicators(emptyMap(), emptyMap())
                }

                override suspend fun threadDetail(threadId: String) =
                    ThreadDetail(if (serverUnread) null else CHAT_DATE)

                override suspend fun markRead(
                    threadId: String,
                    throughEventId: String?,
                ): ReadState {
                    throw nextFailure
                }
            }
        withCatchUpModel(source, onFailure = failures::add) { model ->
            model.refresh()
            runCurrent()
            assertTrue(model.uiState.value.isUnread(CHAT_PERSONAL))

            val updateGate = CompletableDeferred<Unit>()
            readbackGate = updateGate
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead))
            runCurrent()
            assertTrue(model.uiState.value.isUnread(CHAT_PERSONAL))
            assertEquals(1, model.uiState.value.rowActionFailures.size)
            assertTrue(failures.single() is ApiFailure.UpdateRequired)
            updateGate.complete(Unit)
            runCurrent()

            nextFailure = ApiFailure.Unauthenticated()
            val unauthGate = CompletableDeferred<Unit>()
            readbackGate = unauthGate
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead))
            runCurrent()
            assertTrue(model.uiState.value.isUnread(CHAT_PERSONAL))
            assertEquals(2, model.uiState.value.rowActionFailures.size)
            assertTrue(failures.last() is ApiFailure.Unauthenticated)
            unauthGate.complete(Unit)
            runCurrent()

            nextFailure = ApiFailure.Http(409, null, null, null)
            val conflictGate = CompletableDeferred<Unit>()
            readbackGate = conflictGate
            serverUnread = false
            assertTrue(model.performRowAction(CHAT_PERSONAL, ChatRowAction.MarkRead))
            runCurrent()
            assertFalse(model.uiState.value.isUnread(CHAT_PERSONAL))
            assertEquals(2, model.uiState.value.rowActionFailures.size)
            conflictGate.complete(Unit)
            runCurrent()
            assertFalse(model.uiState.value.isUnread(CHAT_PERSONAL))
            assertEquals(2, model.uiState.value.rowActionFailures.size)
            assertTrue(model.uiState.value.pendingRowActions.isEmpty())
        }
    }

    @Test
    fun projectCreationTreatsRateLimitAsUnexecutedInsteadOfUnconfirmed() = runTest {
        var attempts = 0
        var lookups = 0
        val source =
            object : TestChatService() {
                override suspend fun createProject(
                    projectId: String,
                    name: String,
                    fromThreadId: String?,
                ): ConfirmedProject {
                    attempts++
                    throw ApiFailure.Http(429, null, null, 0L)
                }

                override suspend fun projectDetail(projectId: String): ConfirmedProject {
                    lookups++
                    throw ApiFailure.Http(404, null, null, null)
                }
            }
        withCatchUpModel(source) { model ->
            model.createProject("Launch")
            advanceUntilIdle()
            assertEquals(3, attempts)
            assertEquals(0, lookups)
            assertEquals(
                ProjectCreatePhase.Rejected,
                model.uiState.value.projectList.creation?.phase,
            )
        }
    }
}
