package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.HistoryBlockKind.*
import ai.okou.android.chat.HistoryExecution.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class HistoryProjectionTest {
    private val nextRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"

    @Test
    fun searchTargetsTheDeliveredMessageWhenAnEarlierPromptIsStillQueued() {
        val delivered = input("delivered", 2)
        val history = projectEvents(input("queued", 1, null), delivered)
        assertNull(history.searchMessage(1))
        assertEquals(delivered.id, history.searchMessage(2)?.id)
    }

    @Test
    fun runFailureReasonsIncludingFutureTokensSurviveHistory() {
        for (reason in
            listOf(
                "provider_request_timeout",
                "provider_bad_request",
                "account_verification_required",
                "google_account_verification_required",
                "provider_model_restricted",
                "guest_memory_oom_killed",
                "future_reason",
            )) {
            val row = HistoryEvent.decode(failedEventWire(reason))
            assertEquals(reason, reason, projectEvents(row).messages.single().failureReason)
        }
    }

    @Test
    fun sandboxAndRequestFailuresRetryWithoutInventingAccountOrResetHints() {
        for (reason in
            listOf(
                "guest_memory_oom_killed",
                "sandbox_dns_readiness_failed",
                "provider_request_timeout",
            )) {
            val recovery =
                classifyFailure(AssistantFailure.Run("failed", reason), RecoveryFramework.Codex)
            assertEquals(reason, FailureKind.Retryable, recovery.kind)
            assertTrue(reason, recovery.canContinue)
            assertEquals(reason, reason == "provider_request_timeout", recovery.canChangeModel)
            assertNull(reason, recovery.framework)
            assertNull(reason, recovery.limit)
        }
    }

    @Test
    fun aLateTerminalFromAnOlderRunDoesNotReplaceTheLatestTurnOutcome() {
        val result =
            projectEvents(
                input("older", 1),
                input("newer", 2, nextRun),
                ev("failed-newer", 3, "run.failed", nextRun),
                ev("completed-older", 4, "run.completed"),
            )
        assertEquals("run.failed", result.messages.last().status)
        assertEquals(Failed, result.execution)
    }

    private fun textPart(text: String) = """{"type":"text","text":${JsonPrimitive(text)}}"""

    private fun userPayload(vararg parts: String) =
        """{"userMessage":{"version":1,"parts":[${parts.joinToString(",")}]}}"""

    private fun ev(
        id: String,
        seq: Long,
        type: String,
        run: String? = HISTORY_RUN,
        payload: String = "null",
        revoke: String? = null,
    ) = testHistoryEvent(id, seq, type = type, run = run, payload = payload, revoke = revoke)

    private fun input(id: String, seq: Long, run: String? = HISTORY_RUN) =
        ev(id, seq, "input.prompt", run, userPayload(textPart(id)))
}
