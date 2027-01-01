package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.ChatActionViewStatus
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test

class ApprovalModelTest {
    private val id = "a8c6b33e-1b2c-41c3-8b45-3fc523c23441"
    private val thread = "10000000-0000-7000-8000-000000000001"
    private val other = "32000000-0000-7000-8000-000000000002"
    private val readPath = "/api/chat/actions/$id?details=grouped"
    private val writePath = "/api/chat/actions/$id/decision"

    private fun view(
        action: String = id,
        source: String? = thread,
        type: String = "remote.access",
        status: String = "pending",
        continued: Boolean = false,
        durations: String = """["1h","24h"]""",
    ) =
        """{"schemaVersion":1,"actionId":"$action","threadId":${JsonPrimitive(source)},
        "request":{"actionType":"$type"},"status":"$status","continued":$continued,
        "dialog":{"title":"Review access","description":"Check this device","details":[],
        "reviewRequired":true,"actions":[{"id":"approve","durations":$durations},{"id":"deny"}]}}"""

    private fun CoroutineScope.model(
        transport: ApiTransport,
        verify: suspend () -> Unit = { error("Unexpected verification") },
    ) = ApprovalModel(ApprovalService(transport, verify), this)

    private fun ApprovalModel.mount(action: String = id, source: String? = thread) =
        Card(action, source).apply {
            mount()
            resume()
        }

    private suspend fun ApprovalModel.Card.awaitView() = state.first { it.view != null }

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
                copy.refresh()
                copy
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
    fun losingAccessRetiresTheSelectionAndThePreviouslyReviewedDecision() = runTest {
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
            server.enqueue("{}".toJsonResponse(503))
            server.enqueueJson(view())
            val card = model(transport).mount()
            card.selectDuration(card.awaitView(), "24h")
            val prior = card.current
            assertEquals("24h", prior.duration)
            card.refresh()
            val lost = card.state.first { it.error == ApprovalError.AccessLost }
            assertNull(lost.view)
            checkingAccess = true
            card.refresh()
            completeOnExit(recheck.release) {
                recheck.started.await()
                assertEquals(ApprovalError.AccessLost, card.current.error)
            }
            joinFixtureJobs(coroutineContext.job.children.toList())
            assertEquals(ApprovalError.AccessLost, card.current.error)
            assertNull(card.current.view)
            assertFalse(card.decide(prior, allow = false))
            card.refresh()
            assertEquals("1h", card.awaitView().duration)
            assertFalse(card.decide(prior, allow = false))
            repeat(4) { server.requireRequest("GET", readPath) }
            assertEquals(4, server.requestCount)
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
    fun lateResumeCannotRestoreOptionsAfterAConflictReadback() = runTest {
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
            card.refresh()
            resume.run {
                resume.await()
                assertFalse(card.decide(card.current, allow = true))
            }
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
            server.enqueueJson(
                view(),
                view(action = other, status = "denied"),
                view(source = other, status = "denied"),
                view(status = "expired"),
            )
            val card = model(transport).mount()
            card.awaitView()
            assertFalse(card.decide(card.current, allow = false))
            assertNull(card.current.view)
            assertEquals(ApprovalError.Unavailable, card.current.error)
            card.refresh()
            assertEquals(ChatActionViewStatus.EXPIRED, card.awaitView().view?.status)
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
            assertEquals(ApprovalError.Failed, card.current.error)
            assertNotNull(card.current.pending)
            assertFalse(card.decide(reviewed, allow = true))
            server.requireRequest("GET", readPath)
            server.requireRequest("POST", writePath)
            server.requireRequest("GET", readPath)
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun connectorVerificationFailureKeepsTheRequestPendingWithoutWriting() = runTest {
        withMockApiTransport { server, transport ->
            for (type in listOf("connector.account", "connector.permission")) {
                server.enqueueJson(view(type = type), view(type = type))
                val card = model(transport) { error("Identity check failed") }.mount()
                card.awaitView()
                assertFalse(card.decide(card.current, allow = true))
                assertTrue(card.current.canApprove)
                assertEquals(ApprovalError.Failed, card.current.error)
                repeat(2) { server.requireRequest("GET", readPath) }
            }
        }
    }

    @Test
    fun retiringDuringVerificationDoesNotSubmitOrReconcileTheOldAction() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(view(), view(action = other, status = "cancelled"))
            val verification = SuspendGate()
            val service = ApprovalService(transport) { verification.hold() }
            val workspace = Job()
            val first = ApprovalModel(service, CoroutineScope(coroutineContext + workspace)).mount()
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
