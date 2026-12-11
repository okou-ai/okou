package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ComposerApiFixture
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.auth.CanonicalWorkspaceSession
import ai.okou.android.jsonResponse
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test

class ChatActionContinuationTest {
    @Test
    fun missingReceiptAfterRenewalResendsTheSameInput() = runTest {
        ComposerApiFixture().use { api ->
            val tokens =
                object : WorkspaceTokenProvider {
                    private var current = "original-token"

                    override suspend fun token() = current

                    override suspend fun renew(rejectedToken: String): String {
                        assertEquals("original-token", rejectedToken)
                        current = "renewed-token"
                        return current
                    }
                }
            val respond = api.chats.commandResponse
            val expired = AtomicBoolean(false)
            api.chats.commandResponse = { request ->
                if (
                    request.getHeader("Authorization") == "Bearer original-token" &&
                        (request.method == "POST" || expired.get())
                ) {
                    expired.set(true)
                    MockResponse().setResponseCode(401)
                } else respond(request)
            }
            CanonicalWorkspaceSession(api.identity, tokens, { error("No images expected") }).use {
                val id = "11111111-1111-4111-8111-111111111111"
                val sort = "22222222-2222-4222-8222-222222222222"
                assertEquals(
                    FollowupDelivery.Sent,
                    ChatActionContinuation(it).sendIfAllowed(CHAT_PERSONAL, id, "Continue", sort) {
                        true
                    },
                )
                val server = api.chats.server
                assertEquals(5, server.requestCount)
                val requests = List(5) { server.takeRequest() }
                assertEquals(
                    listOf("GET", "POST", "GET", "GET", "POST"),
                    requests.map { it.method },
                )
                assertEquals(
                    List(3) { "Bearer original-token" } + List(2) { "Bearer renewed-token" },
                    requests.map { it.getHeader("Authorization") },
                )
                assertEquals(requests[1].body.readUtf8(), requests[4].body.readUtf8())
                assertEquals(setOf(id), api.inputs.keys)
                assertEquals(
                    sort,
                    api.inputs.getValue(id).getValue("chatThreadSortEventId").jsonPrimitive.content,
                )
            }
        }
    }

    @Test
    fun recordedReceiptAfterUnauthorizedSettlesWithoutResending() = runTest {
        ComposerApiFixture().use { api ->
            val respond = api.chats.commandResponse
            val posts = AtomicInteger()
            api.chats.commandResponse = { request ->
                if (request.method == "POST") {
                    posts.incrementAndGet()
                    respond(request)?.setResponseCode(401)
                } else respond(request)
            }
            assertEquals(
                FollowupDelivery.Sent,
                ChatActionContinuation(api.service).sendIfAllowed(
                    CHAT_PERSONAL,
                    BANK_ACCOUNT,
                    "Continue",
                ) {
                    true
                },
            )
            assertEquals(1, posts.get())
            assertEquals(setOf(BANK_ACCOUNT), api.inputs.keys)
        }
    }

    @Test
    fun unauthorizedRecoveryStopsWhenThePrerequisiteExpires() = runTest {
        ComposerApiFixture().use { api ->
            val respond = api.chats.commandResponse
            val posts = AtomicInteger()
            api.chats.commandResponse = { request ->
                if (request.method == "POST") {
                    posts.incrementAndGet()
                    MockResponse().setResponseCode(401)
                } else respond(request)
            }
            val visible = VisibleConversationCards<String>()
            visible.enter("card")
            assertEquals(
                FollowupDelivery.PrerequisiteLost,
                ChatActionContinuation(api.service).sendAutomatically(
                    CHAT_PERSONAL,
                    BANK_ACCOUNT,
                    "Continue",
                    visible,
                    "card",
                    recheck = false,
                ) {
                    posts.get() == 0
                },
            )
            assertEquals(1, posts.get())
            assertTrue(api.inputs.isEmpty())
        }
    }

    @Test
    fun unauthorizedRecoveryResendsAtMostOnceAndDoesNotReplayOtherRejections() = runTest {
        for ((status, expectedPosts) in listOf(401 to 2, 403 to 1)) {
            ComposerApiFixture().use { api ->
                val respond = api.chats.commandResponse
                val posts = AtomicInteger()
                api.chats.commandResponse = { request ->
                    if (request.method == "POST") {
                        posts.incrementAndGet()
                        MockResponse().setResponseCode(status)
                    } else respond(request)
                }
                assertEquals(
                    FollowupDelivery.Unconfirmed,
                    ChatActionContinuation(api.service).sendIfAllowed(
                        CHAT_PERSONAL,
                        BANK_ACCOUNT,
                        "Continue",
                    ) {
                        true
                    },
                )
                assertEquals(expectedPosts, posts.get())
                assertTrue(api.inputs.isEmpty())
            }
        }
    }

    @Test
    fun separateIdsSurviveAnAmbiguousReceiptAndDefaultCallersKeepTheirIdentity() = runTest {
        ComposerApiFixture().use { api ->
            val continuation = ChatActionContinuation(api.service)
            val id = "11111111-1111-4111-8111-111111111111"
            val sort = "22222222-2222-4222-8222-222222222222"
            api.disconnectSend = true
            assertEquals(
                FollowupDelivery.Sent,
                continuation.sendIfAllowed(CHAT_PERSONAL, id, "Continue", sort) { true },
            )
            assertEquals(
                sort,
                api.inputs.getValue(id).getValue("chatThreadSortEventId").jsonPrimitive.content,
            )
            assertEquals(
                FollowupDelivery.Sent,
                continuation.sendIfAllowed(CHAT_PERSONAL, id, "Continue", sort) { false },
            )
            assertEquals(1, api.requests.count { it.method == "POST" })
            api.disconnectSend = false
            assertEquals(
                FollowupDelivery.Sent,
                continuation.sendIfAllowed(CHAT_PERSONAL, sort, "Continue") { true },
            )
            assertEquals(
                sort,
                api.inputs.getValue(sort).getValue("chatThreadSortEventId").jsonPrimitive.content,
            )
        }
    }

    @Test
    fun lostPrerequisitesNeverDispatchANewInput() = runTest {
        ComposerApiFixture().use { api ->
            assertEquals(
                FollowupDelivery.PrerequisiteLost,
                ChatActionContinuation(api.service).sendIfAllowed(
                    CHAT_PERSONAL,
                    BANK_ACCOUNT,
                    "Continue",
                    BANK_SESSION,
                ) {
                    false
                },
            )
            assertTrue(api.inputs.isEmpty())
        }
    }

    @Test
    fun automaticRetryPreservesSeparateSortEventId() = runTest {
        ComposerApiFixture().use { api ->
            val continuation = ChatActionContinuation(api.service)
            val visible = VisibleConversationCards<String>()
            visible.enter("card")
            val id = "33333333-3333-4333-8333-333333333333"
            val sort = "44444444-4444-4444-8444-444444444444"
            val previous = api.chats.commandResponse
            var posts = 0
            api.chats.commandResponse = { request ->
                if (
                    request.method == "POST" &&
                        request.requestUrl?.encodedPath == "/api/chat/events" &&
                        ++posts == 1
                ) {
                    jsonResponse("""{"error":{"code":"UNAVAILABLE","message":"Retry"}}""")
                        .setResponseCode(503)
                } else {
                    previous(request)
                }
            }
            assertEquals(
                FollowupDelivery.Sent,
                continuation.sendAutomatically(
                    CHAT_PERSONAL,
                    id,
                    "Continue",
                    visible,
                    "card",
                    recheck = true,
                    sortEventId = sort,
                ) {
                    true
                },
            )
            assertEquals(2, posts)
            assertEquals(
                sort,
                api.inputs.getValue(id).getValue("chatThreadSortEventId").jsonPrimitive.content,
            )
            assertEquals(1, api.inputs.size)
        }
    }
}
