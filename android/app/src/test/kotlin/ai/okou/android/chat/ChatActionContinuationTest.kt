package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.api.httpError
import ai.okou.android.chat.FollowupDelivery as Delivery
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatActionContinuationTest {
    @Test
    fun recordedMatchesThreadIdCaseInsensitivelyAndLowercasedReceiptKeys() =
        runComposerApiTest { api ->
            val mixedActionId = "AAAAAAAA-BBBB-4CCC-8DDD-EEEEEEEEEEEE"
            val history =
                MutableStateFlow(
                    historyWithInput(CHAT_PERSONAL.uppercase(), mixedActionId.lowercase()),
                )
            val continuation = ChatActionContinuation(api.service, history)
            assertEquals(Delivery.Sent, continuation.recorded(CHAT_PERSONAL, mixedActionId))
        }

    private val questionForm =
        elicitationFixtureRequest(
            """"name":{"type":"string","title":"Display name"}""",
            """"name"""",
        )

    private suspend fun ActionCardModelEnv<ElicitationActionModel>.card(
        r: ElicitationActionRequest = questionForm,
    ) = model.observe(r).first()

    private fun runWithElicitationModel(
        block: suspend ActionCardModelEnv<ElicitationActionModel>.() -> Unit,
    ) = runElicitationModel(key = "elicitation-status", onSessionFailure = null, block = block)

    @Test
    fun observeInputSessionFailureForwardsWithoutUnlockingControls() = runWithElicitationModel {
        api.observe = { _, _ -> throw httpError(401) }
        activateReady(questionForm)
        assertEquals(1, sessionFailures.size)
        assertEquals(ElicitationReadStatus.Loading, card().readStatus)
        assertFalse(model.open(questionForm))
    }
}
