package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.R
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.SettledRunUsage
import ai.okou.android.api.generated.SettledRunUsageBreakdownItem
import ai.okou.android.api.generated.SettledRunUsageBreakdownItemProvidersItem
import ai.okou.android.core.ui.R as UiR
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
            setOf(HISTORY_RUN, failedRun, stoppedRun),
            transcript.terminatedRunIds,
        )
        val turns = conversationTurns(transcript.messages, transcript.liveRunIds.toSet())
        assertEquals(
            mapOf("event-4" to HISTORY_RUN, "event-10" to failedRun, "event-14" to stoppedRun),
            runUsageAnchors(turns.messages.asReversed(), transcript.terminatedRunIds),
        )
        val stopped = turns.messages.first { it.key == "event-14" }
        assertEquals("event-13", stopped.turnActions?.reply?.message?.id)
        assertNull(turns.messages.first { it.key == "event-10" }.turnActions?.reply)
    }

    @Test
    fun runUsageAnchorsFollowsTextlessAndSteeredEmptyCompletions() {
        val steeredRun = "steered-empty-run"
        val promptlessRun = "promptless-empty-run"
        fun row(seq: Long, type: String, run: String? = steeredRun) =
            HistoryEvent.decode(
                historyEventWire(
                    id = "event-$seq",
                    seq = seq,
                    type = type,
                    payload =
                        when (type) {
                            "input.prompt" ->
                                """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Prompt $seq"}]}}"""
                            "output.message" -> """{"content":"Reply $seq"}"""
                            else -> "null"
                        },
                    run = run,
                ),
            )
        val steeredTranscript =
            projectHistory(
                HistoryCheckpoint(
                    CHAT_PERSONAL,
                    listOf(
                        row(1, "input.prompt"),
                        row(2, "output.message"),
                        row(3, "input.prompt"),
                        row(4, "run.completed"),
                    ),
                    HistoryCursor("event-4", 4),
                ),
            )
        val steeredTurns =
            conversationTurns(steeredTranscript.messages, steeredTranscript.liveRunIds.toSet())
        val steeredTimeline =
            conversationTimeline(
                content = steeredTurns.messages,
                activity = null,
                activeMessage = null,
                replying = false,
                completion = steeredTurns.completion,
                summarizeRun = null,
                nextModelNotice = null,
            )
        assertEquals(
            mapOf("event-3" to steeredRun),
            runUsageAnchors(steeredTimeline, steeredTranscript.terminatedRunIds),
        )

        // Once a later turn starts, the ended textless steer keeps its run-usage anchor while
        // intermediate bare same-run steers remain free of actions.
        val laterRun = "later-run"
        val supersededTranscript =
            projectHistory(
                HistoryCheckpoint(
                    CHAT_PERSONAL,
                    listOf(
                        row(1, "input.prompt"),
                        row(2, "output.message"),
                        row(3, "input.prompt"),
                        row(4, "run.completed"),
                        row(5, "input.prompt", laterRun),
                        row(6, "input.prompt", laterRun),
                        row(7, "output.message", laterRun),
                        row(8, "run.completed", laterRun),
                    ),
                    HistoryCursor("event-8", 8),
                ),
            )
        val supersededTurns =
            conversationTurns(
                supersededTranscript.messages,
                supersededTranscript.liveRunIds.toSet(),
            )
        val supersededTimeline =
            conversationTimeline(
                content = supersededTurns.messages,
                activity = null,
                activeMessage = null,
                replying = false,
                completion = supersededTurns.completion,
                summarizeRun = null,
                nextModelNotice = null,
            )
        assertEquals(
            mapOf("event-7" to laterRun, "event-3" to steeredRun),
            runUsageAnchors(supersededTimeline, supersededTranscript.terminatedRunIds),
        )

        val midHistoryEmptyRun = "mid-history-empty-run"
        val midHistoryTranscript =
            projectHistory(
                HistoryCheckpoint(
                    CHAT_PERSONAL,
                    listOf(
                        row(1, "input.prompt", midHistoryEmptyRun),
                        row(2, "run.completed", midHistoryEmptyRun),
                        row(3, "input.prompt", laterRun),
                        row(4, "output.message", laterRun),
                        row(5, "run.completed", laterRun),
                    ),
                    HistoryCursor("event-5", 5),
                ),
            )
        val midHistoryTurns =
            conversationTurns(
                midHistoryTranscript.messages,
                midHistoryTranscript.liveRunIds.toSet(),
            )
        val midHistoryTimeline =
            conversationTimeline(
                content = midHistoryTurns.messages,
                activity = null,
                activeMessage = null,
                replying = false,
                completion = midHistoryTurns.completion,
                summarizeRun = null,
                nextModelNotice = null,
            )
        assertEquals(
            mapOf("event-4" to laterRun, "event-1" to midHistoryEmptyRun),
            runUsageAnchors(midHistoryTimeline, midHistoryTranscript.terminatedRunIds),
        )

        val promptlessTranscript =
            projectHistory(
                HistoryCheckpoint(
                    CHAT_PERSONAL,
                    listOf(row(1, "run.completed", promptlessRun)),
                    HistoryCursor("event-1", 1),
                ),
            )
        val promptlessTurns =
            conversationTurns(
                promptlessTranscript.messages,
                promptlessTranscript.liveRunIds.toSet(),
            )
        val promptlessTimeline =
            conversationTimeline(
                content = promptlessTurns.messages,
                activity = null,
                activeMessage = null,
                replying = false,
                completion = promptlessTurns.completion,
                summarizeRun = null,
                nextModelNotice = null,
            )
        assertEquals(
            mapOf(ConversationCompletionKey to promptlessRun),
            runUsageAnchors(promptlessTimeline, promptlessTranscript.terminatedRunIds),
        )
    }

    @Test
    fun runUsageAnchorsSkipsLiveActivityRowsAndResolvesAcrossTimelineRowTypes() {
        val activeRow =
            ConversationActivityRow(
                label = R.string.conversation_processing,
                showHeader = true,
                runId = "live-run",
                modelNotice = null,
            )
        val completionRow =
            ConversationCompletion(
                anchorKey = null,
                completedAtMillis = 123L,
                turnActions = ConversationTurnActions(runId = "done-run"),
            )
        val laggingActivityRow =
            ConversationActivityRow(
                label = R.string.conversation_processing,
                showHeader = true,
                runId = "done-run",
                modelNotice = null,
            )
        assertEquals(
            mapOf(ConversationCompletionKey to "done-run"),
            runUsageAnchors(listOf(activeRow, completionRow), setOf("done-run")),
        )
        assertEquals(
            mapOf(ConversationCompletionKey to "done-run"),
            runUsageAnchors(listOf(laggingActivityRow, completionRow), setOf("done-run")),
        )

        val activeActions =
            resolveTurnActions(
                row = activeRow,
                transcript = null,
                usageAnchors = emptyMap(),
                usageResults = emptyMap(),
                debugRunLinksEnabled = true,
                shareSelectionActive = false,
                canShareReply = true,
                canForkReply = true,
            )
        assertEquals("live-run", activeActions?.activeDebugRunId)
        assertEquals(true, activeActions?.isVisible)

        val hiddenActiveActions =
            resolveTurnActions(
                row = activeRow,
                transcript = null,
                usageAnchors = emptyMap(),
                usageResults = emptyMap(),
                debugRunLinksEnabled = false,
                shareSelectionActive = false,
                canShareReply = true,
                canForkReply = true,
            )
        assertEquals(false, hiddenActiveActions?.isVisible)

        val emptyUsage = RunUsageResult(0, null)
        val emptyUsageCompletion =
            resolveTurnActions(
                row = completionRow,
                transcript = null,
                usageAnchors = mapOf(ConversationCompletionKey to "done-run"),
                usageResults = mapOf("done-run" to emptyUsage),
                debugRunLinksEnabled = false,
                shareSelectionActive = false,
                canShareReply = false,
                canForkReply = false,
            )
        assertEquals("done-run", emptyUsageCompletion?.usageRunId)
        assertEquals(false, emptyUsageCompletion?.isVisible)

        assertNull(
            resolveTurnActions(
                row = completionRow,
                transcript = null,
                usageAnchors = mapOf(ConversationCompletionKey to "done-run"),
                usageResults = emptyMap(),
                debugRunLinksEnabled = true,
                shareSelectionActive = true,
                canShareReply = true,
                canForkReply = true,
            ),
        )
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
                CreditUsageRow(CreditUsageLabel.Resource(UiR.string.app_name), 10),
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
