@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.RunControlPhase as Phase
import ai.okou.android.errorResponse
import androidx.lifecycle.*
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test

internal class RunControlsModelTest : AppFilesFixture() {
    private val secondRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val automation = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    private val input = promptEventWire(CHAT_EVENT, 1, "Keep all input")
    private val twoRuns =
        listOf(input, promptEventWire(HISTORY_LAST_EVENT, 2, "Next", run = secondRun))

    private fun acceptedResponse() = """{"threadId":"$CHAT_PERSONAL"}""".toJsonResponse(201)

    private inner class Workspace(
        val api: ChatListApiFixture,
        val cache: ChatCacheStore,
        val dispatcher: CoroutineDispatcher,
    ) {
        val authorized = AtomicBoolean(true)
        val retired = CompletableDeferred<Unit>()
        val registry = RunControlOwners()
        // Opening a lease for each window would retire the first controller's cache.
        val lease = cache.open(api.identity, authorized::get)
        val scopeJobs = mutableListOf<Job>()
        val requests = ConcurrentLinkedQueue<RecordedRequest>()
        @Volatile var write: () -> MockResponse = { acceptedResponse() }

        init {
            api.interceptCommandPath("/api/chat/events", "POST") {
                requests += it
                write()
            }
        }
    }

    private class Window(
        val workspace: Workspace,
        val history: ConversationHistoryModel,
        val controls: RunControlsModel,
        val owners: ViewModelStore,
    ) {
        val posts
            get() = workspace.requests.map { it.jsonBody() }

        fun assertPosts(count: Int) = assertEquals(count, workspace.requests.size)
    }

    private suspend fun TestScope.withWindow(
        workspace: Workspace,
        retireOnFailure: Boolean = false,
        block: suspend TestScope.(Window) -> Unit,
    ) {
        val owners = ViewModelStore()
        try {
            val api = workspace.api
            val history = owners.testModel {
                ConversationHistoryModel(
                    service = api.service.conversation,
                    cache = workspace.lease,
                    authorized = workspace.authorized::get,
                    onFailure = { throw it },
                    onRead = {},
                    dispatcher = workspace.dispatcher,
                )
            }
            val controls = owners.testModel {
                RunControlsModel(
                    api.service.conversation,
                    workspace.registry,
                    api.identity,
                    history,
                    workspace.authorized::get,
                    {
                        if (!retireOnFailure) throw it
                        workspace.authorized.set(false)
                        owners.clear()
                        workspace.retired.complete(Unit)
                    },
                    workspace.dispatcher,
                )
            }
            workspace.scopeJobs += owners.viewModelScopeJobs()
            history.open(testConfirmedChat())
            history.uiState.first {
                it.phase == HistoryPhase.Ready && it.detailPhase == ChatReadPhase.Ready
            }
            runCurrent()
            block(Window(workspace, history, controls, owners))
        } finally {
            owners.clear()
        }
    }

    private fun controlsTest(
        initial: List<String> = listOf(input),
        block: suspend TestScope.(Window) -> Unit,
    ) = runTest { withControls(initial, block = block) }

    private suspend fun TestScope.withControls(
        initial: List<String> = listOf(input),
        retireOnFailure: Boolean = false,
        block: suspend TestScope.(Window) -> Unit,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        withTestMain(dispatcher) {
            val context = ApplicationProvider.getApplicationContext<TestOkouApplication>()
            ChatCacheStore(context, temporary.newFolder(), dispatcher).useCache { cache ->
                ChatListApiFixture().use { api ->
                    api.setHistoryEvents(CHAT_PERSONAL, initial)
                    val workspace = Workspace(api, cache, dispatcher)
                    try {
                        workspace.lease.use {
                            withWindow(workspace, retireOnFailure) { window ->
                                window.controls.showActionFeedbackFor(CHAT_PERSONAL)
                                block(window)
                            }
                        }
                    } finally {
                        drainScopeJobs(workspace.scopeJobs)
                    }
                }
            }
        }
    }

    private suspend fun Window.refresh() {
        val old = history.state.confirmation?.revision ?: 0
        history.invalidate(CHAT_PERSONAL)
        history.uiState.first {
            it.phase == HistoryPhase.Ready && (it.confirmation?.revision ?: 0) > old
        }
    }

    private suspend fun RunControlsModel.awaitPhase(id: String, phase: Phase) = uiState.first {
        it.phases[id] == phase
    }

    private suspend fun Window.acceptStop(): RunControlIntent {
        val revision = checkNotNull(history.state.confirmation).revision
        controls.stopRuns()
        val accepted = controls.awaitAllAccepted(1).pending.single()
        history.uiState.first { (it.confirmation?.revision ?: 0) > revision }
        return accepted
    }

    @Test
    fun stopSnapshotsAllDisplayedRunsAnd201DoesNotConfirmCompletion() =
        controlsTest(initial = twoRuns) { f ->
            val runs = f.history.state.controlRunIds(f.history.output.state.value)
            f.controls.stop(CHAT_PERSONAL, runs)
            f.controls.stop(CHAT_PERSONAL, runs)
            f.controls.awaitAllAccepted(2)
            val expected = setOf(HISTORY_RUN, secondRun)
            assertEquals(expected, f.posts.map { it.str("interruptsRunId") }.toSet())
            f.assertPosts(2)
            assertEquals(2, f.posts.map { it.str("clientEventId") }.distinct().size)
            assertTrue(
                f.workspace.requests.all {
                    it.getHeader("Authorization") == "Bearer fixture-token"
                },
            )
            assertTrue(f.posts.none { "prompt" in it || "revokesEventId" in it })
            assertEquals(HistoryExecution.Running, f.history.state.transcript?.execution)
        }

    @Test
    fun transientStopFailureRetriesTwiceWithTheSameRequestAndOffersOneFailureNotice() =
        controlsTest { f ->
            f.workspace.write = { errorResponse("UNAVAILABLE", "Unknown after write", 503) }
            f.controls.stopRuns()
            val failed = f.controls.uiState.first { it.actionFailures.isNotEmpty() }
            val receipt = failed.actionFailures.single()
            val intent = receipt.value
            assertEquals(Phase.Retryable, failed.phases[intent.id])
            f.assertPosts(3)
            assertEquals(1, f.posts.distinct().size)
            assertTrue(f.controls.consumeActionFailure(receipt))
            assertFalse(f.controls.consumeActionFailure(receipt))
            f.workspace.write = { acceptedResponse() }
            f.controls.retry(intent.id)
            f.controls.retryAndAwait(intent.id, Phase.Accepted)
            f.assertPosts(4)
            assertEquals(f.posts.first(), f.posts.last())
        }

    @Test
    fun skipEncodesOnlyTheRevokeTargetAndCommandIdentity() {
        val queued =
            historyEventWire(automation, 2, type = "input.automation", payload = "null", run = null)
        controlsTest(initial = listOf(input, queued)) { f ->
            f.controls.skip(CHAT_PERSONAL, automation)
            val skip = f.controls.awaitAllAccepted(1).pending.single()
            val request = f.posts.single()
            assertEquals(automation, request.str("revokesEventId"))
            assertEquals(skip.id, request.str("clientEventId"))
            assertFalse("interruptsRunId" in request || "prompt" in request)
        }
    }

    @Test
    fun stopCheckDenialsClearMissingHistoryUnlessSupersededByReconfirmation() = runTest {
        val anchor = ConversationAnchor(CHAT_EVENT, 18f)
        withControls { f ->
            val intent = f.acceptStop()
            runStep { f.history.rememberReadingAnchor(CHAT_PERSONAL, anchor) }
            f.workspace.api.historyRows = { errorResponse("NOT_FOUND", "Chat missing", 404) }
            runStep { f.controls.checkAndAwait(intent.id, Phase.Unknown) }
            assertEquals(HistoryPhase.Missing, f.history.state.phase)
            assertNull(f.history.state.transcript)
            assertNull(f.history.restoreReadingAnchor(CHAT_PERSONAL))
            f.assertPosts(1)
            f.workspace.cache.open(f.workspace.api.identity, f.workspace.authorized::get).use {
                reopened ->
                assertNull(reopened.loadHistory(CHAT_PERSONAL))
                assertNull(reopened.loadReadingAnchor(CHAT_PERSONAL))
            }
        }
        withControls { f ->
            val intent = f.acceptStop()
            f.history.rememberReadingAnchor(CHAT_PERSONAL, anchor)
            val rows = f.workspace.api.historyRows
            val first = AtomicBoolean(true)
            withGate { gate ->
                f.workspace.api.historyRows = { request ->
                    if (first.getAndSet(false)) {
                        gate.hold { errorResponse("FORBIDDEN", "Access denied", 403) }
                    } else rows(request)
                }
                f.controls.check(CHAT_PERSONAL)
                gate.awaitEntered()
                f.refresh()
            }
            f.controls.awaitPhase(intent.id, Phase.Unknown)
            assertEquals(HistoryPhase.Ready, f.history.state.phase)
            assertEquals(anchor, f.history.restoreReadingAnchor(CHAT_PERSONAL))
            f.assertPosts(1)
        }
    }

    @Test
    fun retiredAuthorizationPreventsPublishingLateReadOrAcceptanceState() = runTest {
        withControls(retireOnFailure = true) { f ->
            f.acceptStop()
            f.workspace.api.historyRows = {
                errorResponse("UNAUTHENTICATED", "Session expired", 401)
            }
            f.controls.check(CHAT_PERSONAL)
            val before = f.controls.state
            runStep { f.workspace.retired.await() }
            assertEquals(before.withAllUnknown(), f.controls.state)
            f.assertPosts(1)
        }
        withControls { f ->
            withGate { gate ->
                f.workspace.write = { gate.hold { acceptedResponse() } }
                f.controls.stopRuns()
                gate.awaitEntered()
                val before = f.controls.state
                f.workspace.authorized.set(false)
                f.owners.clear()
                runStep { gate.open() }
                assertNull(f.history.state.thread)
                f.controls.stopRuns()
                assertEquals(before.withAllUnknown(), f.controls.state)
                f.assertPosts(1)
            }
        }
    }

    @Test
    fun pendingControlsAreSharedUntilTheWorkspaceOwnerEnds() =
        controlsTest(initial = twoRuns) { f ->
            val first = f.acceptStop()
            withWindow(f.workspace) { peer ->
                assertEquals(listOf(first), peer.controls.state.pending)
                peer.controls.stopRuns(secondRun)
                val both = peer.controls.awaitAllAccepted(2)
                assertEquals(both.pending, f.controls.state.pending)
                f.owners.clear()
                assertEquals(both.pending, peer.controls.state.pending)
            }
            f.workspace.api.setHistoryEvents(
                CHAT_PERSONAL,
                twoRuns +
                    historyEventWire(first.id, 3, type = "control.interrupt", payload = "null"),
            )
            withWindow(f.workspace) { fresh ->
                assertTrue(fresh.controls.state.pending.isEmpty())
                assertEquals(listOf(secondRun), fresh.history.state.transcript?.liveRunIds)
                f.assertPosts(2)
            }
        }
}

private val RunControlsModel.state
    get() = uiState.value

private val ConversationHistoryModel.state
    get() = uiState.value

private fun RunControlsModel.stopRuns(vararg runs: String = arrayOf(HISTORY_RUN)) =
    stop(CHAT_PERSONAL, runs.toList())

private suspend fun RunControlsModel.awaitAllAccepted(count: Int) = uiState.first {
    it.pending.size == count && it.phases.values.all { p -> p == Phase.Accepted }
}

private suspend fun RunControlsModel.checkAndAwait(id: String, phase: Phase) =
    check(CHAT_PERSONAL).let { uiState.first { it.phases[id] == phase } }

private suspend fun RunControlsModel.retryAndAwait(id: String, phase: Phase) =
    retry(id).let { uiState.first { it.phases[id] == phase } }

private fun RunControlsState.withAllUnknown() = copy(phases = phases.mapValues { Phase.Unknown })
