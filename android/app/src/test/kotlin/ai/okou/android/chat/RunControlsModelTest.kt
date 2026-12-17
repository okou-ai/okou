package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.chat.RunControlPhase as Phase
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
internal abstract class RunControlsModelTestFixture {
    @get:Rule val temporary = TemporaryFolder()
    protected val secondRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    protected val automation = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    protected val twoRuns by lazy { listOf(input("first", 1), input("second", 2, secondRun)) }

    protected fun eventId(label: String) = UUID.nameUUIDFromBytes(label.toByteArray()).toString()

    protected fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

    protected fun acceptedResponse() =
        jsonResponse("""{"threadId":"$CHAT_PERSONAL"}""").setResponseCode(201)

    protected fun errorResponse(code: String, message: String, status: Int) =
        jsonResponse("""{"error":{"code":"$code","message":"$message"}}""").setResponseCode(status)

    protected fun detailResponse(lastReadAt: String?) =
        jsonResponse("""{"lastReadAt":${lastReadAt?.let { "\"$it\"" } ?: "null"}}""")

    protected fun thread(id: String = CHAT_PERSONAL) =
        Json.decodeFromString<ChatArchive>(
                """{"chatThreads":[{"id":"$id","projectId":null,"title":"Thread","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null}]}""",
            )
            .chatThreads
            .single()

    protected fun input(
        id: String,
        seq: Long,
        run: String? = HISTORY_RUN,
        type: String = "input.prompt",
    ) =
        historyEventWire(
            if (id.length == 36) id else eventId(id),
            seq,
            type = type,
            payload =
                """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Keep all input"}]}}""",
            run = run,
        )

    protected fun controlEvent(
        id: String,
        seq: Long,
        type: String,
        run: String? = HISTORY_RUN,
        revoke: String? = null,
    ) =
        historyEventWire(
            if (id.length == 36) id else eventId(id),
            seq,
            type = type,
            payload = "null",
            run = run,
            revoke = revoke,
        )

    protected class Remote(api: ChatListApiFixture) {
        val rows = AtomicReference<List<HistoryEvent>>(emptyList())
        val posts = ConcurrentLinkedQueue<JsonObject>()
        val requests = ConcurrentLinkedQueue<RecordedRequest>()
        val failRows = AtomicBoolean()
        @Volatile
        var write: (JsonObject) -> MockResponse = {
            jsonResponse("""{"threadId":"$CHAT_PERSONAL"}""").setResponseCode(201)
        }

        fun set(vararg values: String) = rows.set(values.map(HistoryEvent::decode))

        init {
            api.historyRows = { request ->
                if (failRows.get())
                    jsonResponse(
                            """{"error":{"code":"READ_FAILED","message":"Read unavailable"}}""",
                        )
                        .setResponseCode(503)
                else {
                    val id = checkNotNull(request.requestUrl).pathSegments[2]
                    val selected = rows.get().filter { it.threadId == id }
                    val since = request.requestUrl?.queryParameter("sinceSeqId")?.toLong() ?: 0
                    val tail =
                        selected.filter { it.seqId > since }.joinToString(",") { it.archiveJson() }
                    val last = selected.lastOrNull()
                    jsonResponse(
                        """{"rows":[$tail],"cursor":{"lastEventId":${last?.let { "\"${it.id}\"" } ?: "null"},"lastSeqId":${last?.seqId ?: 0}},"hasMore":false}""",
                    )
                }
            }
            api.commandResponse = { request ->
                if (
                    request.method == "POST" &&
                        request.requestUrl?.encodedPath == "/api/chat/events"
                ) {
                    val body = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                    posts += body
                    requests += request
                    write(body)
                } else null
            }
        }
    }

    protected class Fixture(
        val api: ChatListApiFixture,
        val remote: Remote,
        val history: ConversationHistoryModel,
        val controls: RunControlsModel,
        val registry: RunControlOwners,
        val owners: ViewModelStore,
        val authorized: AtomicBoolean,
        val retired: CompletableDeferred<Unit>,
        val dispatcher: CoroutineDispatcher,
        val cache: ChatCacheStore,
    )

    protected class Peer(
        val controls: RunControlsModel,
        val history: ConversationHistoryModel,
        val owners: ViewModelStore,
    )

    private suspend fun TestScope.withOwnerSession(
        api: ChatListApiFixture,
        cache: ChatCacheStore,
        registry: RunControlOwners,
        dispatcher: CoroutineDispatcher,
        authorized: () -> Boolean,
        onAuthFailure: (ViewModelStore, Exception) -> Unit,
        beforeWait: (RunControlsModel) -> Unit = {},
        block:
            suspend TestScope.(ConversationHistoryModel, RunControlsModel, ViewModelStore) -> Unit,
    ) {
        val lease = cache.open(api.identity, authorized)
        val history =
            ConversationHistoryModel(
                api.service,
                lease,
                backgroundScope,
                authorized,
                { throw it },
                {},
                dispatcher,
            )
        val owners = ViewModelStore()
        try {
            val controls =
                RunControlsModel(
                        api.service,
                        registry,
                        api.identity,
                        history,
                        authorized,
                        { onAuthFailure(owners, it) },
                        dispatcher,
                    )
                    .also { owners.put("controls", it) }
            history.open(thread())
            beforeWait(controls)
            history.uiState.first {
                it.phase == HistoryPhase.Ready && it.detailPhase == ChatReadPhase.Ready
            }
            runCurrent()
            block(history, controls, owners)
        } finally {
            owners.clear()
            history.close()
            lease.close()
        }
    }

    protected fun controlsTest(
        initial: List<String> = listOf(input("input", 1)),
        retireOnFailure: Boolean = false,
        block: suspend TestScope.(Fixture) -> Unit,
    ) = runTest { withControls(initial, retireOnFailure, block) }

    protected suspend fun TestScope.withControls(
        initial: List<String> = listOf(input("input", 1)),
        retireOnFailure: Boolean = false,
        block: suspend TestScope.(Fixture) -> Unit,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val context = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val cache = ChatCacheStore(context, temporary.newFolder(), dispatcher)
        val registry = RunControlOwners()
        val auth = AtomicBoolean(true)
        val retired = CompletableDeferred<Unit>()
        try {
            ChatListApiFixture().use { api ->
                val remote = Remote(api).apply { set(*initial.toTypedArray()) }
                withOwnerSession(
                    api,
                    cache,
                    registry,
                    dispatcher,
                    auth::get,
                    { owners, e ->
                        if (!retireOnFailure) throw e
                        auth.set(false)
                        owners.clear()
                        retired.complete(Unit)
                    },
                    beforeWait = { it.showActionFeedbackFor(CHAT_PERSONAL) },
                ) { history, controls, owners ->
                    block(
                        Fixture(
                            api,
                            remote,
                            history,
                            controls,
                            registry,
                            owners,
                            auth,
                            retired,
                            dispatcher,
                            cache,
                        ),
                    )
                }
            }
        } finally {
            cache.close()
            Dispatchers.resetMain()
        }
    }

    protected suspend fun TestScope.withPeer(
        fixture: Fixture,
        block: suspend TestScope.(Peer) -> Unit,
    ) =
        withOwnerSession(
            fixture.api,
            fixture.cache,
            fixture.registry,
            fixture.dispatcher,
            { true },
            { _, e -> throw e },
        ) { history, controls, owners ->
            block(Peer(controls, history, owners))
        }

    protected suspend fun Fixture.refresh() {
        val old = history.state.confirmation?.revision ?: 0
        history.invalidate(CHAT_PERSONAL)
        history.uiState.first {
            it.phase == HistoryPhase.Ready && (it.confirmation?.revision ?: 0) > old
        }
    }

    protected suspend fun RunControlsModel.awaitPhase(id: String, phase: Phase) = uiState.first {
        it.phases[id] == phase
    }

    protected suspend fun RunControlsModel.awaitSingleAccepted(): RunControlIntent =
        uiState.first { it.phases.values.singleOrNull() == Phase.Accepted }.pending.single()

    protected suspend fun Fixture.accept(
        count: Int = 1,
        submit: RunControlsModel.() -> Unit,
    ): RunControlsState {
        val revision = checkNotNull(history.state.confirmation).revision
        controls.submit()
        val accepted = controls.awaitAllAccepted(count)
        history.uiState.first { (it.confirmation?.revision ?: 0) > revision }
        return accepted
    }

    protected suspend fun Fixture.acceptStop(): RunControlIntent = accept {
        stopRuns()
    }
        .pending
        .single()

    protected suspend fun withGate(
        install: (CompletableDeferred<Unit>, CountDownLatch) -> Unit,
        onFinally: () -> Unit = {},
        block: suspend (CompletableDeferred<Unit>, CountDownLatch) -> Unit,
    ) {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        install(entered, release)
        try {
            block(entered, release)
        } finally {
            onFinally()
            release.countDown()
        }
    }

    protected suspend fun Fixture.withHeldEventRows(
        onHold: (RecordedRequest) -> Unit = {},
        onFinally: () -> Unit = {},
        block: suspend (CompletableDeferred<Unit>, CountDownLatch) -> Unit,
    ) {
        val first = AtomicBoolean(true)
        withGate(
            install = { entered, release ->
                api.beforeHistoryResponse = { request ->
                    if (
                        request.requestUrl?.pathSegments?.last() == "event-rows" &&
                            first.getAndSet(false)
                    ) {
                        onHold(request)
                        entered.complete(Unit)
                        release.await()
                    }
                }
            },
            onFinally = onFinally,
            block = block,
        )
    }

    protected suspend fun Fixture.withHeldWrite(
        predicate: (JsonObject) -> Boolean = { true },
        block: suspend (CompletableDeferred<Unit>, CountDownLatch) -> Unit,
    ) {
        val first = AtomicBoolean(true)
        withGate(
            install = { entered, release ->
                remote.write = { body ->
                    if (predicate(body) && first.getAndSet(false)) {
                        entered.complete(Unit)
                        release.await()
                    }
                    acceptedResponse()
                }
            },
            block = block,
        )
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class RunControlsModelTest : RunControlsModelTestFixture() {
    @Test
    fun stopSnapshotsAllDisplayedRunsAnd201DoesNotConfirmCompletion() =
        controlsTest(initial = twoRuns) { f ->
            val runs = f.history.state.controlRunIds(f.history.output.state.value)
            f.controls.stop(CHAT_PERSONAL, runs)
            f.controls.stop(CHAT_PERSONAL, runs)
            f.controls.awaitAllAccepted(2)
            assertEquals(
                setOf(HISTORY_RUN, secondRun),
                f.remote.posts.map { it.str("interruptsRunId") }.toSet(),
            )
            assertEquals(2, f.remote.posts.size)
            assertEquals(2, f.remote.posts.map { it.str("clientEventId") }.distinct().size)
            assertTrue(
                f.remote.requests.all { it.getHeader("Authorization") == "Bearer fixture-token" },
            )
            assertTrue(f.remote.posts.none { "prompt" in it || "revokesEventId" in it })
            assertEquals(HistoryExecution.Running, f.history.state.transcript?.execution)
        }

    @Test
    fun transientStopFailureRetriesTwiceWithTheSameRequestAndOffersOneFailureNotice() =
        controlsTest { f ->
            f.remote.write = { errorResponse("UNAVAILABLE", "Unknown after write", 503) }
            f.controls.stopRuns()
            val failed = f.controls.uiState.first { it.actionFailures.isNotEmpty() }
            val receipt = failed.actionFailures.single()
            val intent = receipt.value
            assertEquals(Phase.Retryable, failed.phases[intent.id])
            assertEquals(3, f.remote.posts.size)
            assertEquals(1, f.remote.posts.distinct().size)
            assertTrue(f.controls.consumeActionFailure(receipt))
            assertFalse(f.controls.consumeActionFailure(receipt))
            f.remote.write = { acceptedResponse() }
            f.controls.retry(intent.id)
            f.controls.retryAndAwait(intent.id, Phase.Accepted)
            assertEquals(4, f.remote.posts.size)
            assertEquals(f.remote.posts.first(), f.remote.posts.last())
        }

    @Test
    fun anotherActorsInterruptSettlesTheTargetWithoutReplayingOurUnknownRequest() =
        controlsTest { f ->
            f.controls.stopRuns()
            f.controls.awaitSingleAccepted()
            f.remote.set(input("input", 1), controlEvent("other-actor", 2, "control.interrupt"))
            f.controls.check(CHAT_PERSONAL)
            assertTrue(f.controls.awaitSettled().actionFailures.isEmpty())
            assertEquals(1, f.remote.posts.size)
        }

    @Test
    fun supersedingRunAndStaleDisplayedThreadCannotInheritAnOldStop() = controlsTest { f ->
        f.remote.set(
            input("input", 1),
            controlEvent("terminal", 2, "run.completed"),
            input("new", 3, secondRun),
        )
        f.refresh()
        f.controls.stopRuns()
        assertTrue(f.remote.posts.isEmpty())
        f.history.open(thread(CHAT_IN_PROJECT))
        f.controls.stopRuns(secondRun)
        assertTrue(f.remote.posts.isEmpty())
    }

    @Test
    fun retryOfAnOldRunThatEndedCannotStopTheReplacementRun() = controlsTest { f ->
        f.controls.stopRuns()
        val intent = f.controls.awaitSingleAccepted()
        f.refresh()
        f.controls.checkAndAwait(intent.id, Phase.Retryable)
        f.remote.set(
            input("input", 1),
            controlEvent("end", 2, "run.completed"),
            input("replacement", 3, secondRun),
        )
        f.controls.retry(intent.id)
        f.controls.awaitSettled()
        assertEquals(1, f.remote.posts.size)
    }

    @Test
    fun queueVisibilitySurvivesDetailRefreshWithoutRescanningMessages() {
        val rows =
            listOf(
                    input("active", 1),
                    input("manual", 2, run = null),
                    input(automation, 3, run = null, type = "input.automation"),
                )
                .map(HistoryEvent::decode)
        val projected =
            projectHistory(HistoryCheckpoint(CHAT_PERSONAL, rows, HistoryCursor(automation, 3)))
        var reads = 0
        val messages =
            object : AbstractList<HistoryMessage>() {
                override val size = projected.messages.size

                override fun get(index: Int): HistoryMessage {
                    reads++
                    return projected.messages[index]
                }
            }
        val history = ConversationUiState(thread(), projected.copy(messages = messages))
        val controls = RunControlsState()
        assertEquals(setOf(automation), controls.visibleQueueIds(history, CHAT_PERSONAL))
        reads = 0
        val refreshing = history.copy(detailPhase = ChatReadPhase.Loading)
        assertEquals(setOf(automation), controls.visibleQueueIds(refreshing, CHAT_PERSONAL))
        assertTrue(controls.visibleQueueIds(refreshing, CHAT_IN_PROJECT).isEmpty())
        assertEquals(0, reads)
    }

    @Test
    fun skipTargetsOnlyUnassignedAutomationAndSettlesWhenItIsClaimed() {
        val manual = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
        val active = eventId("input")
        val queuedAuto = controlEvent(automation, 3, "input.automation", run = null)
        controlsTest(initial = listOf(input("input", 1), input(manual, 2, null), queuedAuto)) { f ->
            assertEquals(setOf(manual, automation), f.history.state.transcript?.pendingInputIds)
            f.controls.skip(CHAT_PERSONAL, active)
            f.controls.skip(CHAT_PERSONAL, manual)
            assertTrue(f.controls.state.pending.isEmpty())
            assertTrue(f.remote.posts.isEmpty())
            f.controls.skip(CHAT_PERSONAL, automation)
            f.controls.awaitSingleAccepted()
            assertEquals(automation, f.remote.posts.single().str("revokesEventId"))
            assertTrue(f.remote.posts.none { "interruptsRunId" in it })
            f.remote.set(
                input("input", 1),
                input(manual, 2, null),
                queuedAuto,
                controlEvent(
                    "consumed",
                    4,
                    "input.automation",
                    run = secondRun,
                    revoke = automation,
                ),
            )
            f.controls.check(CHAT_PERSONAL)
            f.controls.awaitSettled()
            assertEquals(1, f.remote.posts.size)
        }
    }

    @Test
    fun recoveredHistoryCanVerifyBothUncertainSkipsWithoutResending() {
        val earlier = eventId("earlier-automation")
        controlsTest(
            initial =
                listOf(
                    input(earlier, 1, run = null, type = "input.automation"),
                    input(automation, 2, run = null, type = "input.automation"),
                ),
        ) { f ->
            val submitted =
                f.accept(count = 2) {
                    skip(CHAT_PERSONAL, earlier)
                    skip(CHAT_PERSONAL, automation)
                }
            assertTrue(submitted.visibleQueueIds(f.history.state, CHAT_PERSONAL).isEmpty())
            f.remote.failRows.set(true)
            f.controls.check(CHAT_PERSONAL)
            f.controls.uiState.first { it.phases.values.all { phase -> phase == Phase.Unknown } }
            f.remote.failRows.set(false)
            f.refresh()
            f.controls.checkUnknown(CHAT_PERSONAL)
            val checked =
                f.controls.uiState.first {
                    it.phases.values.all { phase -> phase == Phase.Retryable }
                }
            assertEquals(submitted.pending, checked.actionFailures.map { it.value })
            assertEquals(
                setOf(earlier, automation),
                checked.visibleQueueIds(f.history.state, CHAT_PERSONAL),
            )
            assertEquals(2, f.remote.posts.size)
        }
    }

    @Test
    fun aStopSettledByReadbackCannotBeSubmittedAgainAgainstHeldHistory() = controlsTest { f ->
        val intent = f.acceptStop()
        f.withHeldEventRows { entered, release ->
            f.history.refresh()
            entered.await()
            f.remote.set(input("input", 1), controlEvent(intent.id, 2, "control.interrupt"))
            f.controls.check(CHAT_PERSONAL)
            val settled = f.controls.awaitSettled()
            assertEquals(setOf(HISTORY_RUN), settled.settledRuns[CHAT_PERSONAL])
            assertEquals(HISTORY_RUN, f.history.state.transcript?.activeRunId)
            f.controls.stopRuns()
            runCurrent()
            assertEquals(1, f.remote.posts.size)
            release.countDown()
        }
        f.history.uiState.first { HISTORY_RUN in it.transcript?.terminatedRunIds.orEmpty() }
        f.controls.uiState.first { it.settledRuns[CHAT_PERSONAL].isNullOrEmpty() }
    }

    @Test
    fun aQueuedReplacementRemainsPendingWithoutSubmittingARevoke() {
        val original = eventId("queued-original")
        val queued = eventId("queued-replacement")
        controlsTest(
            initial =
                listOf(
                    input("input", 1),
                    controlEvent("completed", 2, "run.completed"),
                    input(original, 3, run = null, type = "input.automation"),
                    historyEventWire(
                        id = queued,
                        seq = 4,
                        type = "input.automation",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Check the checklist"}]}}""",
                        run = null,
                        revoke = original,
                    ),
                ),
        ) { f ->
            assertEquals(setOf(queued), f.history.state.transcript?.pendingInputIds)
            assertEquals(
                setOf(queued),
                f.controls.state.visibleQueueIds(f.history.state, CHAT_PERSONAL),
            )
            f.controls.skip(CHAT_PERSONAL, queued)
            assertTrue(f.controls.state.pending.isEmpty())
            assertTrue(f.remote.posts.isEmpty())
        }
    }

    @Test
    fun missingHistoryDuringStopCheckClearsTranscriptAndStoredPosition() = controlsTest { f ->
        val intent = f.acceptStop()
        f.history.rememberReadingAnchor(CHAT_PERSONAL, ConversationAnchor(eventId("input"), 18f))
        runCurrent()
        f.api.historyRows = { errorResponse("NOT_FOUND", "Chat missing", 404) }
        f.controls.checkAndAwait(intent.id, Phase.Unknown)
        runCurrent()
        assertEquals(HistoryPhase.Missing, f.history.state.phase)
        assertNull(f.history.state.transcript)
        assertNull(f.history.restoreReadingAnchor(CHAT_PERSONAL))
        assertEquals(1, f.remote.posts.size)
        f.cache.open(f.api.identity, f.authorized::get).use { reopened ->
            assertNull(reopened.loadHistory(CHAT_PERSONAL))
            assertNull(reopened.loadReadingAnchor(CHAT_PERSONAL))
        }
    }

    @Test
    fun olderStopCheckDenialCannotEraseReconfirmedHistory() = controlsTest { f ->
        val intent = f.acceptStop()
        val anchor = ConversationAnchor(eventId("input"), 18f)
        f.history.rememberReadingAnchor(CHAT_PERSONAL, anchor)
        val rows = f.api.historyRows
        withGate(
            install = { entered, release ->
                f.api.historyRows = { request ->
                    if (entered.complete(Unit)) {
                        release.await()
                        errorResponse("FORBIDDEN", "Access denied", 403)
                    } else rows(request)
                }
            },
        ) { entered, _ ->
            f.controls.check(CHAT_PERSONAL)
            entered.await()
            f.refresh()
        }
        f.controls.awaitPhase(intent.id, Phase.Unknown)
        assertEquals(HistoryPhase.Ready, f.history.state.phase)
        assertEquals(anchor, f.history.restoreReadingAnchor(CHAT_PERSONAL))
        assertEquals(1, f.remote.posts.size)
    }

    @Test
    fun controlReadFailureIsIndependentOfOrdinaryHistoryAndDoesNotPermitRetry() =
        controlsTest { f ->
            f.controls.stopRuns()
            val intent = f.controls.awaitSingleAccepted()
            f.refresh()
            f.remote.failRows.set(true)
            f.controls.check(CHAT_PERSONAL)
            assertEquals(Phase.Checking, f.controls.state.phases[intent.id])
            f.controls.awaitPhase(intent.id, Phase.Unknown)
            f.remote.failRows.set(false)
            f.controls.retry(intent.id)
            f.refresh()
            assertEquals(HistoryPhase.Ready, f.history.state.phase)
            assertEquals(1, f.remote.posts.size)
        }

    @Test
    fun outcomeReadFailureDoesNotCancelAnIndependentPendingMetadataQuery() = runTest {
        for (retry in listOf(false, true)) withControls { f ->
            val label = "retry=$retry"
            val intent = f.acceptStop()
            f.api.historyDetail = { detailResponse(CHAT_DATE) }
            if (retry) {
                val before = f.history.state.confirmation!!.revision
                f.controls.checkAndAwait(intent.id, Phase.Retryable)
                f.history.uiState.first {
                    it.phase == HistoryPhase.Ready && it.confirmation!!.revision > before
                }
                runCurrent()
                f.history.refreshDetail {
                    it.detailPhase == ChatReadPhase.Ready && it.detail?.lastReadAt == CHAT_DATE
                }
            }
            val first = AtomicBoolean(true)
            withGate(
                install = { entered, release ->
                    f.api.historyDetail = {
                        if (first.getAndSet(false)) {
                            entered.complete(Unit)
                            release.await()
                        }
                        detailResponse(CHAT_DATE)
                    }
                },
                onFinally = { f.remote.failRows.set(false) },
            ) { entered, release ->
                f.history.invalidateDetail(CHAT_PERSONAL)
                entered.await()
                f.remote.failRows.set(true)
                val failed =
                    if (retry) f.controls.retryAndAwait(intent.id, Phase.Unknown)
                    else f.controls.checkAndAwait(intent.id, Phase.Unknown)
                assertEquals(label, ChatReadPhase.Loading, f.history.state.detailPhase)
                assertEquals(label, Phase.Unknown, failed.phases[intent.id])
                release.countDown()
                val recovered = f.history.uiState.first { it.detailPhase == ChatReadPhase.Ready }
                assertEquals(label, CHAT_DATE, recovered.detail?.lastReadAt)
                assertEquals(label, Phase.Unknown, f.controls.state.phases[intent.id])
                assertEquals(label, listOf(intent), f.controls.state.pending)
                assertEquals(label, 1, f.remote.posts.size)
            }
        }
    }

    @Test
    fun metadataFailureFinishesWhileOutcomeReadIsPendingAndDoesNotPreventReconciliation() =
        controlsTest { f ->
            val intent = f.acceptStop()
            f.withHeldEventRows { entered, release ->
                f.controls.check(CHAT_PERSONAL)
                entered.await()
                f.api.historyDetail = { errorResponse("UNAVAILABLE", "Metadata unavailable", 503) }
                f.history.refreshDetail { it.detailPhase == ChatReadPhase.Failed }
                val failed = f.controls.state
                assertEquals(Phase.Checking, failed.phases[intent.id])
                assertEquals(listOf(intent), failed.pending)
                f.api.historyDetail = { detailResponse(null) }
                release.countDown()
                f.controls.awaitPhase(intent.id, Phase.Retryable)
                f.history.refreshDetail()
                assertEquals(1, f.remote.posts.size)
            }
        }

    @Test
    fun newerRecoveryReadSurvivesAnOlderOutcomeReadFailure() = controlsTest { f ->
        f.api.historyDetail = { detailResponse(CHAT_DATE) }
        val intent = f.acceptStop()
        // The stop also refreshes detail. Finish that read before starting the overlap.
        f.history.uiState.first {
            it.detailPhase == ChatReadPhase.Ready && it.detail?.lastReadAt == CHAT_DATE
        }
        f.api.historyDetail = { detailResponse(null) }
        f.withHeldEventRows { entered, release ->
            f.controls.check(CHAT_PERSONAL)
            entered.await()
            f.history.refreshDetail {
                it.detailPhase == ChatReadPhase.Ready && it.detail?.lastReadAt == null
            }
            f.remote.failRows.set(true)
            release.countDown()
            val failed = f.controls.awaitPhase(intent.id, Phase.Unknown)
            assertEquals(ChatReadPhase.Ready, f.history.state.detailPhase)
            assertNull(f.history.state.detail?.lastReadAt)
            assertEquals(Phase.Unknown, failed.phases[intent.id])
            assertEquals(listOf(intent), failed.pending)
            assertEquals(1, f.remote.posts.size)
        }
    }

    @Test
    fun heldControlReadDoesNotBlockOrdinaryHistory() = controlsTest { f ->
        val intent = f.acceptStop()
        f.withHeldEventRows { entered, _ ->
            f.controls.check(CHAT_PERSONAL)
            entered.await()
            f.refresh()
            assertEquals(HistoryPhase.Ready, f.history.state.phase)
            assertEquals(Phase.Checking, f.controls.state.phases[intent.id])
            assertEquals(
                "Keep all input",
                f.history.state.transcript!!.messages.single().blocks.single().text,
            )
            assertEquals(1, f.remote.posts.size)
        }
        f.controls.awaitPhase(intent.id, Phase.Retryable)
    }

    @Test
    fun olderOutcomeReadCannotReplaceANewerCommandsSendingState() = runTest {
        for (readFails in listOf(false, true)) {
            val label = "readFails=$readFails"
            withControls(initial = twoRuns) { f ->
                val original = f.acceptStop()
                f.withHeldEventRows(onFinally = { f.remote.failRows.set(false) }) {
                    readEntered,
                    releaseRead ->
                    f.withHeldWrite { postEntered, releasePost ->
                        f.controls.check(CHAT_PERSONAL)
                        readEntered.await()
                        f.controls.stopRuns(secondRun)
                        postEntered.await()
                        val newer = f.controls.state.pending.single { it.targetId == secondRun }
                        assertEquals(label, Phase.Sending, f.controls.state.phases[newer.id])
                        f.remote.failRows.set(readFails)
                        releaseRead.countDown()
                        val checked =
                            f.controls.awaitPhase(
                                original.id,
                                if (readFails) Phase.Unknown else Phase.Retryable,
                            )
                        assertEquals(label, Phase.Sending, checked.phases[newer.id])
                        assertEquals(label, 2, f.remote.posts.size)
                        f.remote.failRows.set(false)
                        releasePost.countDown()
                        f.controls.awaitPhase(newer.id, Phase.Accepted)
                    }
                }
            }
        }
    }

    @Test
    fun unauthorizedReadRetiresItsOwnerBeforePublishingAnyFailureState() =
        controlsTest(retireOnFailure = true) { f ->
            f.acceptStop()
            f.api.historyRows = { errorResponse("UNAUTHENTICATED", "Session expired", 401) }
            f.controls.check(CHAT_PERSONAL)
            val before = f.controls.state
            f.retired.await()
            runCurrent()
            assertEquals(before.withAllUnknown(), f.controls.state)
            assertEquals(1, f.remote.posts.size)
        }

    @Test
    fun retiredAuthorizationCannotPublishALateAcceptanceOrIssueAnotherControl() =
        controlsTest { f ->
            f.withHeldWrite { entered, release ->
                f.controls.stopRuns()
                entered.await()
                val before = f.controls.state
                f.authorized.set(false)
                f.owners.clear()
                release.countDown()
                runCurrent()
                f.controls.stopRuns()
                assertEquals(before.withAllUnknown(), f.controls.state)
                assertEquals(1, f.remote.posts.size)
            }
        }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class RunControlsPeerModelTest : RunControlsModelTestFixture() {
    @Test
    fun pendingControlsAreSharedUntilTheWorkspaceOwnerEnds() =
        controlsTest(initial = twoRuns) { f ->
            val first = f.acceptStop()
            withPeer(f) { peer ->
                assertEquals(listOf(first), peer.controls.state.pending)
                peer.controls.stopRuns(secondRun)
                val both = peer.controls.awaitAllAccepted(2)
                assertEquals(both.pending, f.controls.state.pending)
                f.owners.clear()
                assertEquals(both.pending, peer.controls.state.pending)
            }

            f.remote.set(
                input("first", 1),
                input("second", 2, secondRun),
                controlEvent(first.id, 3, "control.interrupt"),
            )
            withPeer(f) { fresh ->
                assertTrue(fresh.controls.state.pending.isEmpty())
                assertEquals(listOf(secondRun), fresh.history.state.transcript?.liveRunIds)
                assertEquals(2, f.remote.posts.size)
            }
        }

    @Test
    fun peerDeduplicatesHeldTargetAndCanRetryItsOriginalCommandAfterInitiatorRetires() =
        controlsTest(initial = twoRuns) { f ->
            withPeer(f) { peer ->
                f.withHeldWrite(predicate = { it.interruptsRun() == HISTORY_RUN }) {
                    entered,
                    release ->
                    f.controls.stopRuns()
                    entered.await()
                    val a = f.controls.state.pending.single()
                    peer.controls.stopRuns(HISTORY_RUN, secondRun)
                    peer.controls.uiState.first { state ->
                        state.pending.size == 2 &&
                            state.pending
                                .filter { it.targetId == secondRun }
                                .all { state.phases[it.id] == Phase.Accepted }
                    }
                    assertEquals(2, f.remote.posts.size)
                    assertEquals(1, f.remote.posts.count { it.interruptsRun() == HISTORY_RUN })
                    f.owners.clear()
                    peer.controls.awaitPhase(a.id, Phase.Unknown)
                    peer.controls.checkAndAwait(a.id, Phase.Retryable)
                    peer.controls.retry(a.id)
                    peer.controls.retryAndAwait(a.id, Phase.Accepted)
                    assertEquals(3, f.remote.posts.size)
                    val repeated = f.remote.posts.filter { it.interruptsRun() == HISTORY_RUN }
                    assertEquals(2, repeated.size)
                    assertEquals(repeated.first(), repeated.last())
                    assertEquals(a.id, repeated.last().str("clientEventId"))
                    release.countDown()
                    runCurrent()
                    assertEquals(Phase.Accepted, peer.controls.state.phases[a.id])
                }
            }
        }

    @Test
    fun oneControllersCanonicalSettlementPreservesThePeersUnresolvedIntent() =
        controlsTest(initial = twoRuns) { f ->
            withPeer(f) { peer ->
                f.controls.stopRuns()
                val a = f.controls.awaitSingleAccepted()
                peer.controls.stopRuns(secondRun)
                val b =
                    peer.controls.awaitAllAccepted(2).pending.single { it.targetId == secondRun }
                f.remote.set(
                    input("first", 1),
                    input("second", 2, secondRun),
                    controlEvent("first-settled", 3, "run.completed"),
                )
                peer.controls.check(CHAT_PERSONAL)
                val settled = peer.controls.uiState.first { it.pending == listOf(b) }
                assertFalse(a.id in settled.phases)
                assertEquals(
                    listOf(b),
                    f.controls.uiState.first { it.pending == listOf(b) }.pending,
                )
                assertEquals(2, f.remote.posts.size)
            }
        }

    @Test
    fun retiringAnOutcomeReaderReleasesThePeerWithoutLosingEitherCommand() =
        controlsTest(initial = twoRuns) { f ->
            val original = f.acceptStop()
            withPeer(f) { peer ->
                val held = AtomicReference<RecordedRequest>()
                val rows = f.api.historyRows
                f.api.historyRows = { request ->
                    if (request === held.get()) errorResponse("UNAVAILABLE", "Old read failed", 503)
                    else rows(request)
                }
                f.withHeldEventRows(onHold = held::set) { entered, release ->
                    f.controls.check(CHAT_PERSONAL)
                    entered.await()
                    peer.controls.stopRuns(secondRun)
                    val newer =
                        peer.controls.uiState
                            .first { state ->
                                state.pending.any {
                                    it.targetId == secondRun &&
                                        state.phases[it.id] == Phase.Accepted
                                }
                            }
                            .pending
                            .single { it.targetId == secondRun }
                    f.owners.clear()
                    assertEquals(Phase.Unknown, peer.controls.state.phases[original.id])
                    assertEquals(Phase.Accepted, peer.controls.state.phases[newer.id])
                    peer.controls.checkAndAwait(original.id, Phase.Retryable)
                    release.countDown()
                    runCurrent()
                    assertEquals(Phase.Retryable, peer.controls.state.phases[original.id])
                    assertEquals(setOf(original, newer), peer.controls.state.pending.toSet())
                    assertEquals(2, f.remote.posts.size)
                    peer.controls.retryAndAwait(original.id, Phase.Accepted)
                    assertEquals(3, f.remote.posts.size)
                    assertEquals(original.id, f.remote.posts.last().str("clientEventId"))
                }
            }
        }

    @Test
    fun sharedCommandsKeepEachControllersSelectedThreadMetadataIndependent() = controlsTest { f ->
        withPeer(f) { peer ->
            f.api.historyDetail = { errorResponse("UNAVAILABLE", "Metadata unavailable", 503) }
            f.history.refreshDetail { it.detailPhase == ChatReadPhase.Failed }
            f.api.historyDetail = { detailResponse(CHAT_DATE) }
            peer.history.open(thread(CHAT_IN_PROJECT))
            val metadata =
                peer.history.uiState.first {
                    it.thread?.id == CHAT_IN_PROJECT &&
                        it.phase == HistoryPhase.Ready &&
                        it.detailPhase == ChatReadPhase.Ready
                }
            assertEquals(CHAT_DATE, metadata.detail?.lastReadAt)
            val requested = CompletableDeferred<Unit>()
            f.api.historyDetail = {
                requested.complete(Unit)
                detailResponse(CHAT_DATE)
            }
            peer.controls.check(CHAT_IN_PROJECT)
            runCurrent()
            assertEquals(ChatReadPhase.Ready, peer.history.state.detailPhase)
            assertFalse(requested.isCompleted)
            peer.history.invalidateDetail(CHAT_IN_PROJECT)
            requested.await()
            peer.history.uiState.first { it.detailPhase == ChatReadPhase.Ready }
            f.history.invalidateDetail(CHAT_IN_PROJECT)
            assertEquals(CHAT_PERSONAL, f.history.state.thread?.id)
            assertEquals(ChatReadPhase.Failed, f.history.state.detailPhase)
            assertEquals(CHAT_IN_PROJECT, peer.history.state.thread?.id)
            assertTrue(f.remote.posts.isEmpty())
            f.api.historyDetail = { detailResponse(null) }
            assertNull(f.history.refreshDetail().detail?.lastReadAt)
            assertEquals(CHAT_DATE, peer.history.state.detail?.lastReadAt)
        }
    }

    @Test
    fun completedScopeCancellationBeforeOnClearedLeavesPeerCommandsRecoverable() = runTest {
        for (checking in listOf(false, true)) {
            val label = "checking=$checking"
            withControls(initial = twoRuns) { f ->
                if (checking) f.acceptStop()
                withPeer(f) { peer ->
                    val runBody: suspend (CompletableDeferred<Unit>, CountDownLatch) -> Unit =
                        { entered, release ->
                            if (checking) f.controls.check(CHAT_PERSONAL) else f.controls.stopRuns()
                            entered.await()
                            val intent = peer.controls.state.pending.single()
                            checkNotNull(f.controls.viewModelScope.coroutineContext[Job])
                                .cancelAndJoin()
                            assertEquals(
                                label,
                                Phase.Unknown,
                                peer.controls.state.phases[intent.id],
                            )
                            f.controls.stopRuns(secondRun)
                            runCurrent()
                            assertEquals(label, listOf(intent), peer.controls.state.pending)
                            f.owners.clear()
                            release.countDown()
                            peer.controls.checkAndAwait(intent.id, Phase.Retryable)
                            peer.controls.retryAndAwait(intent.id, Phase.Accepted)
                            assertEquals(
                                label,
                                intent.id,
                                f.remote.posts.last().str("clientEventId"),
                            )
                            assertEquals(label, 2, f.remote.posts.size)
                        }
                    if (checking) f.withHeldEventRows(block = runBody)
                    else f.withHeldWrite(block = runBody)
                }
            }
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

private suspend fun RunControlsModel.awaitSettled() = uiState.first { it.pending.isEmpty() }

private suspend fun RunControlsModel.checkAndAwait(id: String, phase: Phase) =
    check(CHAT_PERSONAL).let { uiState.first { it.phases[id] == phase } }

private suspend fun RunControlsModel.retryAndAwait(id: String, phase: Phase) =
    retry(id).let { uiState.first { it.phases[id] == phase } }

private suspend fun ConversationHistoryModel.refreshDetail(
    predicate: (ConversationUiState) -> Boolean = { it.detailPhase == ChatReadPhase.Ready },
) = invalidateDetail(CHAT_PERSONAL).let { uiState.first(predicate) }

private fun RunControlsState.withAllUnknown() = copy(phases = phases.mapValues { Phase.Unknown })

private fun JsonObject.interruptsRun() = this["interruptsRunId"]?.jsonPrimitive?.content
