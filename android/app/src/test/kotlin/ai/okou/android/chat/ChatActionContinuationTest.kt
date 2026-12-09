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
}
