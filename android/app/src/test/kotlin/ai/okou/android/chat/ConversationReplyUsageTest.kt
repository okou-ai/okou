package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.R
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.SettledRunUsage
import ai.okou.android.api.generated.SettledRunUsageBreakdownItem
import ai.okou.android.api.generated.SettledRunUsageBreakdownItemProvidersItem
import ai.okou.android.historyEventWire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConversationReplyUsageTest {
    @Test
    fun oneHintedFooterPerRunFollowsSteerFailureAndStoppedStatus() {
        val stoppedRun = "stopped-run"
        val failedRun = "failed-run"
        fun row(seq: Long, type: String, run: String? = HISTORY_RUN, revoke: String? = null) =
            HistoryEvent.decode(
                historyEventWire(
                    id = "event-$seq",
                    seq = seq,
                    type = type,
                    payload =
                        if (type == "output.message") """{"content":"Reply $seq"}""" else "null",
                    run = run,
                    revoke = revoke,
                ),
            )
        val rows =
            listOf(
                row(1, "input.prompt"),
                row(2, "output.message"),
                row(3, "input.prompt"),
                row(4, "output.message"),
                row(5, "run.completed"),
                row(6, "usage.recorded"),
                row(7, "usage.recorded"),
                row(8, "control.revoke", run = null, revoke = "event-7"),
                row(9, "input.prompt", failedRun),
                row(10, "run.failed", failedRun),
                row(11, "usage.recorded", failedRun),
                row(12, "input.prompt", stoppedRun),
                row(13, "output.message", stoppedRun),
                row(14, "control.interrupt", stoppedRun),
                row(15, "run.cancelled", stoppedRun),
                row(16, "usage.recorded", stoppedRun),
                row(17, "output.message", "without-hint"),
            )
        val transcript =
            projectHistory(HistoryCheckpoint(CHAT_PERSONAL, rows, HistoryCursor("event-17", 17)))
        assertEquals(
            mapOf(HISTORY_RUN to "event-6", failedRun to "event-11", stoppedRun to "event-16"),
            transcript.usageHints,
        )
        val turns = conversationTurns(transcript.messages, transcript.liveRunIds.toSet())
        assertEquals(
            mapOf("event-4" to HISTORY_RUN, "event-10" to failedRun, "event-14" to stoppedRun),
            runUsageAnchors(turns.messages.asReversed(), transcript.usageHints),
        )
        val stopped = turns.messages.first { it.key == "event-14" }
        assertEquals("event-13", stopped.replyTarget?.message?.id)
        assertNull(turns.messages.first { it.key == "event-10" }.replyTarget)
    }

    @Test
    fun displaysRecordedModelNamesAndGroupsProviderAndCapabilityAliases() {
        fun provider(id: String, credits: Long, name: String? = null) =
            SettledRunUsageBreakdownItemProvidersItem(id, name, credits)
        fun kind(kind: String, vararg providers: SettledRunUsageBreakdownItemProvidersItem) =
            SettledRunUsageBreakdownItem(kind, providers.sumOf { it.credits }, providers.toList())
        val usage =
            SettledRunUsage(
                CanonicalInteger1,
                48,
                "settled",
                listOf(
                    kind("model/auto/tokens.input", provider("ledger", 7)),
                    kind("model/@preset/codex/tokens.output", provider("ledger", 3)),
                    kind("model", provider("retired", 12, "Retired model")),
                    kind(
                        "model/vendor/historical/tokens.output",
                        provider("ledger", 5, "Retired model"),
                    ),
                    kind("web-search", provider("provider-a", 3)),
                    kind("finance/vendor", provider("provider-b", 2)),
                    kind("image/google/nano-banana-2-lite/output_image", provider("ledger", 9)),
                    kind("video/dreamina-seedance-2-5-260628/output_video", provider("ledger", 7)),
                    kind("video/fal-ai/bytedance/custom-video/output_video", provider("ledger", 4)),
                    kind("model", provider("vendor/blank-name", 6, "   ")),
                ),
            )
        assertEquals(
            listOf(
                CreditUsageRow(CreditUsageLabel.Resource(R.string.app_name), 10),
                CreditUsageRow(CreditUsageLabel.Name("Retired model"), 17),
                CreditUsageRow(
                    CreditUsageLabel.Resource(R.string.conversation_usage_data_search),
                    5,
                ),
                CreditUsageRow(CreditUsageLabel.Name("Nano Banana 2 Lite"), 9),
                CreditUsageRow(CreditUsageLabel.Name("Seedance 2.5"), 7),
                CreditUsageRow(CreditUsageLabel.Name("Bytedance Custom Video"), 4),
                CreditUsageRow(CreditUsageLabel.Name("vendor/blank-name"), 6),
            ),
            creditUsageRows(usage),
        )
    }
}
