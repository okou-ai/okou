@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.SESSION_TOKEN_EXPIRED_HEADER
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.ChatActionViewStatus
import ai.okou.android.api.httpError
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test

private val id = "a8c6b33e-1b2c-41c3-8b45-3fc523c23441"
private val thread = "10000000-0000-7000-8000-000000000001"
private val other = "32000000-0000-7000-8000-000000000002"
private val readPath = "/api/chat/actions/$id?details=grouped"
private val writePath = "/api/chat/actions/$id/decision"
private val resolution = ChatChanges(resolvedActionIds = setOf(id))
private val threadUpdate = ChatChanges(detailThreads = setOf(thread))

private fun view(
    action: String = id,
    source: String? = thread,
    type: String = "remote.access",
    status: String = "pending",
    continued: Boolean = false,
    durations: String = """["1h","24h"]""",
    arguments: String = "{}",
) =
    """{"schemaVersion":1,"actionId":"$action","threadId":${JsonPrimitive(source)},
    "request":{"actionType":"$type","arguments":$arguments},"status":"$status","continued":$continued,
    "dialog":{"title":"Review access","description":"Check this device","details":[],
    "reviewRequired":true,"actions":[{"id":"approve","durations":$durations},{"id":"deny"}]}}"""

private fun inlineApproval() =
    view(type = "browser.authorize", durations = "[]")
        .replace(""""reviewRequired":true""", """"reviewRequired":false""")

private fun CoroutineScope.model(
    transport: ApiTransport,
    allowNativeApproval: (String) -> Boolean = { true },
    onSessionFailure: (ApiFailure) -> Unit = { throw AssertionError(it) },
    verify: suspend () -> Unit = { error("Unexpected verification") },
) =
    ApprovalModel(
        ApprovalService(transport, verify),
        this,
        allowNativeApproval,
        onSessionFailure,
    )

private fun ApprovalModel.mount(action: String = id, source: String? = thread) =
    Card(action, source).apply {
        mount()
        resume()
    }

private suspend fun ApprovalModel.Card.awaitView() = state.first { it.view != null }

private val lostTargets =
    mapOf(
        403 to ApprovalError.Unavailable,
        404 to ApprovalError.Expired,
        410 to ApprovalError.Unavailable,
    )

private fun ApprovalState.assertLost(expected: ApprovalError) {
    assertEquals(expected, error)
    assertNull(view)
    assertNull(duration)
    assertFalse(canInteract)
    assertFalse(canCheckStatus)
}

/** A matching update lands while the old pending response is still in flight. */
private class PendingThenDenied(private vararg val earlierReads: MockResponse) : Dispatcher() {
    private val reads = AtomicInteger()
    private val stale = RequestBarrier()
    private val latest = RequestBarrier()

    override fun dispatch(request: RecordedRequest): MockResponse {
        if (request.method == "POST") return "{}".toJsonResponse()
        val index = reads.getAndIncrement()
        if (index < earlierReads.size) return earlierReads[index]
        if (index == earlierReads.size) {
            stale.hold()
            return inlineApproval().toJsonResponse()
        }
        latest.hold()
        return view(type = "browser.authorize", status = "denied").toJsonResponse()
    }

    suspend fun checkWhilePending(
        owner: ApprovalModel,
        card: ApprovalModel.Card,
        update: ChatChanges? = threadUpdate,
    ) {
        val before = stale.run {
            stale.await()
            if (update == null) {
                card.pause()
                card.resume()
            } else {
                repeat(2) { owner.onChatChanges(update) }
            }
            card.current
        }
        latest.run {
            latest.await()
            val copy = owner.mount()
            val state = copy.current
            assertSame(before, state)
            if (state.view != null) assertTrue(state.busy)
            assertFalse(state.canInteract && state.showInlineApproval)
            assertFalse(copy.decide(state, allow = true))
            assertFalse(card.decide(card.current, allow = false))
        }
        val final = card.state.first { !it.busy && it.view != null }
        assertEquals(ChatActionViewStatus.DENIED, final.view?.status)
        assertNull(final.pending)
    }
}

class ApprovalReadTest {
    @Test
    fun onlyMissingApprovalsExpireOnFirstRead() = runTest {
        for ((status, expected) in lostTargets) {
            withMockApiTransport { server, transport ->
                server.enqueue("{}".toJsonResponse(status))
                val owner = model(transport)
                val card = owner.mount()
                val copy = owner.mount()
                card.state.first { it.error != null }.assertLost(expected)
                copy.current.assertLost(expected)
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test
    fun firstReadCannotExposeAnInlineDecisionBeforeTheNewerResult() = runTest {
        for (update in listOf(threadUpdate, resolution)) {
            val responses = PendingThenDenied()
            withMockApiTransport(dispatcher = responses) { server, transport ->
                val owner = model(transport)
                responses.checkWhilePending(owner, owner.mount(), update)
                repeat(2) { server.requireRequest("GET", readPath) }
                assertEquals(2, server.requestCount)
            }
        }
    }

    @Test
    fun staleRevalidationCannotRestoreAccessAfterRecycling() = runTest {
        val responses = PendingThenDenied("{}".toJsonResponse(403))
        withMockApiTransport(dispatcher = responses) { server, transport ->
            val owner = model(transport)
            val first = owner.mount()
            first.state.first { it.error == ApprovalError.Unavailable }
            first.unmount()
            responses.checkWhilePending(owner, owner.mount())
            repeat(3) { server.requireRequest("GET", readPath) }
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun remountingAnUnconfirmedRequestWaitsForTheNewerResult() = runTest {
        val pending = inlineApproval().toJsonResponse()
        val responses = PendingThenDenied(pending, pending)
        withMockApiTransport(dispatcher = responses) { server, transport ->
            val owner = model(transport)
            val first = owner.mount()
            assertFalse(first.decide(first.awaitView(), allow = true))
            assertEquals(ApprovalError.Unconfirmed, first.current.error)
            first.unmount()
            responses.checkWhilePending(owner, owner.mount())
            server.requireRequest("GET", readPath)
            server.requireRequest("POST", writePath)
            repeat(3) { server.requireRequest("GET", readPath) }
            assertEquals(5, server.requestCount)
        }
    }

    @Test
    fun resolutionRefreshesOnlyTheMatchingActionAcrossCopiesWithoutAMessage() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(
                view(type = "channel.connect"),
                view(action = other, type = "channel.connect"),
                view(type = "channel.connect", status = "approved"),
            )
            val owner = model(transport)
            val first = owner.mount()
            val reviewed = first.awaitView()
            val copy = owner.mount()
            val unrelated = owner.mount(other)
            val untouched = unrelated.awaitView()

            owner.onChatChanges(resolution)
            joinFixtureJobs(coroutineContext.job.children.toList())
            assertEquals(ChatActionViewStatus.APPROVED, copy.current.view?.status)
            assertSame(copy.current, first.current)
            assertFalse(first.decide(reviewed, allow = false))
            assertSame(untouched, unrelated.current)
            owner.onChatChanges(resolution)
            joinFixtureJobs(coroutineContext.job.children.toList())
            server.requireRequest("GET", readPath)
            server.requireRequest("GET", "/api/chat/actions/$other?details=grouped")
            server.requireRequest("GET", readPath)
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun aResolutionReadCannotFollowTheActionIntoAReplacementWorkspace() = runTest {
        val refresh = SuspendGate()
        var attempts = 0
        val tokens = WorkspaceTokenProvider {
            if (++attempts == 2) refresh.hold()
            "token"
        }
        withMockApiTransport(tokens) { server, transport ->
            server.enqueueJson(view(), view(status = "denied"))
            val workspace = Job()
            val owner = CoroutineScope(coroutineContext + workspace).model(transport)
            val card = owner.mount()
            val reviewed = card.awaitView()
            completeOnExit(refresh.release) {
                owner.onChatChanges(resolution)
                refresh.started.await()
                workspace.cancelAndJoin()
                val replacement = model(transport).mount()
                assertEquals(ChatActionViewStatus.DENIED, replacement.awaitView().view?.status)
                owner.onChatChanges(resolution)
                assertFalse(card.decide(reviewed, allow = false))
            }
            repeat(2) { server.requireRequest("GET", readPath) }
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun supersededReadbackCannotChangeTheReviewRetainedOnUnmount() = runTest {
        val readback = SuspendGate()
        var attempts = 0
        withMockApiTransport(
            tokens =
                WorkspaceTokenProvider {
                    if (++attempts == 3) readback.hold()
                    "token"
                },
        ) { server, transport ->
            server.enqueueJson(view(), "{}", view(durations = """["7d"]"""), view())
            val owner = model(transport)
            val card = owner.mount()
            val reviewed = card.awaitView()
            val decision = async { card.decide(reviewed, allow = false) }
            completeOnExit(readback.release) {
                readback.started.await()
                owner.onChatChanges(ChatChanges(resync = true))
                card.unmount()
            }
            assertFalse(decision.await())
            assertEquals(3, server.requestCount)
            val returned = owner.mount()
            assertNull(returned.current.view)
            assertEquals(ApprovalError.Unconfirmed, returned.awaitView().error)
            server.requireRequest("GET", readPath)
            server.requireRequest("POST", writePath)
            repeat(2) { server.requireRequest("GET", readPath) }
            assertEquals(4, server.requestCount)
        }
    }

    @Test
    fun recyclingTheLastCardCannotRestoreInlineApprovalAfterAnUncertainDecision() = runTest {
        val inline = inlineApproval()
        for (exhausted in listOf(false, true)) {
            withMockApiTransport { server, transport ->
                server.enqueueJson(inline, "{}")
                if (exhausted) {
                    // Exhaust both initial readback and the check on remount.
                    repeat(6) { server.enqueue(errorResponse("UNAVAILABLE", "Later", 503)) }
                } else server.enqueueJson(inline)
                server.enqueueJson(inline)
                server.enqueue(errorResponse("NOT_FOUND", "Gone", 404))
                server.enqueueJson(inline)

                val owner = model(transport)
                val first = owner.mount()
                val reviewed = first.awaitView()
                assertFalse(first.decide(reviewed, allow = true))
                first.unmount()
                val replacement = owner.mount()
                assertNull(replacement.current.view)
                if (exhausted) {
                    val unknown = replacement.state.first { it.error != null }
                    assertEquals(ApprovalError.StatusUnknown, unknown.error)
                    assertNull(unknown.view)
                    replacement.refresh()
                }
                val recovered = replacement.awaitView()
                assertNotNull(recovered.pending)
                assertEquals(ApprovalError.Unconfirmed, recovered.error)
                assertFalse(recovered.showInlineApproval)
                assertFalse(replacement.decide(reviewed, allow = true))

                replacement.refresh()
                replacement.state.first { it.error == ApprovalError.Expired }
                replacement.unmount()
                val fresh = owner.mount().awaitView()
                assertNull(fresh.error)
                assertTrue(fresh.showInlineApproval)
                server.requireRequest("GET", readPath)
                server.requireRequest("POST", writePath)
                val reads = if (exhausted) 9 else 4
                repeat(reads) { server.requireRequest("GET", readPath) }
                assertEquals(reads + 2, server.requestCount)
            }
        }
    }

    private suspend fun afterConnectorChange(request: String, change: ChatChanges) =
        withMockApiTransport { server, transport ->
            server.enqueueJson(request)
            server.enqueue(errorResponse("NOT_FOUND", "Gone", 404))
            val card = coroutineScope {
                val owner = model(transport)
                val card = owner.mount()
                card.awaitView()
                owner.onChatChanges(change)
                card
            }
            card.current
        }

    @Test
    fun connectorChangesRecheckVisibleRequestsAndClearRevokedDetails() = runTest {
        val disconnected = ChatChanges(connectorSlugs = setOf("google-gmail-mcp"))
        for ((type, change) in
            listOf(
                "mcp.elicitation" to ChatChanges(connectorAccountAccess = true),
                "mcp.elicitation" to ChatChanges(connectorPermissions = true),
                "mcp.elicitation" to disconnected,
                "gmail.trigger" to disconnected,
                "connector.account" to disconnected,
            )) {
            val state = afterConnectorChange(view(type = type), change)
            assertEquals(type, ApprovalError.Expired, state.error)
            assertNull(state.view)
        }
    }

    @Test
    fun permissionApprovalOnlyRefreshesForConnectorsInTheRequest() = runTest {
        val items = """{"items":[{"connectorSlug":"slack","permission":"read"}]}"""
        val request = view(type = "connector.permission", arguments = items)
        val unrelated =
            afterConnectorChange(request, ChatChanges(connectorSlugs = setOf("calendar")))
        assertNotNull(unrelated.pending)
        val revoked = afterConnectorChange(request, ChatChanges(connectorSlugs = setOf("slack")))
        assertEquals(ApprovalError.Expired, revoked.error)
    }

    @Test
    fun copiesAndResyncKeepTheSameServerDeadlineAndThreeAttemptBudget() = runTest {
        val times = mutableListOf<Long>()
        // Fail at the transport's token boundary so virtual time controls the entire read.
        val tokens = WorkspaceTokenProvider {
            times.add(currentTime)
            throw httpError(429, retryAfter = 9)
        }
        ApiTransport(
                "https://example.com/".toHttpUrl(),
                tokens,
                "0.1.0",
                dispatcher = StandardTestDispatcher(testScheduler),
            )
            .use { transport ->
                val owner = model(transport)
                val first = owner.mount()
                val copy = owner.mount()
                advanceTimeBy(1_000)
                first.pause()
                copy.pause()
                owner.onChatChanges(resolution)
                advanceTimeBy(1_000)
                copy.resume()
                owner.onChatChanges(resolution)
                repeat(2) { owner.onChatChanges(ChatChanges(resync = true)) }
                advanceTimeBy(8_000)
                assertEquals(listOf(0L, 9_000L), times)
                copy.pause()
                owner.onChatChanges(resolution)
                advanceTimeBy(10_000)
                assertEquals(2, times.size)
                first.resume()
                owner.onChatChanges(ChatChanges(resync = true))
                advanceUntilIdle()
                assertEquals(listOf(0L, 9_000L, 20_000L), times)
                assertEquals(ApprovalError.LoadFailed, first.current.error)
                assertNull(first.current.view)
            }
    }

    @Test
    fun refreshRetainsSelectionUntilTheServerChangesTheAllowedDurations() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(view())
            server.enqueue(errorResponse("RATE_LIMIT", "Wait", 429).setHeader("Retry-After", 1))
            repeat(2) { server.enqueue(errorResponse("UNAVAILABLE", "Later", 503)) }
            server.enqueueJson(view(durations = """["7d"]"""))
            val owner = model(transport)
            val card = owner.mount()
            card.selectDuration(card.awaitView(), "24h")
            val selected = card.current
            owner.onChatChanges(ChatChanges(remoteDevices = true))
            val failed = card.state.first { it.error != null }
            assertEquals(4_000L, currentTime)
            assertEquals(ApprovalError.RefreshFailed, failed.error)
            assertEquals(selected.view, failed.view)
            assertEquals("24h", failed.duration)
            owner.onChatChanges(ChatChanges(detailThreads = setOf(thread)))
            val changed = card.state.first { it.error == ApprovalError.Changed }
            assertEquals("7d", changed.duration)
            assertFalse(card.decide(failed, allow = true))
            repeat(5) { server.requireRequest("GET", readPath) }
            assertEquals(5, server.requestCount)
        }
    }

    @Test
    fun denialAndMissingActionsRetireEveryReviewAndQueuedRefreshUntilRevalidated() = runTest {
        for ((status, expected) in lostTargets) {
            val denied = RequestBarrier()
            val restored = RequestBarrier()
            val dispatcher =
                object : Dispatcher() {
                    private val reads = AtomicInteger()

                    override fun dispatch(request: RecordedRequest): MockResponse =
                        when (reads.incrementAndGet()) {
                            2 -> {
                                denied.hold()
                                errorResponse("UNAVAILABLE", "Unavailable", status)
                            }
                            3 -> {
                                restored.hold()
                                view().toJsonResponse()
                            }
                            else -> view().toJsonResponse()
                        }
                }
            withMockApiTransport(dispatcher = dispatcher) { server, transport ->
                val owner = model(transport)
                val first = owner.mount()
                val copy = owner.mount()
                first.selectDuration(first.awaitView(), "24h")
                val old = copy.current
                first.refresh()
                denied.run {
                    denied.await()
                    repeat(2) { owner.onChatChanges(ChatChanges(resync = true)) }
                }
                copy.state.first { it.error != null }.assertLost(expected)
                assertFalse(first.decide(old, allow = false))
                assertEquals(2, server.requestCount)
                owner.onChatChanges(ChatChanges(resync = true))
                restored.run {
                    restored.await()
                    first.current.assertLost(expected)
                }
                assertEquals("1h", first.awaitView().duration)
                assertFalse(copy.decide(old, allow = true))
                repeat(3) { server.requireRequest("GET", readPath) }
                assertEquals(3, server.requestCount)
            }
        }
    }

    @Test
    fun accessLossSurvivesCardRecyclingAndFailedRevalidation() = runTest {
        val recheck = SuspendGate()
        var checkingAccess = false
        withMockApiTransport(
            tokens =
                WorkspaceTokenProvider {
                    if (checkingAccess) recheck.hold()
                    "token"
                },
        ) { server, transport ->
            server.enqueueJson(view())
            server.enqueue("{}".toJsonResponse(403))
            server.enqueueJson(view())
            repeat(3) { server.enqueue("{}".toJsonResponse(503)) }
            server.enqueueJson(view())
            val owner = model(transport)
            val first = owner.mount()
            first.selectDuration(first.awaitView(), "24h")
            val prior = first.current
            assertEquals("24h", prior.duration)
            first.refresh()
            val lost = first.state.first { it.error == ApprovalError.Unavailable }
            assertNull(lost.view)
            first.unmount()
            checkingAccess = true
            val card = owner.mount()
            completeOnExit(recheck.release) {
                recheck.started.await()
                owner.onChatChanges(ChatChanges(remoteDevices = true))
                assertEquals(ApprovalError.Unavailable, card.current.error)
                assertNull(card.current.view)
                assertNull(card.current.duration)
            }
            joinFixtureJobs(coroutineContext.job.children.toList())
            assertEquals(ApprovalError.Unavailable, card.current.error)
            assertNull(card.current.view)
            assertFalse(card.decide(prior, allow = false))
            card.refresh()
            assertEquals("1h", card.awaitView().duration)
            assertFalse(card.decide(prior, allow = false))
            repeat(7) { server.requireRequest("GET", readPath) }
            assertEquals(7, server.requestCount)
        }
    }

    @Test
    fun sessionFailureClearsDetailsAndReturnsControlToTheWorkspace() = runTest {
        for (deciding in listOf(false, true)) {
            withMockApiTransport { server, transport ->
                server.enqueueJson(view())
                server.enqueue(errorResponse("UNAUTHORIZED", "Sign in", 401))
                val failures = mutableListOf<ApiFailure>()
                val card = model(transport, onSessionFailure = { failures.add(it) }).mount()
                val old = card.awaitView()
                if (deciding) assertFalse(card.decide(old, allow = false)) else card.refresh()
                card.state.first { it.error != null }.assertLost(ApprovalError.Unavailable)
                assertFalse(card.decide(old, allow = true))
                assertEquals(401, (failures.single() as ApiFailure.Http).status)
                assertEquals(2, server.requestCount)
            }
        }
    }
}

class ApprovalReceiptTest {
    private fun receipt(detail: String) =
        view(type = "wallet.approval", status = "completed")
            .replace(""""details":[]""", """"details":["$detail"]""")

    @Test
    fun walletChangesDuringFirstReadRefreshOnlyTheMatchingReceipt() = runTest {
        for (type in listOf("wallet.approval", "wallet.connect", "remote.access")) {
            val purchase = type == "wallet.approval"
            val initial = RequestBarrier()
            val dispatcher =
                object : Dispatcher() {
                    private val reads = AtomicInteger()

                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val first = reads.incrementAndGet() == 1
                        if (first) initial.hold()
                        if (!purchase) return view(type = type).toJsonResponse()
                        return receipt(if (first) "Payment unconfirmed" else "Purchase succeeded")
                            .toJsonResponse()
                    }
                }
            withMockApiTransport(dispatcher = dispatcher) { server, transport ->
                val card = coroutineScope {
                    val owner = model(transport, allowNativeApproval = { it != "wallet.connect" })
                    val card = owner.mount()
                    initial.run {
                        initial.await()
                        repeat(2) { owner.onChatChanges(ChatChanges(wallet = true)) }
                    }
                    card
                }
                if (purchase) {
                    assertEquals("Purchase succeeded", card.current.view?.dialog?.details?.single())
                    assertNull(card.current.pending)
                } else assertNotNull(card.current.pending)
                assertEquals(if (purchase) 2 else 1, server.requestCount)
            }
        }
    }

    @Test
    fun visiblePurchaseRefreshesItsCompletedReceiptOnReturnAndWalletUpdates() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(
                receipt("Purchase approved · Payment unconfirmed"),
                receipt("Purchase submitted · Payment unconfirmed"),
                receipt("Purchase succeeded on Link"),
            )
            val owner = model(transport)
            val card = owner.mount()
            val original = card.awaitView()
            val copy = owner.mount()
            owner.onChatChanges(resolution)
            joinFixtureJobs(coroutineContext.job.children.toList())
            assertSame(original, copy.current)
            card.pause()
            copy.pause()
            owner.onChatChanges(ChatChanges(wallet = true))
            card.resume()
            copy.resume()
            val submitted = copy.state.first { it !== original }
            assertEquals(
                "Purchase submitted · Payment unconfirmed",
                submitted.view?.dialog?.details?.single(),
            )
            assertFalse(copy.decide(submitted, allow = true))
            owner.onChatChanges(ChatChanges(wallet = true))
            val settled = card.state.first { it !== submitted }
            assertEquals(ChatActionViewStatus.COMPLETED, settled.view?.status)
            assertEquals("Purchase succeeded on Link", settled.view?.dialog?.details?.single())
            assertNull(copy.current.pending)
            assertFalse(card.decide(settled, allow = false))
            repeat(3) { server.requireRequest("GET", readPath) }
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun duplicateResyncDuringAReceiptReadQueuesOneFollowUpWithoutReopeningTheDecision() = runTest {
        val stale = RequestBarrier()
        val latest = RequestBarrier()
        val dispatcher =
            object : Dispatcher() {
                private val reads = AtomicInteger()

                override fun dispatch(request: RecordedRequest): MockResponse {
                    val status =
                        when (reads.incrementAndGet()) {
                            1 -> "completed"
                            2 -> {
                                stale.hold()
                                "pending"
                            }
                            else -> {
                                latest.hold()
                                "completed"
                            }
                        }
                    return view(type = "wallet.approval", status = status).toJsonResponse()
                }
            }
        withMockApiTransport(dispatcher = dispatcher) { server, transport ->
            val owner = model(transport)
            val card = owner.mount()
            val original = card.awaitView()
            owner.onChatChanges(ChatChanges(wallet = true))
            stale.run {
                stale.await()
                repeat(2) { owner.onChatChanges(ChatChanges(resync = true)) }
            }
            latest.run {
                latest.await()
                assertEquals(ChatActionViewStatus.COMPLETED, card.current.view?.status)
                assertFalse(card.decide(card.current, allow = true))
            }
            card.state.first { it !== original }
            repeat(3) { server.requireRequest("GET", readPath) }
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun restrictedWalletAndImmutableReceiptsStayQuietAcrossResumeAndResync() = runTest {
        MockWebServer().use { server ->
            var attempts = 0
            ApiTransport(
                    server.url("/"),
                    WorkspaceTokenProvider {
                        attempts++
                        "token"
                    },
                    "0.1.0",
                    dispatcher = StandardTestDispatcher(testScheduler),
                    allowLoopbackCleartext = true,
                )
                .use { transport ->
                    for ((type, status) in
                        listOf(
                            "wallet.approval" to "pending",
                            "wallet.approval" to "completed",
                            "wallet.connect" to "completed",
                            "remote.access" to "approved",
                        )) {
                        server.enqueueJson(view(type = type, status = status))
                        val owner =
                            model(transport, allowNativeApproval = { it != "wallet.approval" })
                        val card = owner.mount()
                        assertFalse(card.decide(card.awaitView(), allow = false))
                        card.pause()
                        card.resume()
                        owner.onChatChanges(resolution)
                        owner.onChatChanges(ChatChanges(resync = true, wallet = true))
                        runCurrent()
                        card.unmount()
                    }
                    assertEquals(4, attempts)
                }
        }
    }
}

class ApprovalModelTest {
    private fun uncertainDecision(readStatus: (Int) -> MockResponse) =
        object : Dispatcher() {
            private val reads = AtomicInteger()

            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "POST") return "{}".toJsonResponse()
                val attempt = reads.getAndIncrement()
                return if (attempt == 0) view().toJsonResponse() else readStatus(attempt)
            }
        }

    @Test
    fun lostTargetsDuringDecisionOrStatusCheckClearEveryCopy() = runTest {
        for ((status, expected) in lostTargets) {
            withMockApiTransport { server, transport ->
                for (readback in listOf(false, true)) {
                    server.enqueueJson(view())
                    if (readback) server.enqueue("{}".toJsonResponse(503))
                    server.enqueue(errorResponse("UNAVAILABLE", "Unavailable", status))
                    val owner = model(transport)
                    val card = owner.mount()
                    val copy = owner.mount()
                    card.selectDuration(card.awaitView(), "24h")
                    val reviewed = copy.current
                    assertFalse(card.decide(reviewed, allow = false))
                    card.current.assertLost(expected)
                    copy.current.assertLost(expected)
                    assertFalse(copy.decide(reviewed, allow = false))
                    server.requireRequest("GET", readPath)
                    server.requireRequest("POST", writePath)
                    if (readback) server.requireRequest("GET", readPath)
                }
                assertEquals(5, server.requestCount)
            }
        }
    }

    @Test
    fun leavingChatDiscardsTheSelectionButKeepsTheUnconfirmedReview() = runTest {
        val changed = view(durations = """["1h","24h","7d"]""")
        for ((next, expected) in
            listOf(view() to ApprovalError.Unconfirmed, changed to ApprovalError.Changed)) {
            withMockApiTransport { server, transport ->
                server.enqueueJson(view(), "{}")
                repeat(3) { server.enqueue(errorResponse("UNAVAILABLE", "Later", 503)) }
                server.enqueueJson(next)
                val owner = model(transport) {}
                val card = owner.mount()
                card.selectDuration(card.awaitView(), "24h")
                assertFalse(card.decide(card.current, allow = true))
                assertEquals(ApprovalError.StatusUnknown, card.current.error)
                assertTrue(card.isCurrent(card.current))
                card.pause()
                owner.discardSelections()
                assertNull(card.current.view)
                card.resume()
                val recovered = card.awaitView()
                assertEquals(expected, recovered.error)
                assertEquals("1h", recovered.duration)
                server.requireRequest("GET", readPath)
                server.requireRequest("POST", writePath)
                repeat(4) { server.requireRequest("GET", readPath) }
                assertEquals(6, server.requestCount)
            }
        }
    }

    @Test
    fun recoveredDecisionComparesTheLastReviewAfterStatusChecksFail() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(view(durations = """["1h","24h","7d"]"""), "{}")
            repeat(3) { server.enqueue(errorResponse("UNAVAILABLE", "Later", 503)) }
            server.enqueueJson(view())
            val card = model(transport) {}.mount()
            card.selectDuration(card.awaitView(), "24h")
            val reviewed = card.current
            assertFalse(card.decide(reviewed, allow = true))
            assertEquals(ApprovalError.StatusUnknown, card.current.error)
            assertNull(card.current.view)
            assertFalse(card.decide(card.current, allow = true))
            card.refresh()
            val recovered = card.awaitView()
            assertEquals(ApprovalError.Changed, recovered.error)
            assertEquals("24h", recovered.duration)
            assertFalse(card.decide(reviewed, allow = true))
            server.requireRequest("GET", readPath)
            server.requireRequest("POST", writePath)
            repeat(4) { server.requireRequest("GET", readPath) }
            assertEquals(6, server.requestCount)
        }
    }

    @Test
    fun resyncDoesNotClearTheReviewRequiredAfterAnUnconfirmedInlineDecision() = runTest {
        withMockApiTransport { server, transport ->
            val inline = inlineApproval()
            server.enqueueJson(inline, "{}", inline, inline)
            repeat(3) { server.enqueue(errorResponse("UNAVAILABLE", "Later", 503)) }
            server.enqueueJson(inline, view(type = "browser.authorize", status = "approved"))
            val owner = model(transport)
            val card = owner.mount()
            assertFalse(card.decide(card.awaitView(), allow = true))
            val failed = card.current
            assertEquals(ApprovalError.Unconfirmed, failed.error)
            owner.onChatChanges(ChatChanges(resync = true))
            val refreshed = card.state.first { it !== failed }
            assertEquals(ApprovalError.Unconfirmed, refreshed.error)
            assertFalse(card.decide(failed, allow = true))
            card.refresh()
            card.state.first { it.error == ApprovalError.RefreshFailed }
            card.refresh()
            card.state.first { it.error == ApprovalError.Unconfirmed }
            card.refresh()
            val receipt = card.state.first { it.view?.status == ChatActionViewStatus.APPROVED }
            assertNull(receipt.error)
            assertNull(receipt.pending)
            server.requireRequest("GET", readPath)
            server.requireRequest("POST", writePath)
            repeat(7) { server.requireRequest("GET", readPath) }
            assertEquals(9, server.requestCount)
        }
    }

    @Test
    fun uncertainWriteUsesOnlyBoundedGetsAndRequiresReviewWhenStillPending() = runTest {
        val lastAttempt = RequestBarrier()
        val dispatcher = uncertainDecision { attempt ->
            if (attempt == 3) lastAttempt.hold()
            if (attempt <= 3) errorResponse("UNAVAILABLE", "Later", 503)
            else view().toJsonResponse()
        }
        withMockApiTransport(dispatcher = dispatcher) { server, transport ->
            val owner = model(transport)
            val card = owner.mount()
            val original = card.awaitView()
            val decision = async { card.decide(original, allow = false) }
            lastAttempt.run {
                lastAttempt.await()
                owner.onChatChanges(ChatChanges(resync = true))
            }
            assertFalse(decision.await())
            assertEquals(6_000L, currentTime)
            assertEquals(ApprovalError.StatusUnknown, card.current.error)
            assertEquals(5, server.requestCount)
            assertNull(card.current.pending)
            assertFalse(card.decide(original, allow = false))
            card.refresh()
            assertEquals(ApprovalError.Unconfirmed, card.awaitView().error)
            server.requireRequest("GET", readPath)
            server.requireRequest("POST", writePath)
            repeat(4) { server.requireRequest("GET", readPath) }
            assertEquals(6, server.requestCount)
        }
    }

    @Test
    fun copiesShareOneReadAndOneDecisionWhenTheInitiatingRowsLeave() = runTest {
        val initial = RequestBarrier()
        val verification = SuspendGate()
        val dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method == "POST") return view(status = "approved").toJsonResponse()
                    initial.hold()
                    return view().toJsonResponse()
                }
            }
        withMockApiTransport(dispatcher = dispatcher) { server, transport ->
            val owner = model(transport) { verification.hold() }
            val first = owner.mount()
            val second = initial.run {
                initial.await()
                owner.mount().also { first.unmount() }
            }
            val original = second.awaitView()
            val third = owner.mount()
            second.selectDuration(original, "24h")
            val reviewed = third.current
            assertEquals("24h", reviewed.duration)
            assertFalse(second.decide(original, allow = false))
            val row = launch { third.decide(reviewed, allow = true) }
            completeOnExit(verification.release) {
                verification.started.await()
                third.unmount()
                row.cancelAndJoin()
                assertTrue(second.current.busy)
                assertFalse(second.decide(reviewed, allow = false))
                assertFalse(second.decide(second.current, allow = false))
            }
            val receipt = second.state.first { !it.busy }
            assertEquals(ChatActionViewStatus.APPROVED, receipt.view?.status)
            assertFalse(second.decide(reviewed, allow = false))
            assertEquals(ChatActionViewStatus.APPROVED, owner.mount().current.view?.status)
            server.requireRequest("GET", readPath)
            assertEquals("24h", server.requireRequest("POST", writePath).jsonBody().str("duration"))
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun updatesAndForegroundReturnDuringReadbackRecheckTheStalePendingResult() = runTest {
        for (update in listOf(threadUpdate, resolution, null)) {
            val responses = PendingThenDenied(inlineApproval().toJsonResponse())
            withMockApiTransport(dispatcher = responses) { server, transport ->
                val owner = model(transport)
                val card = owner.mount()
                val reviewed = card.awaitView()
                val decision = async { card.decide(reviewed, allow = false) }
                responses.checkWhilePending(owner, card, update)
                assertFalse(decision.await())
                server.requireRequest("GET", readPath)
                server.requireRequest("POST", writePath)
                repeat(2) { server.requireRequest("GET", readPath) }
                assertEquals(4, server.requestCount)
            }
        }
    }

    @Test
    fun manualStatusCheckKeepsInputLockedUntilTheNewerDecisionArrives() = runTest {
        val later = errorResponse("UNAVAILABLE", "Later", 503)
        val responses = PendingThenDenied(inlineApproval().toJsonResponse(), later, later, later)
        withMockApiTransport(dispatcher = responses) { server, transport ->
            val owner = model(transport)
            val card = owner.mount()
            val sheet = owner.mount()
            assertFalse(sheet.decide(sheet.awaitView(), allow = false))
            assertEquals(ApprovalError.StatusUnknown, sheet.current.error)
            sheet.refresh()
            responses.checkWhilePending(owner, card)
            server.requireRequest("GET", readPath)
            server.requireRequest("POST", writePath)
            repeat(5) { server.requireRequest("GET", readPath) }
            assertEquals(7, server.requestCount)
        }
    }

    @Test
    fun returningDuringAnUncertainDecisionWaitsForReadbackBeforeAcceptingInput() = runTest {
        val post = RequestBarrier()
        val checkStatus = RequestBarrier()
        val dispatcher =
            object : Dispatcher() {
                private val reads = AtomicInteger()

                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method == "POST") {
                        post.hold()
                        return "{}".toJsonResponse()
                    }
                    if (reads.incrementAndGet() == 1) return view().toJsonResponse()
                    checkStatus.hold()
                    return view(status = "denied").toJsonResponse()
                }
            }
        withMockApiTransport(dispatcher = dispatcher) { server, transport ->
            val owner = model(transport)
            val card = owner.mount()
            val reviewed = card.awaitView()
            val row = launch { card.decide(reviewed, allow = false) }
            post.run {
                post.await()
                card.unmount()
                row.cancelAndJoin()
            }
            val returning = checkStatus.run {
                checkStatus.await()
                val copy = owner.mount()
                assertTrue(copy.current.busy)
                assertFalse(copy.decide(reviewed, allow = true))
                owner.onChatChanges(ChatChanges(resync = true))
                copy.refresh()
                copy.unmount()
                owner.mount()
            }
            assertEquals(
                ChatActionViewStatus.DENIED,
                returning.state.first { !it.busy }.view?.status,
            )
            server.requireRequest("GET", readPath)
            server.requireRequest("POST", writePath)
            server.requireRequest("GET", readPath)
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun identicalFactsCannotReviveARetiredReview() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(view(), view(), view(), view(status = "denied"))
            val owner = model(transport)
            val first = owner.mount()
            val old = first.awaitView()
            val copy = owner.mount()
            first.unmount()
            assertFalse(first.decide(old, allow = false))
            copy.pause()
            assertFalse(copy.decide(old, allow = false))
            copy.resume()
            val refreshed = copy.state.first { it !== old }
            assertEquals(old.view, refreshed.view)
            assertFalse(copy.decide(old, allow = true))
            assertFalse(copy.decide(old, allow = false))
            copy.selectDuration(refreshed, "24h")
            copy.unmount()
            val replacement = owner.mount()
            assertNull(replacement.current.view)
            val latest = replacement.awaitView()
            assertEquals("1h", latest.duration)
            assertFalse(replacement.decide(refreshed, allow = false))
            assertTrue(replacement.decide(latest, allow = false))
            repeat(3) { server.requireRequest("GET", readPath) }
            server.requireRequest("POST", writePath)
        }
    }

    @Test
    fun aDecisionOnlyLocksItsSourceChatActionAndWorkspace() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(
                view(),
                view(source = other),
                view(action = other),
                view(),
                view(status = "approved"),
            )
            val verification = SuspendGate()
            val owner = model(transport) { verification.hold() }
            val card = owner.mount()
            val reviewed = card.awaitView()
            val decision = async { card.decide(reviewed, allow = true) }
            completeOnExit(verification.release) {
                verification.started.await()
                val anotherChat = owner.mount(source = other)
                assertEquals(other, anotherChat.awaitView().view?.threadId)
                val anotherAction = owner.mount(action = other)
                assertEquals(other, anotherAction.awaitView().view?.actionId)
                val anotherWorkspace = model(transport).mount()
                anotherWorkspace.awaitView()
                for (independent in listOf(anotherChat, anotherAction, anotherWorkspace)) {
                    assertTrue(independent.current.canApprove)
                    assertFalse(independent.current.busy)
                    assertFalse(independent.decide(reviewed, allow = false))
                }
                assertTrue(card.current.busy)
            }
            assertTrue(decision.await())
            assertEquals(5, server.requestCount)
        }
    }

    @Test
    fun onlyMatchingActionsAndCompatibleThreadsCanBeReviewed() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(view(action = other), view(source = other), view(source = null))
            val card = model(transport).mount()
            repeat(2) {
                val failed = card.state.first { it.error != null }
                assertEquals(ApprovalError.Unavailable, failed.error)
                assertNull(failed.view)
                card.refresh()
                card.state.first { it !== failed }
            }
            assertTrue(card.awaitView().canApprove)
            assertNull(card.current.error)
            repeat(3) { server.requireRequest("GET", readPath) }
        }
    }

    @Test
    fun approvalSubmitsTheSelectedDurationAndLatestReviewedPolicyOnce() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(
                view(),
                view(durations = """["7d","24h"]"""),
                view(status = "approved"),
            )
            val verification = SuspendGate()
            val card = model(transport) { verification.hold() }.mount()
            card.awaitView()
            assertEquals("1h", card.current.duration)
            card.selectDuration(card.current, "24h")
            val first = card.current
            card.refresh()
            card.state.first { it !== first }
            assertEquals("24h", card.current.duration)
            assertFalse(card.decide(first, allow = false))
            val reviewed = card.current
            val decision = async { card.decide(reviewed, allow = true) }
            completeOnExit(verification.release) {
                verification.started.await()
                assertTrue(card.current.busy)
                assertFalse(card.decide(reviewed, allow = false))
                card.refresh()
                assertEquals(2, server.requestCount)
            }
            assertTrue(decision.await())
            assertEquals(ChatActionViewStatus.APPROVED, card.current.view?.status)
            assertFalse(card.current.busy)
            repeat(2) { server.requireRequest("GET", readPath) }
            val body = server.requireRequest("POST", writePath).jsonBody()
            assertEquals("approve", body.str("choice"))
            assertEquals("24h", body.str("duration"))
            assertEquals("7d,24h", body.str("reviewedPolicy"))
        }
    }

    @Test
    fun denialNeedsNoVerificationAndKeepsItsFinalContinuationReceipt() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(view(), view(status = "denied", continued = true))
            val card = model(transport).mount()
            card.awaitView()
            val reviewed = card.current
            assertTrue(card.decide(reviewed, allow = false))
            card.refresh()
            assertFalse(card.decide(reviewed, allow = true))
            val receipt = requireNotNull(card.current.view)
            assertEquals(ChatActionViewStatus.DENIED, receipt.status)
            assertTrue(receipt.continued)
            assertNull(card.current.pending)
            server.requireRequest("GET", readPath)
            assertEquals(
                mapOf("choice" to JsonPrimitive("deny")),
                server.requireRequest("POST", writePath).jsonBody(),
            )
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun approvalWaitsForResumeAndKeepsNewerOptionsAfterAConflictReadback() = runTest {
        val resume = RequestBarrier()
        val dispatcher =
            object : Dispatcher() {
                private val reads = AtomicInteger()

                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method == "POST") return errorResponse("CONFLICT", "Changed", 409)
                    return when (reads.incrementAndGet()) {
                        1 -> view()
                        2 -> {
                            resume.hold()
                            view()
                        }
                        else -> view(durations = """["1h"]""")
                    }.toJsonResponse()
                }
            }
        withMockApiTransport(dispatcher = dispatcher) { server, transport ->
            val card = model(transport) {}.mount()
            card.awaitView()
            card.selectDuration(card.current, "24h")
            card.pause()
            card.resume()
            val decision = resume.run {
                resume.await()
                val grant = async { card.decide(card.current, allow = true) }
                runCurrent()
                assertTrue(card.current.busy)
                assertEquals(2, server.requestCount)
                grant
            }
            assertFalse(decision.await())
            val state = card.current
            assertFalse(state.busy)
            assertEquals(ApprovalError.Changed, state.error)
            assertEquals(listOf("1h"), state.durations)
            assertEquals("1h", state.duration)
            repeat(2) { server.requireRequest("GET", readPath) }
            server.requireRequest("POST", writePath)
            server.requireRequest("GET", readPath)
            assertEquals(4, server.requestCount)
        }
    }

    @Test
    fun uncertainDecisionUsesTheConfirmedReceiptWithoutReplayingTheWrite() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(view(), "{}", view(status = "completed", continued = true))
            val card = model(transport).mount()
            card.awaitView()
            card.decide(card.current, allow = false)
            val state = card.current
            assertEquals(ChatActionViewStatus.COMPLETED, state.view?.status)
            assertTrue(state.view?.continued == true)
            assertNull(state.error)
            server.requireRequest("GET", readPath)
            server.requireRequest("POST", writePath)
            server.requireRequest("GET", readPath)
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun mismatchedDecisionAndReadbackCannotSupplyAReceipt() = runTest {
        withMockApiTransport { server, transport ->
            for (readback in listOf(false, true)) {
                server.enqueueJson(view())
                if (readback) server.enqueueJson("{}", view(source = other, status = "expired"))
                else server.enqueueJson(view(action = other, status = "denied"))
                server.enqueueJson(view(status = "expired"))
                val card = model(transport).mount()
                assertFalse(card.decide(card.awaitView(), allow = false))
                card.current.assertLost(ApprovalError.Unavailable)
                card.refresh()
                val receipt = card.awaitView()
                assertEquals(ChatActionViewStatus.EXPIRED, receipt.view?.status)
                assertNull(receipt.error)
                assertFalse(receipt.canApprove)
            }
            assertEquals(7, server.requestCount)
        }
    }

    @Test
    fun reverificationChallengeKeepsTheReadableRequestPending() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(view())
            server.enqueue(errorResponse("REVERIFICATION_REQUIRED", "Verify", 403))
            server.enqueueJson(view())
            val card = model(transport) {}.mount()
            val reviewed = card.awaitView()
            assertFalse(card.decide(reviewed, allow = true))
            assertEquals(ApprovalError.Unconfirmed, card.current.error)
            assertNotNull(card.current.pending)
            assertFalse(card.decide(reviewed, allow = true))
            server.requireRequest("GET", readPath)
            server.requireRequest("POST", writePath)
            server.requireRequest("GET", readPath)
            assertEquals(3, server.requestCount)
        }
    }
}

private fun onSecondToken(lookup: suspend () -> Unit): WorkspaceTokenProvider {
    var requests = 0
    return WorkspaceTokenProvider {
        if (++requests == 2) lookup()
        "token"
    }
}

class ApprovalDispatchTest {
    @Test
    fun cancelledWriteTokenRestoresEveryCopyWithoutCheckingStatus() = runTest {
        val tokens = onSecondToken { throw CancellationException("Token lookup cancelled") }
        withMockApiTransport(tokens) { server, transport ->
            server.enqueueJson(view(), view(status = "denied"))
            var challenges = 0
            val owner = model(transport) { challenges++ }
            val first = owner.mount()
            val copy = owner.mount()
            first.selectDuration(first.awaitView(), "24h")
            val grant = launch { first.decide(first.current, allow = true) }
            grant.join()
            assertTrue(grant.isCancelled)
            assertEquals(1, server.requestCount)
            assertSame(first.current, copy.current)
            assertTrue(copy.isCurrent(copy.current))
            assertFalse(copy.current.canCheckStatus)
            assertNull(copy.current.error)
            assertEquals("24h", copy.current.duration)
            assertTrue(copy.decide(copy.current, allow = false))
            assertEquals(1, challenges)
            server.requireRequest("GET", readPath)
            assertEquals("deny", server.requireRequest("POST", writePath).jsonBody().str("choice"))
        }
    }

    @Test
    fun failedWriteTokenReportsAnUnsentDecisionEvenAfterSuccessfulVerification() = runTest {
        for (allow in listOf(true, false)) {
            val tokens = onSecondToken { throw ApiFailure.Network(IOException()) }
            withMockApiTransport(tokens) { server, transport ->
                server.enqueueJson(view(), view())
                var challenges = 0
                val card = model(transport) { challenges++ }.mount()
                card.selectDuration(card.awaitView(), "24h")
                assertFalse(card.decide(card.current, allow))
                assertEquals(if (allow) 1 else 0, challenges)
                assertEquals(ApprovalError.NotSent, card.current.error)
                assertFalse(card.current.canCheckStatus)
                assertTrue(card.isCurrent(card.current))
                assertEquals("24h", card.current.duration)
                server.requireRequest("GET", readPath)
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test
    fun unsentDenialKeepsThePreviousUnconfirmedGrantOnBothCopies() = runTest {
        val offline = AtomicBoolean()
        withMockApiTransport(tokensWhileOnline(offline)) { server, transport ->
            server.enqueueJson(view())
            server.enqueue(errorResponse("UNAVAILABLE", "Later", 503))
            server.enqueueJson(view())
            var challenges = 0
            val owner = model(transport) { challenges++ }
            val first = owner.mount()
            val copy = owner.mount()
            first.selectDuration(first.awaitView(), "24h")
            assertFalse(first.decide(first.current, allow = true))
            assertEquals(ApprovalError.Unconfirmed, copy.current.error)
            server.requireRequest("GET", readPath)
            assertEquals(
                "approve",
                server.requireRequest("POST", writePath).jsonBody().str("choice"),
            )
            server.requireRequest("GET", readPath)

            offline.set(true)
            assertFalse(copy.decide(copy.current, allow = false))
            assertEquals(1, challenges)
            assertSame(first.current, copy.current)
            assertEquals(ApprovalError.NotSent, first.current.error)
            assertEquals("24h", first.current.duration)
            assertTrue(first.isCurrent(first.current) && copy.isCurrent(copy.current))
            assertTrue(copy.current.canApprove && copy.current.canDeny)
            assertFalse(first.current.canCheckStatus)

            first.selectDuration(first.current, "1h")
            assertEquals(ApprovalError.Unconfirmed, copy.current.error)
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun unsentDenialDoesNotClearTheNeedToRefreshBeforeApproving() = runTest {
        val offline = AtomicBoolean()
        withMockApiTransport(tokensWhileOnline(offline)) { server, transport ->
            server.enqueueJson(view())
            repeat(3) { server.enqueue(errorResponse("UNAVAILABLE", "Later", 503)) }
            server.enqueueJson(view(durations = """["7d"]"""))
            var challenges = 0
            val owner = model(transport) { challenges++ }
            val card = owner.mount()
            card.awaitView()
            owner.onChatChanges(ChatChanges(remoteDevices = true))
            val stale = card.state.first { it.error == ApprovalError.RefreshFailed }

            offline.set(true)
            assertFalse(card.decide(stale, allow = false))
            assertEquals(ApprovalError.NotSent, card.current.error)
            assertEquals(4, server.requestCount)
            offline.set(false)
            assertFalse(card.decide(card.current, allow = true))
            assertEquals(ApprovalError.Changed, card.current.error)
            assertEquals("7d", card.current.duration)
            assertEquals(0, challenges)
            repeat(5) { server.requireRequest("GET", readPath) }
            assertEquals(5, server.requestCount)
        }
    }

    private fun tokensWhileOnline(offline: AtomicBoolean) = WorkspaceTokenProvider {
        if (offline.get()) throw ApiFailure.Network(IOException())
        "token"
    }

    @Test
    fun policyChangeDuringWriteTokenLookupRequiresANewGrant() = runTest {
        val lookup = SuspendGate()
        withMockApiTransport(onSecondToken(lookup::hold)) { server, transport ->
            server.enqueueJson(view(), view(durations = """["7d"]"""), view(status = "approved"))
            val owner = model(transport) {}
            val card = owner.mount()
            card.selectDuration(card.awaitView(), "24h")
            val grant = async { card.decide(card.current, allow = true) }
            completeOnExit(lookup.release) {
                lookup.started.await()
                owner.onChatChanges(ChatChanges(remoteDevices = true))
            }
            assertFalse(grant.await())
            assertEquals(ApprovalError.Changed, card.current.error)
            assertEquals("7d", card.current.duration)
            repeat(2) { server.requireRequest("GET", readPath) }
            assertEquals(2, server.requestCount)
            assertTrue(card.decide(card.current, allow = true))
            assertEquals("7d", server.requireRequest("POST", writePath).jsonBody().str("duration"))
        }
    }

    @Test
    fun leavingTheChatDuringWriteTokenLookupRetiresTheGrant() = runTest {
        val lookup = SuspendGate()
        withMockApiTransport(onSecondToken(lookup::hold)) { server, transport ->
            server.enqueueJson(view(), view(status = "approved"))
            val owner = model(transport) {}
            val card = owner.mount()
            val reviewed = card.awaitView()
            val grant = async { card.decide(reviewed, allow = true) }
            completeOnExit(lookup.release) {
                lookup.started.await()
                owner.discardSelections()
                card.unmount()
            }
            assertFalse(grant.await())
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun retryAfterFailedRefreshChecksAccountDetailsBeforeAnotherChallenge() = runTest {
        withMockApiTransport { server, transport ->
            val initial = view(type = "connector.account")
            val changed = initial.replace(""""details":[]""", """"details":["Updated account"]""")
            server.enqueueJson(initial)
            repeat(3) { server.enqueue(errorResponse("UNAVAILABLE", "Later", 503)) }
            server.enqueueJson(changed, view(type = "connector.account", status = "approved"))
            var challenges = 0
            val owner = model(transport) { challenges++ }
            val card = owner.mount()
            card.selectDuration(card.awaitView(), "24h")
            owner.onChatChanges(ChatChanges(connectorAccountAccess = true))
            val stale = card.state.first { it.error == ApprovalError.RefreshFailed }
            assertFalse(card.decide(stale, allow = true))
            assertEquals(0, challenges)
            assertEquals(ApprovalError.Changed, card.current.error)
            assertEquals("Updated account", card.current.view?.dialog?.details?.single())
            assertEquals("24h", card.current.duration)
            repeat(5) { server.requireRequest("GET", readPath) }
            assertTrue(card.decide(card.current, allow = true))
            assertEquals(1, challenges)
            server.requireRequest("POST", writePath)
            assertEquals(6, server.requestCount)
        }
    }

    @Test
    fun denialAfterFailedRefreshNeedsNeitherANewReadNorAChallenge() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(view())
            repeat(3) { server.enqueue(errorResponse("UNAVAILABLE", "Later", 503)) }
            server.enqueueJson(view(status = "denied"))
            val owner = model(transport)
            val card = owner.mount()
            card.awaitView()
            owner.onChatChanges(ChatChanges(remoteDevices = true))
            val stale = card.state.first { it.error == ApprovalError.RefreshFailed }
            assertTrue(card.decide(stale, allow = false))
            repeat(4) { server.requireRequest("GET", readPath) }
            assertEquals("deny", server.requireRequest("POST", writePath).jsonBody().str("choice"))
            assertEquals(5, server.requestCount)
        }
    }

    @Test
    fun explicitTokenExpiryRenewsTheSameSubmissionWithoutAnotherChallenge() = runTest {
        val tokens =
            object : WorkspaceTokenProvider {
                override suspend fun token() = "original"

                override suspend fun renew(rejectedToken: String) = "renewed"
            }
        withMockApiTransport(tokens) { server, transport ->
            server.enqueueJson(view())
            server.enqueue(
                MockResponse().setResponseCode(401).setHeader(SESSION_TOKEN_EXPIRED_HEADER, "1"),
            )
            server.enqueueJson(view(status = "approved"))
            var challenges = 0
            val card = model(transport) { challenges++ }.mount()
            assertTrue(card.decide(card.awaitView(), allow = true))
            assertEquals(1, challenges)
            assertEquals(ChatActionViewStatus.APPROVED, card.current.view?.status)
            server.requireRequest("GET", readPath)
            val first = server.requireRequest("POST", writePath)
            val renewed = server.requireRequest("POST", writePath)
            assertEquals(first.jsonBody(), renewed.jsonBody())
            assertEquals(3, server.requestCount)
        }
    }
}

class ApprovalVerificationTest {
    @Test
    fun startingVerificationKeepsAnEarlierPolicyRefresh() = runTest {
        val refresh = SuspendGate()
        withMockApiTransport(onSecondToken(refresh::hold)) { server, transport ->
            server.enqueueJson(view(), view(durations = """["7d"]"""))
            val owner = model(transport) {}
            val card = owner.mount()
            card.selectDuration(card.awaitView(), "24h")
            val prior = card.current
            owner.onChatChanges(ChatChanges(remoteDevices = true))
            refresh.started.await()
            val decision = async { card.decide(prior, allow = true) }
            completeOnExit(refresh.release) {
                runCurrent()
                assertTrue(card.current.busy)
            }
            assertFalse(decision.await())
            assertEquals(ApprovalError.Changed, card.current.error)
            assertEquals("7d", card.current.duration)
            repeat(2) { server.requireRequest("GET", readPath) }
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun verificationKeepsTheRetryDeadlineOnAnEarlyReturn() =
        checkPausedRefresh(1_000, 2_000, listOf(0L, 9_000L, 18_000L))

    @Test
    fun verificationKeepsTheRetryBudgetOnALateReturn() =
        checkPausedRefresh(1_000, 11_000, listOf(0L, 11_000L, 20_000L))

    @Test
    fun verificationHasOnlyOneAttemptLeftAfterTheSecondRead() =
        checkPausedRefresh(10_000, 20_000, listOf(0L, 9_000L, 20_000L))

    private fun checkPausedRefresh(pauseAt: Long, resumeAt: Long, expected: List<Long>) = runTest {
        val attempts = mutableListOf<Long>()
        var loaded = false
        val tokens = WorkspaceTokenProvider {
            if (loaded) {
                attempts.add(currentTime)
                throw httpError(429, retryAfter = 9)
            }
            "token"
        }
        MockWebServer().use { server ->
            server.start()
            server.enqueueJson(view())
            ApiTransport(
                    server.url("/"),
                    tokens,
                    "0.1.0",
                    dispatcher = StandardTestDispatcher(testScheduler),
                    allowLoopbackCleartext = true,
                )
                .use { transport ->
                    val verification = SuspendGate()
                    val owner = model(transport) { verification.hold() }
                    val first = owner.mount()
                    val copy = owner.mount()
                    first.selectDuration(first.awaitView(), "24h")
                    loaded = true
                    val decision = async { first.decide(first.current, allow = true) }
                    completeOnExit(verification.release) {
                        verification.started.await()
                        owner.onChatChanges(resolution)
                        advanceTimeBy(pauseAt)
                        first.pause()
                        copy.pause()
                        advanceTimeBy(resumeAt - pauseAt)
                        copy.resume()
                        owner.onChatChanges(ChatChanges(resync = true))
                    }
                    assertFalse(decision.await())
                    assertEquals(expected, attempts)
                    assertEquals(ApprovalError.RefreshFailed, copy.current.error)
                    assertEquals("24h", copy.current.duration)
                    assertTrue(copy.isCurrent(copy.current))
                    assertEquals(1, server.requestCount)
                }
        }
    }

    @Test
    fun removingTheLastCopyRetiresVerificationEvenWhenTheSameRequestReturns() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(view(), view(), view(status = "approved"))
            val verification = SuspendGate()
            val owner = model(transport) { verification.hold() }
            val first = owner.mount()
            first.selectDuration(first.awaitView(), "24h")
            val decision = async { first.decide(first.current, allow = true) }
            val replacement = owner.Card(id, thread)
            completeOnExit(verification.release) {
                verification.started.await()
                val verifying = first.current
                first.unmount()
                replacement.mount()
                replacement.resume()
                replacement.state.first { it.pending != null && it !== verifying }
            }
            assertFalse(decision.await())
            assertEquals(2, server.requestCount)
            assertTrue(replacement.decide(replacement.current, allow = true))
            repeat(2) { server.requireRequest("GET", readPath) }
            assertEquals("1h", server.requireRequest("POST", writePath).jsonBody().str("duration"))
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun cancellingVerificationUnlocksCopiesWhileThePolicyRefreshContinues() = runTest {
        val refresh = SuspendGate()
        val identity = SuspendGate()
        withMockApiTransport(onSecondToken(refresh::hold)) { server, transport ->
            server.enqueueJson(view(), view(durations = """["7d"]"""))
            val owner =
                model(transport) {
                    identity.hold()
                    throw CancellationException("Dismissed")
                }
            val first = owner.mount()
            val copy = owner.mount()
            first.selectDuration(first.awaitView(), "24h")
            val decision = launch { first.decide(first.current, allow = true) }
            completeOnExit(refresh.release) {
                completeOnExit(identity.release) {
                    identity.started.await()
                    owner.onChatChanges(ChatChanges(remoteDevices = true))
                    refresh.started.await()
                }
                runCurrent()
                assertTrue(decision.isCancelled)
                assertTrue(copy.isCurrent(copy.current))
                assertEquals("24h", copy.current.duration)
            }
            assertEquals("7d", first.state.first { it.error == ApprovalError.Changed }.duration)
            repeat(2) { server.requireRequest("GET", readPath) }
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun cancelledVerificationRestoresBothCopiesAndAllowsDenialWithoutAnotherCheck() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(view(), view(status = "denied"))
            val owner = model(transport) { throw CancellationException("Dismissed") }
            val first = owner.mount()
            val copy = owner.mount()
            first.selectDuration(first.awaitView(), "24h")
            val reviewed = first.current
            val attempt = launch { first.decide(reviewed, allow = true) }
            attempt.join()
            assertTrue(attempt.isCancelled)
            for (card in listOf(first, copy)) {
                val ready = card.current
                assertTrue(card.isCurrent(ready))
                assertTrue(ready.canApprove && ready.canDeny)
                assertFalse(ready.canCheckStatus)
                assertNull(ready.error)
                assertEquals("24h", ready.duration)
                assertFalse(card.decide(reviewed, allow = true))
            }
            assertEquals(1, server.requestCount)
            assertTrue(copy.decide(copy.current, allow = false))
            assertEquals(ChatActionViewStatus.DENIED, first.current.view?.status)
            server.requireRequest("GET", readPath)
            assertEquals("deny", server.requireRequest("POST", writePath).jsonBody().str("choice"))
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun policyChangeDuringVerificationRequiresReviewEvenIfTheChoiceIsStillOffered() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(
                view(),
                view(durations = """["24h","7d"]"""),
                view(status = "approved"),
            )
            val verification = SuspendGate()
            val owner = model(transport) { verification.hold() }
            val first = owner.mount()
            val copy = owner.mount()
            first.selectDuration(first.awaitView(), "24h")
            val reviewed = copy.current
            val decision = async { first.decide(reviewed, allow = true) }
            completeOnExit(verification.release) {
                verification.started.await()
                owner.onChatChanges(ChatChanges(remoteDevices = true))
                assertFalse(copy.decide(copy.current, allow = false))
            }
            assertFalse(decision.await())
            assertEquals(ApprovalError.Changed, first.current.error)
            assertEquals(listOf("24h", "7d"), copy.current.durations)
            assertEquals("24h", first.current.duration)
            assertFalse(copy.decide(reviewed, allow = true))
            assertEquals(2, server.requestCount)
            assertTrue(copy.decide(copy.current, allow = true))
            repeat(2) { server.requireRequest("GET", readPath) }
            val body = server.requireRequest("POST", writePath).jsonBody()
            assertEquals("24h,7d", body.str("reviewedPolicy"))
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun connectorVerificationFailureKeepsTheRequestPendingWithoutWriting() = runTest {
        withMockApiTransport { server, transport ->
            for (type in listOf("connector.account", "connector.permission")) {
                server.enqueueJson(view(type = type))
                val owner = model(transport) { throw ApiFailure.Network(IOException()) }
                val first = owner.mount()
                val copy = owner.mount()
                first.selectDuration(first.awaitView(), "24h")
                assertFalse(first.decide(first.current, allow = true))
                assertTrue(copy.isCurrent(copy.current))
                assertTrue(copy.current.canApprove && copy.current.canDeny)
                assertEquals("24h", copy.current.duration)
                assertEquals(ApprovalError.VerificationFailed, copy.current.error)
                server.requireRequest("GET", readPath)
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun anUnchangedRefreshDuringVerificationStillAllowsOnePostAndBoundedReadback() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(view(), view())
            repeat(3) { server.enqueue(errorResponse("UNAVAILABLE", "Later", 503)) }
            server.enqueueJson(view())
            val verification = SuspendGate()
            var cancel = false
            val owner =
                model(transport) {
                    if (cancel) throw CancellationException("Dismissed")
                    verification.hold()
                }
            val card = owner.mount()
            card.selectDuration(card.awaitView(), "24h")
            val decision = async { card.decide(card.current, allow = true) }
            completeOnExit(verification.release) {
                verification.started.await()
                owner.onChatChanges(ChatChanges(resync = true))
            }
            assertFalse(decision.await())
            assertEquals(ApprovalError.Unconfirmed, card.current.error)
            cancel = true
            launch { card.decide(card.current, allow = true) }.join()
            assertEquals(ApprovalError.Unconfirmed, card.current.error)
            assertEquals("24h", card.current.duration)
            assertEquals(6_000L, currentTime)
            repeat(2) { server.requireRequest("GET", readPath) }
            server.requireRequest("POST", writePath)
            repeat(3) { server.requireRequest("GET", readPath) }
            assertEquals(6, server.requestCount)
        }
    }

    @Test
    fun losingAccessDuringVerificationCannotBeUndoneByItsCompletion() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(view())
            server.enqueue(errorResponse("FORBIDDEN", "Access lost", 403))
            server.enqueueJson(view(status = "denied"))
            val verification = SuspendGate()
            val owner = model(transport) { verification.hold() }
            val card = owner.mount()
            val reviewed = card.awaitView()
            val decision = async { card.decide(reviewed, allow = true) }
            completeOnExit(verification.release) {
                verification.started.await()
                owner.onChatChanges(ChatChanges(organization = true))
                card.state.first { it.error == ApprovalError.Unavailable }
            }
            assertFalse(decision.await())
            assertNull(card.current.view)
            assertFalse(card.decide(reviewed, allow = true))
            owner.onChatChanges(ChatChanges(resync = true))
            joinFixtureJobs(coroutineContext.job.children.toList())
            assertEquals(ChatActionViewStatus.DENIED, card.current.view?.status)
            repeat(3) { server.requireRequest("GET", readPath) }
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun leavingTheChatRetiresVerificationEvenIfTheRowStaysMounted() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(view(), view(status = "approved"))
            val original = SuspendGate()
            val replacement = SuspendGate()
            var verification = original
            val owner = model(transport) { verification.hold() }
            val card = owner.mount()
            card.selectDuration(card.awaitView(), "24h")
            val decision = async { card.decide(card.current, allow = true) }
            completeOnExit(replacement.release) {
                completeOnExit(original.release) {
                    original.started.await()
                    owner.discardSelections()
                    assertFalse(card.current.busy)
                    assertEquals("1h", card.current.duration)
                    verification = replacement
                    launch { assertTrue(card.decide(card.current, allow = true)) }
                    replacement.started.await()
                }
                assertFalse(decision.await())
                assertTrue(card.current.busy)
                assertEquals(1, server.requestCount)
            }
            assertEquals(ChatActionViewStatus.APPROVED, card.state.first { !it.busy }.view?.status)
            server.requireRequest("GET", readPath)
            assertEquals("1h", server.requireRequest("POST", writePath).jsonBody().str("duration"))
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun failedPolicyRefreshStopsTheGrantWithoutRecordingAnUnconfirmedDecision() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(view())
            repeat(3) { server.enqueue(errorResponse("UNAVAILABLE", "Later", 503)) }
            val verification = SuspendGate()
            val owner = model(transport) { verification.hold() }
            val card = owner.mount()
            val reviewed = card.awaitView()
            val decision = async { card.decide(reviewed, allow = true) }
            completeOnExit(verification.release) {
                verification.started.await()
                owner.onChatChanges(ChatChanges(remoteDevices = true))
            }
            assertFalse(decision.await())
            assertEquals(ApprovalError.RefreshFailed, card.current.error)
            assertTrue(card.isCurrent(card.current))
            assertFalse(card.decide(reviewed, allow = true))
            repeat(4) { server.requireRequest("GET", readPath) }
            assertEquals(4, server.requestCount)

            server.enqueueJson(view(), view(status = "approved"))
            owner.onChatChanges(ChatChanges(resync = true))
            assertTrue(card.decide(card.current, allow = true))
            server.requireRequest("GET", readPath)
            server.requireRequest("POST", writePath)
            assertEquals(6, server.requestCount)
        }
    }

    @Test
    fun confirmedDenialRetiresTheGrantButStillReportsSessionFailure() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(view(), view(status = "denied"))
            val verification = SuspendGate()
            val failure = httpError(401)
            val failures = mutableListOf<ApiFailure>()
            val owner =
                model(transport, onSessionFailure = { failures.add(it) }) {
                    verification.hold()
                    throw failure
                }
            val card = owner.mount()
            val reviewed = card.awaitView()
            val decision = async { card.decide(reviewed, allow = true) }
            completeOnExit(verification.release) {
                verification.started.await()
                owner.onChatChanges(ChatChanges(resync = true))
                card.state.first { it.view?.status == ChatActionViewStatus.DENIED }
            }
            assertFalse(decision.await())
            assertSame(failure, failures.single())
            assertEquals(ChatActionViewStatus.DENIED, card.current.view?.status)
            repeat(2) { server.requireRequest("GET", readPath) }
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun sessionFailureDuringVerificationRetiresAnOutstandingRefreshImmediately() = runTest {
        val refresh = SuspendGate()
        val identity = SuspendGate()
        withMockApiTransport(onSecondToken(refresh::hold)) { server, transport ->
            server.enqueueJson(view(), view())
            val failures = mutableListOf<ApiFailure>()
            val owner =
                model(transport, onSessionFailure = { failures.add(it) }) {
                    identity.hold()
                    throw ApiFailure.Unauthenticated()
                }
            val card = owner.mount()
            val reviewed = card.awaitView()
            val decision = async { card.decide(reviewed, allow = true) }
            completeOnExit(refresh.release) {
                completeOnExit(identity.release) {
                    identity.started.await()
                    owner.onChatChanges(ChatChanges(organization = true))
                    refresh.started.await()
                }
                runCurrent()
                assertNull(card.current.view)
                assertFalse(card.current.canInteract)
                assertTrue(failures.single() is ApiFailure.Unauthenticated)
            }
            assertFalse(decision.await())
            joinFixtureJobs(coroutineContext.job.children.toList())
            assertNull(card.current.view)
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun retiringDuringVerificationDoesNotSubmitOrReconcileTheOldAction() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(view(), view(action = other, status = "cancelled"))
            val verification = SuspendGate()
            val workspace = Job()
            val first =
                CoroutineScope(coroutineContext + workspace)
                    .model(transport) { verification.hold() }
                    .mount()
            val reviewed = first.awaitView()
            val submission = launch { first.decide(reviewed, allow = true) }
            verification.started.await()
            workspace.cancelAndJoin()
            submission.join()
            assertFalse(first.current.busy)
            assertNull(first.current.error)
            assertFalse(first.decide(reviewed, allow = false))
            val next = model(transport).mount(other)
            assertEquals(ChatActionViewStatus.CANCELLED, next.awaitView().view?.status)
            server.requireRequest("GET", readPath)
            server.requireRequest("GET", "/api/chat/actions/$other?details=grouped")
            assertEquals(2, server.requestCount)
        }
    }
}
