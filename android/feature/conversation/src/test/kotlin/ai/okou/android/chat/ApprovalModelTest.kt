package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.ChatActionViewStatus
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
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

    private fun model(
        transport: ApiTransport,
        verify: suspend () -> Unit = { error("Unexpected verification") },
    ) = ApprovalModel(ApprovalService(transport, verify), id, thread)

    @Test
    fun onlyMatchingActionsAndCompatibleThreadsCanBeReviewed() = runTest {
        withMockApiTransport { server, transport ->
            server.enqueueJson(view(action = other), view(source = other), view(source = null))
            val model = model(transport)
            repeat(2) {
                model.refresh()
                assertEquals(ApprovalError.Unavailable, model.state.value.error)
                assertNull(model.state.value.view)
            }
            model.refresh()
            assertTrue(model.state.value.canApprove)
            assertNull(model.state.value.error)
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
            val model = model(transport) { verification.hold() }
            model.refresh()
            assertEquals("1h", model.state.value.duration)
            model.selectDuration("24h")
            val first = model.state.value
            model.refresh()
            assertEquals("24h", model.state.value.duration)
            assertFalse(model.decide(first, allow = false))
            val reviewed = model.state.value
            val decision = async { model.decide(reviewed, allow = true) }
            completeOnExit(verification.release) {
                verification.started.await()
                assertTrue(model.state.value.busy)
                assertFalse(model.decide(reviewed, allow = false))
                model.refresh()
                assertEquals(2, server.requestCount)
            }
            assertTrue(decision.await())
            assertEquals(ChatActionViewStatus.APPROVED, model.state.value.view?.status)
            assertFalse(model.state.value.busy)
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
            val model = model(transport)
            model.refresh()
            val reviewed = model.state.value
            assertTrue(model.decide(reviewed, allow = false))
            model.refresh()
            assertFalse(model.decide(reviewed, allow = true))
            val receipt = requireNotNull(model.state.value.view)
            assertEquals(ChatActionViewStatus.DENIED, receipt.status)
            assertTrue(receipt.continued)
            assertNull(model.state.value.pending)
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
            val model = model(transport) {}
            model.refresh()
            model.selectDuration("24h")
            val refresh = launch { model.refresh() }
            resume.run {
                resume.await()
                assertFalse(model.decide(model.state.value, allow = true))
            }
            refresh.join()
            val state = model.state.value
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
            val model = model(transport)
            model.refresh()
            model.decide(model.state.value, allow = false)
            val state = model.state.value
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
            val model = model(transport)
            model.refresh()
            assertFalse(model.decide(model.state.value, allow = false))
            assertNull(model.state.value.view)
            assertEquals(ApprovalError.Unavailable, model.state.value.error)
            model.refresh()
            assertEquals(ChatActionViewStatus.EXPIRED, model.state.value.view?.status)
        }
    }

    @Test
    fun connectorVerificationFailureKeepsTheRequestPendingWithoutWriting() = runTest {
        withMockApiTransport { server, transport ->
            for (type in listOf("connector.account", "connector.permission")) {
                server.enqueueJson(view(type = type), view(type = type))
                val model = model(transport) { error("Identity check failed") }
                model.refresh()
                assertFalse(model.decide(model.state.value, allow = true))
                assertTrue(model.state.value.canApprove)
                assertEquals(ApprovalError.Failed, model.state.value.error)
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
            val first = ApprovalModel(service, id, thread)
            first.refresh()
            val submission = launch { first.decide(first.state.value, allow = true) }
            verification.started.await()
            submission.cancelAndJoin()
            assertFalse(first.state.value.busy)
            assertNull(first.state.value.error)
            val next = ApprovalModel(service, other, thread)
            next.refresh()
            assertEquals(ChatActionViewStatus.CANCELLED, next.state.value.view?.status)
            server.requireRequest("GET", readPath)
            server.requireRequest("GET", "/api/chat/actions/$other?details=grouped")
            assertEquals(2, server.requestCount)
        }
    }
}
