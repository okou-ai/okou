package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ComposerApiFixture
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ChatActionContinuationTest {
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
                    ai.okou.android
                        .jsonResponse("""{"error":{"code":"UNAVAILABLE","message":"Retry"}}""")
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
