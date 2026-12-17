package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.api.generated.ChatEvents
import ai.okou.android.chatEventWire
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
}
