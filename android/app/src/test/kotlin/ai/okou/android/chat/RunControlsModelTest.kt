package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.HISTORY_RUN
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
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
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

        fun set(vararg values: String) {
            rows.set(values.map(HistoryEvent::decode))
        }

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

    private fun createControls(
        owners: ViewModelStore,
        api: ChatListApiFixture,
        registry: RunControlOwners,
        history: ConversationHistoryModel,
        authorized: () -> Boolean,
        onAuthFailure: (Exception) -> Unit,
        dispatcher: CoroutineDispatcher,
    ) =
        ViewModelProvider(
            owners,
            viewModelFactory {
                initializer {
                    RunControlsModel(
                        api.service,
                        registry,
                        api.identity,
                        history,
                        authorized,
                        onAuthFailure,
                        dispatcher,
                    )
                }
            },
        )[RunControlsModel::class.java]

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
        val owners = ViewModelStore()
        val auth = AtomicBoolean(true)
        val retired = CompletableDeferred<Unit>()
        try {
            ChatListApiFixture().use { api ->
                val remote = Remote(api).apply { set(*initial.toTypedArray()) }
                val lease = cache.open(api.identity, auth::get)
                val history =
                    ConversationHistoryModel(
                        api.service,
                        lease,
                        backgroundScope,
                        auth::get,
                        { throw it },
                        {},
                        dispatcher,
                    )
                try {
                    val controls =
                        createControls(
                            owners,
                            api,
                            registry,
                            history,
                            auth::get,
                            {
                                if (!retireOnFailure) throw it
                                auth.set(false)
                                owners.clear()
                                retired.complete(Unit)
                            },
                            dispatcher,
                        )
                    history.open(thread())
                    controls.showActionFeedbackFor(CHAT_PERSONAL)
                    history.uiState.first {
                        it.phase == HistoryPhase.Ready && it.detailPhase == ChatReadPhase.Ready
                    }
                    runCurrent()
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
                } finally {
                    owners.clear()
                    history.close()
                    lease.close()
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
    ) {
        val lease = fixture.cache.open(fixture.api.identity) { true }
        val history =
            ConversationHistoryModel(
                fixture.api.service,
                lease,
                backgroundScope,
                { true },
                { throw it },
                {},
                fixture.dispatcher,
            )
        val owners = ViewModelStore()
        try {
            val controls =
                createControls(
                    owners,
                    fixture.api,
                    fixture.registry,
                    history,
                    { true },
                    { throw it },
                    fixture.dispatcher,
                )
            history.open(thread())
            history.uiState.first {
                it.phase == HistoryPhase.Ready && it.detailPhase == ChatReadPhase.Ready
            }
            runCurrent()
            block(Peer(controls, history, owners))
        } finally {
            owners.clear()
            history.close()
            lease.close()
        }
    }

    protected suspend fun Fixture.refresh() {
        val old = history.uiState.value.confirmation?.revision ?: 0
        history.invalidate(CHAT_PERSONAL)
        history.uiState.first {
            it.phase == HistoryPhase.Ready && (it.confirmation?.revision ?: 0) > old
        }
    }

    protected suspend fun RunControlsModel.awaitPhase(id: String, phase: RunControlPhase) =
        uiState.first {
            it.phases[id] == phase
        }

    protected suspend fun RunControlsModel.awaitSingleAccepted(): RunControlIntent =
        uiState
            .first { it.phases.values.singleOrNull() == RunControlPhase.Accepted }
            .pending
            .single()

    protected suspend fun Fixture.accept(
        count: Int = 1,
        submit: RunControlsModel.() -> Unit,
    ): RunControlsState {
        val revision = checkNotNull(history.uiState.value.confirmation).revision
        controls.submit()
        val accepted =
            controls.uiState.first {
                it.pending.size == count &&
                    it.phases.values.all { phase -> phase == RunControlPhase.Accepted }
            }
        history.uiState.first { (it.confirmation?.revision ?: 0) > revision }
        return accepted
    }

    protected suspend fun Fixture.acceptStop(): RunControlIntent = accept {
        stop(CHAT_PERSONAL, listOf(HISTORY_RUN))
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
            val runs = f.history.uiState.value.controlRunIds(f.history.output.state.value)
            f.controls.stop(CHAT_PERSONAL, runs)
            f.controls.stop(CHAT_PERSONAL, runs)
            f.controls.uiState.first {
                it.pending.size == 2 && it.phases.values.all { p -> p == RunControlPhase.Accepted }
            }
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
            assertEquals(HistoryExecution.Running, f.history.uiState.value.transcript?.execution)
        }

    @Test
    fun transientStopFailureRetriesTwiceWithTheSameRequestAndOffersOneFailureNotice() =
        controlsTest { f ->
            f.remote.write = { errorResponse("UNAVAILABLE", "Unknown after write", 503) }
            f.controls.stop(CHAT_PERSONAL, listOf(HISTORY_RUN))
            val failed = f.controls.uiState.first { it.actionFailures.isNotEmpty() }
            val receipt = failed.actionFailures.single()
            val intent = receipt.value
            assertEquals(RunControlPhase.Retryable, failed.phases[intent.id])
            assertEquals(3, f.remote.posts.size)
            assertEquals(1, f.remote.posts.distinct().size)
            assertTrue(f.controls.consumeActionFailure(receipt))
            assertFalse(f.controls.consumeActionFailure(receipt))
            f.remote.write = { acceptedResponse() }
            f.controls.retry(intent.id)
            f.controls.retry(intent.id)
            f.controls.awaitPhase(intent.id, RunControlPhase.Accepted)
            assertEquals(4, f.remote.posts.size)
            assertEquals(f.remote.posts.first(), f.remote.posts.last())
        }

    @Test
    fun anotherActorsInterruptSettlesTheTargetWithoutReplayingOurUnknownRequest() =
        controlsTest { f ->
            f.controls.stop(CHAT_PERSONAL, listOf(HISTORY_RUN))
            f.controls.awaitSingleAccepted()
            f.remote.set(input("input", 1), controlEvent("other-actor", 2, "control.interrupt"))
            f.controls.check(CHAT_PERSONAL)
            val done = f.controls.uiState.first { it.pending.isEmpty() }
            assertTrue(done.actionFailures.isEmpty())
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
        f.controls.stop(CHAT_PERSONAL, listOf(HISTORY_RUN))
        assertTrue(f.remote.posts.isEmpty())
        f.history.open(thread(CHAT_IN_PROJECT))
        f.controls.stop(CHAT_PERSONAL, listOf(secondRun))
        assertTrue(f.remote.posts.isEmpty())
    }

    @Test
    fun retryOfAnOldRunThatEndedCannotStopTheReplacementRun() = controlsTest { f ->
        f.controls.stop(CHAT_PERSONAL, listOf(HISTORY_RUN))
        val intent = f.controls.awaitSingleAccepted()
        f.refresh()
        f.controls.check(CHAT_PERSONAL)
        f.controls.awaitPhase(intent.id, RunControlPhase.Retryable)
        f.remote.set(
            input("input", 1),
            controlEvent("end", 2, "run.completed"),
            input("replacement", 3, secondRun),
        )
        f.controls.retry(intent.id)
        f.controls.uiState.first { it.pending.isEmpty() }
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
            assertEquals(
                setOf(manual, automation),
                f.history.uiState.value.transcript?.pendingInputIds,
            )
            f.controls.skip(CHAT_PERSONAL, active)
            f.controls.skip(CHAT_PERSONAL, manual)
            assertTrue(f.controls.uiState.value.pending.isEmpty())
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
            f.controls.uiState.first { it.pending.isEmpty() }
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
            assertTrue(submitted.visibleQueueIds(f.history.uiState.value, CHAT_PERSONAL).isEmpty())
            f.remote.failRows.set(true)
            f.controls.check(CHAT_PERSONAL)
            f.controls.uiState.first {
                it.phases.values.all { phase -> phase == RunControlPhase.Unknown }
            }
            f.remote.failRows.set(false)
            f.refresh()
            f.controls.checkUnknown(CHAT_PERSONAL)
            val checked =
                f.controls.uiState.first {
                    it.phases.values.all { phase -> phase == RunControlPhase.Retryable }
                }
            assertEquals(submitted.pending, checked.actionFailures.map { it.value })
            assertEquals(
                setOf(earlier, automation),
                checked.visibleQueueIds(f.history.uiState.value, CHAT_PERSONAL),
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
            val settled = f.controls.uiState.first { it.pending.isEmpty() }
            assertEquals(setOf(HISTORY_RUN), settled.settledRuns[CHAT_PERSONAL])
            assertEquals(HISTORY_RUN, f.history.uiState.value.transcript?.activeRunId)
            f.controls.stop(CHAT_PERSONAL, listOf(HISTORY_RUN))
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
            assertEquals(setOf(queued), f.history.uiState.value.transcript?.pendingInputIds)
            assertEquals(
                setOf(queued),
                f.controls.uiState.value.visibleQueueIds(f.history.uiState.value, CHAT_PERSONAL),
            )
            f.controls.skip(CHAT_PERSONAL, queued)
            assertTrue(f.controls.uiState.value.pending.isEmpty())
            assertTrue(f.remote.posts.isEmpty())
        }
    }

    @Test
    fun missingHistoryDuringStopCheckClearsTranscriptAndStoredPosition() = controlsTest { f ->
        val intent = f.acceptStop()
        val anchor = ConversationAnchor(eventId("input"), 18f)
        f.history.rememberReadingAnchor(CHAT_PERSONAL, anchor)
        runCurrent()
        f.api.historyRows = { errorResponse("NOT_FOUND", "Chat missing", 404) }
        f.controls.check(CHAT_PERSONAL)
        f.controls.awaitPhase(intent.id, RunControlPhase.Unknown)
        runCurrent()
        assertEquals(HistoryPhase.Missing, f.history.uiState.value.phase)
        assertNull(f.history.uiState.value.transcript)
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
        f.controls.awaitPhase(intent.id, RunControlPhase.Unknown)
        assertEquals(HistoryPhase.Ready, f.history.uiState.value.phase)
        assertEquals(anchor, f.history.restoreReadingAnchor(CHAT_PERSONAL))
        assertEquals(1, f.remote.posts.size)
    }

    @Test
    fun controlReadFailureIsIndependentOfOrdinaryHistoryAndDoesNotPermitRetry() =
        controlsTest { f ->
            f.controls.stop(CHAT_PERSONAL, listOf(HISTORY_RUN))
            val intent = f.controls.awaitSingleAccepted()
            f.refresh()
            f.remote.failRows.set(true)
            f.controls.check(CHAT_PERSONAL)
            assertEquals(RunControlPhase.Checking, f.controls.uiState.value.phases[intent.id])
            f.controls.awaitPhase(intent.id, RunControlPhase.Unknown)
            f.remote.failRows.set(false)
            f.controls.retry(intent.id)
            f.refresh()
            assertEquals(HistoryPhase.Ready, f.history.uiState.value.phase)
            assertEquals(1, f.remote.posts.size)
        }

    @Test
    fun outcomeReadFailureDoesNotCancelAnIndependentPendingMetadataQuery() = runTest {
        for (retry in listOf(false, true)) withControls { f ->
            val intent = f.acceptStop()
            f.api.historyDetail = { detailResponse(CHAT_DATE) }
            if (retry) {
                val before = f.history.uiState.value.confirmation!!.revision
                f.controls.check(CHAT_PERSONAL)
                f.controls.awaitPhase(intent.id, RunControlPhase.Retryable)
                f.history.uiState.first {
                    it.phase == HistoryPhase.Ready && it.confirmation!!.revision > before
                }
                runCurrent()
                f.history.invalidateDetail(CHAT_PERSONAL)
                f.history.uiState.first {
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
                if (retry) f.controls.retry(intent.id) else f.controls.check(CHAT_PERSONAL)
                val failed = f.controls.awaitPhase(intent.id, RunControlPhase.Unknown)
                assertEquals(ChatReadPhase.Loading, f.history.uiState.value.detailPhase)
                assertEquals(RunControlPhase.Unknown, failed.phases[intent.id])
                release.countDown()
                val recovered = f.history.uiState.first { it.detailPhase == ChatReadPhase.Ready }
                assertEquals(CHAT_DATE, recovered.detail?.lastReadAt)
                assertEquals(RunControlPhase.Unknown, f.controls.uiState.value.phases[intent.id])
                assertEquals(listOf(intent), f.controls.uiState.value.pending)
                assertEquals(1, f.remote.posts.size)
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
                f.history.invalidateDetail(CHAT_PERSONAL)
                f.history.uiState.first { it.detailPhase == ChatReadPhase.Failed }
                val failed = f.controls.uiState.value
                assertEquals(RunControlPhase.Checking, failed.phases[intent.id])
                assertEquals(listOf(intent), failed.pending)
                f.api.historyDetail = { detailResponse(null) }
                release.countDown()
                f.controls.awaitPhase(intent.id, RunControlPhase.Retryable)
                f.history.invalidateDetail(CHAT_PERSONAL)
                f.history.uiState.first { it.detailPhase == ChatReadPhase.Ready }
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
            f.history.invalidateDetail(CHAT_PERSONAL)
            f.history.uiState.first {
                it.detailPhase == ChatReadPhase.Ready && it.detail?.lastReadAt == null
            }
            f.remote.failRows.set(true)
            release.countDown()
            val failed = f.controls.awaitPhase(intent.id, RunControlPhase.Unknown)
            assertEquals(ChatReadPhase.Ready, f.history.uiState.value.detailPhase)
            assertNull(f.history.uiState.value.detail?.lastReadAt)
            assertEquals(RunControlPhase.Unknown, failed.phases[intent.id])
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
            assertEquals(HistoryPhase.Ready, f.history.uiState.value.phase)
            assertEquals(RunControlPhase.Checking, f.controls.uiState.value.phases[intent.id])
            assertEquals(
                "Keep all input",
                f.history.uiState.value.transcript!!.messages.single().blocks.single().text,
            )
            assertEquals(1, f.remote.posts.size)
        }
        f.controls.awaitPhase(intent.id, RunControlPhase.Retryable)
    }

    @Test
    fun olderOutcomeReadCannotReplaceANewerCommandsSendingState() = runTest {
        for (readFails in listOf(false, true)) {
            withControls(initial = twoRuns) { f ->
                val original = f.acceptStop()
                f.withHeldEventRows(onFinally = { f.remote.failRows.set(false) }) {
                    readEntered,
                    releaseRead ->
                    f.withHeldWrite { postEntered, releasePost ->
                        f.controls.check(CHAT_PERSONAL)
                        readEntered.await()
                        f.controls.stop(CHAT_PERSONAL, listOf(secondRun))
                        postEntered.await()
                        val newer =
                            f.controls.uiState.value.pending.single { it.targetId == secondRun }
                        assertEquals(
                            RunControlPhase.Sending,
                            f.controls.uiState.value.phases[newer.id],
                        )
                        f.remote.failRows.set(readFails)
                        releaseRead.countDown()
                        val expectedPhase =
                            if (readFails) RunControlPhase.Unknown else RunControlPhase.Retryable
                        val checked = f.controls.awaitPhase(original.id, expectedPhase)
                        assertEquals(RunControlPhase.Sending, checked.phases[newer.id])
                        assertEquals(2, f.remote.posts.size)
                        f.remote.failRows.set(false)
                        releasePost.countDown()
                        f.controls.awaitPhase(newer.id, RunControlPhase.Accepted)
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
            val before = f.controls.uiState.value
            f.retired.await()
            runCurrent()
            assertEquals(
                before.copy(phases = before.phases.mapValues { RunControlPhase.Unknown }),
                f.controls.uiState.value,
            )
            assertEquals(1, f.remote.posts.size)
        }

    @Test
    fun retiredAuthorizationCannotPublishALateAcceptanceOrIssueAnotherControl() =
        controlsTest { f ->
            f.withHeldWrite { entered, release ->
                f.controls.stop(CHAT_PERSONAL, listOf(HISTORY_RUN))
                entered.await()
                val before = f.controls.uiState.value
                f.authorized.set(false)
                f.owners.clear()
                release.countDown()
                runCurrent()
                f.controls.stop(CHAT_PERSONAL, listOf(HISTORY_RUN))
                assertEquals(
                    before.copy(phases = before.phases.mapValues { RunControlPhase.Unknown }),
                    f.controls.uiState.value,
                )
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
                assertEquals(listOf(first), peer.controls.uiState.value.pending)
                peer.controls.stop(CHAT_PERSONAL, listOf(secondRun))
                val both =
                    peer.controls.uiState.first {
                        it.pending.size == 2 &&
                            it.phases.values.all { phase -> phase == RunControlPhase.Accepted }
                    }
                assertEquals(both.pending, f.controls.uiState.value.pending)
                f.owners.clear()
                assertEquals(both.pending, peer.controls.uiState.value.pending)
            }

            f.remote.set(
                input("first", 1),
                input("second", 2, secondRun),
                controlEvent(first.id, 3, "control.interrupt"),
            )
            withPeer(f) { fresh ->
                assertTrue(fresh.controls.uiState.value.pending.isEmpty())
                assertEquals(
                    listOf(secondRun),
                    fresh.history.uiState.value.transcript?.liveRunIds,
                )
                assertEquals(2, f.remote.posts.size)
            }
        }

    @Test
    fun peerDeduplicatesHeldTargetAndCanRetryItsOriginalCommandAfterInitiatorRetires() =
        controlsTest(initial = twoRuns) { f ->
            withPeer(f) { peer ->
                f.withHeldWrite(
                    predicate = { it["interruptsRunId"]?.jsonPrimitive?.content == HISTORY_RUN },
                ) { entered, release ->
                    f.controls.stop(CHAT_PERSONAL, listOf(HISTORY_RUN))
                    entered.await()
                    val a = f.controls.uiState.value.pending.single()
                    peer.controls.stop(CHAT_PERSONAL, listOf(HISTORY_RUN, secondRun))
                    peer.controls.uiState.first { state ->
                        state.pending.size == 2 &&
                            state.pending
                                .filter { it.targetId == secondRun }
                                .all { state.phases[it.id] == RunControlPhase.Accepted }
                    }
                    assertEquals(2, f.remote.posts.size)
                    assertEquals(
                        1,
                        f.remote.posts.count {
                            it["interruptsRunId"]?.jsonPrimitive?.content == HISTORY_RUN
                        },
                    )
                    f.owners.clear()
                    peer.controls.awaitPhase(a.id, RunControlPhase.Unknown)
                    peer.controls.check(CHAT_PERSONAL)
                    peer.controls.awaitPhase(a.id, RunControlPhase.Retryable)
                    peer.controls.retry(a.id)
                    peer.controls.retry(a.id)
                    peer.controls.awaitPhase(a.id, RunControlPhase.Accepted)
                    assertEquals(3, f.remote.posts.size)
                    val repeated =
                        f.remote.posts.filter {
                            it["interruptsRunId"]?.jsonPrimitive?.content == HISTORY_RUN
                        }
                    assertEquals(2, repeated.size)
                    assertEquals(repeated.first(), repeated.last())
                    assertEquals(a.id, repeated.last().str("clientEventId"))
                    release.countDown()
                    runCurrent()
                    assertEquals(RunControlPhase.Accepted, peer.controls.uiState.value.phases[a.id])
                }
            }
        }

    @Test
    fun oneControllersCanonicalSettlementPreservesThePeersUnresolvedIntent() =
        controlsTest(initial = twoRuns) { f ->
            withPeer(f) { peer ->
                f.controls.stop(CHAT_PERSONAL, listOf(HISTORY_RUN))
                val a = f.controls.awaitSingleAccepted()
                peer.controls.stop(CHAT_PERSONAL, listOf(secondRun))
                val b =
                    peer.controls.uiState
                        .first {
                            it.pending.size == 2 &&
                                it.phases.values.all { p -> p == RunControlPhase.Accepted }
                        }
                        .pending
                        .single { it.targetId == secondRun }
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
                    peer.controls.stop(CHAT_PERSONAL, listOf(secondRun))
                    val newer =
                        peer.controls.uiState
                            .first { state ->
                                state.pending.any {
                                    it.targetId == secondRun &&
                                        state.phases[it.id] == RunControlPhase.Accepted
                                }
                            }
                            .pending
                            .single { it.targetId == secondRun }
                    f.owners.clear()
                    assertEquals(
                        RunControlPhase.Unknown,
                        peer.controls.uiState.value.phases[original.id],
                    )
                    assertEquals(
                        RunControlPhase.Accepted,
                        peer.controls.uiState.value.phases[newer.id],
                    )
                    peer.controls.check(CHAT_PERSONAL)
                    peer.controls.awaitPhase(original.id, RunControlPhase.Retryable)
                    release.countDown()
                    runCurrent()
                    assertEquals(
                        RunControlPhase.Retryable,
                        peer.controls.uiState.value.phases[original.id],
                    )
                    assertEquals(
                        setOf(original, newer),
                        peer.controls.uiState.value.pending.toSet(),
                    )
                    assertEquals(2, f.remote.posts.size)
                    peer.controls.retry(original.id)
                    peer.controls.awaitPhase(original.id, RunControlPhase.Accepted)
                    assertEquals(3, f.remote.posts.size)
                    assertEquals(original.id, f.remote.posts.last().str("clientEventId"))
                }
            }
        }

    @Test
    fun sharedCommandsKeepEachControllersSelectedThreadMetadataIndependent() = controlsTest { f ->
        withPeer(f) { peer ->
            f.api.historyDetail = { errorResponse("UNAVAILABLE", "Metadata unavailable", 503) }
            f.history.invalidateDetail(CHAT_PERSONAL)
            f.history.uiState.first { it.detailPhase == ChatReadPhase.Failed }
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
            assertEquals(ChatReadPhase.Ready, peer.history.uiState.value.detailPhase)
            assertFalse(requested.isCompleted)
            peer.history.invalidateDetail(CHAT_IN_PROJECT)
            requested.await()
            peer.history.uiState.first { it.detailPhase == ChatReadPhase.Ready }
            f.history.invalidateDetail(CHAT_IN_PROJECT)
            assertEquals(CHAT_PERSONAL, f.history.uiState.value.thread?.id)
            assertEquals(ChatReadPhase.Failed, f.history.uiState.value.detailPhase)
            assertEquals(CHAT_IN_PROJECT, peer.history.uiState.value.thread?.id)
            assertTrue(f.remote.posts.isEmpty())
            f.api.historyDetail = { detailResponse(null) }
            f.history.invalidateDetail(CHAT_PERSONAL)
            assertNull(
                f.history.uiState
                    .first { it.detailPhase == ChatReadPhase.Ready }
                    .detail
                    ?.lastReadAt,
            )
            assertEquals(CHAT_DATE, peer.history.uiState.value.detail?.lastReadAt)
        }
    }

    @Test
    fun completedScopeCancellationBeforeOnClearedLeavesPeerCommandsRecoverable() = runTest {
        for (checking in listOf(false, true)) {
            withControls(initial = twoRuns) { f ->
                if (checking) f.acceptStop()
                withPeer(f) { peer ->
                    val runBody: suspend (CompletableDeferred<Unit>, CountDownLatch) -> Unit =
                        { entered, release ->
                            if (checking) f.controls.check(CHAT_PERSONAL)
                            else f.controls.stop(CHAT_PERSONAL, listOf(HISTORY_RUN))
                            entered.await()
                            val intent = peer.controls.uiState.value.pending.single()
                            checkNotNull(f.controls.viewModelScope.coroutineContext[Job])
                                .cancelAndJoin()
                            assertEquals(
                                RunControlPhase.Unknown,
                                peer.controls.uiState.value.phases[intent.id],
                            )
                            f.controls.stop(CHAT_PERSONAL, listOf(secondRun))
                            runCurrent()
                            assertEquals(listOf(intent), peer.controls.uiState.value.pending)
                            f.owners.clear()
                            release.countDown()
                            peer.controls.check(CHAT_PERSONAL)
                            peer.controls.awaitPhase(intent.id, RunControlPhase.Retryable)
                            peer.controls.retry(intent.id)
                            peer.controls.awaitPhase(intent.id, RunControlPhase.Accepted)
                            assertEquals(intent.id, f.remote.posts.last().str("clientEventId"))
                            assertEquals(2, f.remote.posts.size)
                        }
                    if (checking) f.withHeldEventRows(block = runBody)
                    else f.withHeldWrite(block = runBody)
                }
            }
        }
    }
}
