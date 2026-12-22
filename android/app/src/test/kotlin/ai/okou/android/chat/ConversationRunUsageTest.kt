package ai.okou.android.chat

import ai.okou.android.HISTORY_RUN
import ai.okou.android.R
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ApiHeaders.CHAT_THREAD_USAGE_RUN_LIMIT
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.SettledRunUsage
import ai.okou.android.api.generated.SettledRunUsageBreakdownItem
import ai.okou.android.api.generated.SettledRunUsageBreakdownItemProvidersItem
import ai.okou.android.historyEventWire
import ai.okou.android.settings.CreditUsageDisplayLabel
import ai.okou.android.settings.CreditUsageManagedLabel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationRunUsageTest {
    @Test
    fun unrelatedChangesDoNotStartReadsOrSetRevisionsForUnopenedChats() = runTest {
        val reads = mutableListOf<String>()
        val store = usageStore { thread, _ ->
            reads += thread
            emptyMap()
        }

        store.invalidate()
        val initial = showRun(store, "selected")
        repeat(1_000) { store.invalidate("other-$it") }
        runCurrent()
        assertEquals(listOf("selected"), reads)
        assertEquals(initial.revision, showRun(store, "other-0").revision)
        assertEquals(initial.revision, showRun(store, "other-999").revision)
        store.close()
    }

    @Test
    fun targetedChangesExpireWithEvictedRunsButRefreshRetainedEmptyResults() = runTest {
        var settled = false
        val reads = mutableListOf<String>()
        val store = usageStore { thread, _ ->
            reads += thread
            if (settled) mapOf("run" to usage(42)) else emptyMap()
        }
        val viewport = Any()

        val chats = (1..2 * CHAT_THREAD_USAGE_RUN_LIMIT + 50).map { "chat-$it" }
        for (chat in chats) {
            showRun(store, chat, viewport)
            store.hide(viewport)
            store.invalidate(chat)
        }
        runCurrent()
        assertEquals(chats, reads)

        settled = true
        val retained = chats[chats.lastIndex - 1]
        store.historyChanged(retained, setOf("run"))
        assertNull(store.state.value.results.getValue("run").usage)
        assertEquals(usage(42), showRun(store, retained).usage)
        store.invalidate(chats.first())
        assertEquals(RunUsageResult(0L, usage(42)), showRun(store, chats.first()))
        assertEquals(chats + retained + chats.first(), reads)
        store.close()
    }

    @Test
    fun historyPruningKeepsTheRevisionUntilTheLastDependentRunIsRemoved() = runTest {
        var credits = 1L
        val store = usageStore { _, ids -> ids.associateWith { usage(credits) } }
        val viewport = Any()
        store.historyChanged("chat", setOf("first", "second"))
        store.show("chat", viewport, listOf("first", "second"))
        runCurrent()
        store.hide(viewport)
        store.invalidate("chat")

        credits = 2L
        store.historyChanged("chat", setOf("second"))
        store.show("chat", viewport, listOf("second"))
        runCurrent()
        assertEquals(usage(2), store.state.value.results.getValue("second").usage)

        store.historyChanged("chat", emptySet())
        store.historyChanged("chat", setOf("second"))
        runCurrent()
        assertEquals(RunUsageResult(0L, usage(2)), store.state.value.results["second"])
        store.close()
    }

    @Test
    fun targetedChangeSupersedesTheFirstReadBeforeAnyRunIsCached() = runTest {
        val first = CompletableDeferred<Unit>()
        val refresh = CompletableDeferred<Unit>()
        var calls = 0
        val store = usageStore { _, _ ->
            val attempt = ++calls
            if (attempt == 1) first.await() else refresh.await()
            mapOf("run" to usage(attempt.toLong()))
        }
        store.historyChanged("chat", setOf("run"))
        store.show("chat", Any(), listOf("run"))
        runCurrent()
        store.invalidate("chat")
        first.complete(Unit)
        runCurrent()
        assertTrue(store.state.value.results.isEmpty())
        refresh.complete(Unit)
        runCurrent()
        assertEquals(usage(2), store.state.value.results.getValue("run").usage)
        store.close()
    }

    @Test
    fun hidingTheOnlyPendingReadReleasesItsTargetedChange() = runTest {
        val pending = CompletableDeferred<Unit>()
        val store = usageStore { _, _ ->
            pending.await()
            mapOf("run" to usage(5))
        }
        val viewport = Any()
        store.historyChanged("chat", setOf("run"))
        store.show("chat", viewport, listOf("run"))
        runCurrent()
        store.invalidate("chat")
        store.hide(viewport)
        pending.complete(Unit)
        runCurrent()

        assertTrue(store.state.value.results.isEmpty())
        assertEquals(RunUsageResult(0L, usage(5)), showRun(store, "chat"))
        store.close()
    }

    @Test
    fun visibleTerminatedRunsAreBatchedAndCacheIsScopedToTheirThread() = runTest {
        val visible = (1..CHAT_THREAD_USAGE_RUN_LIMIT + 2).map { "run-$it" }
        val terminated = visible.toSet()
        val requests = mutableListOf<Pair<String, List<String>>>()
        val store = usageStore { thread, ids ->
            requests += thread to ids
            ids.associateWith { usage(0) }
        }
        val viewport = Any()
        store.historyChanged("thread", terminated + "out-of-view")
        store.show("thread", viewport, visible + "active")
        advanceUntilIdle()
        assertEquals(visible.chunked(CHAT_THREAD_USAGE_RUN_LIMIT).map { "thread" to it }, requests)
        assertEquals(0L, store.state.value.results.getValue(visible.first()).usage?.totalCredits)

        store.hide(viewport)
        store.show("thread", Any(), visible.take(1))
        advanceUntilIdle()
        assertEquals(2, requests.size)

        store.historyChanged("another", terminated)
        store.show("another", Any(), visible.take(1))
        advanceUntilIdle()
        assertEquals("another" to visible.take(1), requests.last())
        store.historyChanged("thread", terminated)
        assertEquals(0L, store.state.value.results.getValue(visible.first()).usage?.totalCredits)
        store.close()
    }

    @Test
    fun resyncRefreshesCachedAmountsAndEmptyResultsWhenTheirChatIsVisibleAgain() = runTest {
        val reads = mutableListOf<String>()
        var firstChat = CompletableDeferred(mapOf("paid" to usage(10)))
        var otherCredits = 5L
        val store = usageStore { thread, ids ->
            reads += thread
            if (thread == "A") firstChat.await().filterKeys { it in ids }
            else ids.associateWith { usage(otherCredits) }
        }
        fun show(thread: String, vararg runs: String) {
            store.historyChanged(thread, runs.toSet())
            store.show(thread, Any(), runs.toList())
            runCurrent()
        }

        show("A", "paid", "empty")
        show("B", "other")
        firstChat = CompletableDeferred()
        otherCredits = 20L
        store.invalidate()
        runCurrent()
        assertEquals(listOf("A", "B", "B"), reads)
        assertEquals(usage(20), store.state.value.results.getValue("other").usage)

        show("A", "paid", "empty")
        assertEquals(usage(10), store.state.value.results.getValue("paid").usage)
        assertNull(store.state.value.results.getValue("empty").usage)
        firstChat.complete(mapOf("paid" to usage(148), "empty" to usage(42)))
        runCurrent()
        assertEquals(usage(148), store.state.value.results.getValue("paid").usage)
        assertEquals(usage(42), store.state.value.results.getValue("empty").usage)

        otherCredits = 30L
        store.invalidate("B")
        show("A", "paid", "empty")
        assertEquals(listOf("A", "B", "B", "A"), reads)
        show("B", "other")
        assertEquals(usage(30), store.state.value.results.getValue("other").usage)
        store.close()
    }

    @Test
    fun invalidationsDoNotPublishOlderResponsesAndKeepTheLastConfirmedAmountDuringRefresh() =
        runTest {
            val blocked = CompletableDeferred<Unit>()
            val finalRead = CompletableDeferred<Unit>()
            var calls = 0
            val store = usageStore { _, _ ->
                val attempt = ++calls
                when (attempt) {
                    2 -> blocked.await()
                    3 -> finalRead.await()
                }
                mapOf("run" to usage(attempt.toLong()))
            }
            store.historyChanged("thread", setOf("run"))
            store.show("thread", Any(), listOf("run"))
            runCurrent()
            store.invalidate("thread")
            runCurrent()
            store.invalidate()
            assertEquals(RunUsageResult(0L, usage(1)), store.state.value.results["run"])
            blocked.complete(Unit)
            runCurrent()
            assertEquals(3, calls)
            assertEquals(RunUsageResult(0L, usage(1)), store.state.value.results["run"])

            finalRead.complete(Unit)
            runCurrent()
            assertEquals(RunUsageResult(2L, usage(3)), store.state.value.results["run"])
            store.historyChanged("thread", emptySet())
            assertTrue(store.state.value.results.isEmpty())
            store.close()
        }

    @Test
    fun unavailableUsageEndsAfterThreeAttemptsAndAnInvalidationCanRecover() = runTest {
        var calls = 0
        val store =
            usageStore(onFailure = {}) { _, _ ->
                if (++calls <= 3) throw http(503)
                mapOf("run" to usage(4))
            }
        store.historyChanged("thread", setOf("run"))
        store.show("thread", Any(), listOf("run"))
        advanceUntilIdle()
        assertEquals(3, calls)
        assertEquals(RunUsageResult(0L, null), store.state.value.results["run"])

        store.invalidate("thread")
        advanceUntilIdle()
        assertEquals(RunUsageResult(1L, usage(4)), store.state.value.results["run"])
        store.close()
    }

    @Test
    fun aDeniedReadClearsItsThreadAndARetiredOwnerCannotPublishLateAmounts() = runTest {
        val release = CompletableDeferred<Unit>()
        val denied = mutableListOf<String>()
        var calls = 0
        val store =
            usageStore(onDenied = { thread, _ -> denied += thread }) { _, _ ->
                when (++calls) {
                    2 -> throw http(404)
                    3 -> withContext(NonCancellable) { release.await() }
                }
                mapOf("run" to usage(15))
            }
        store.historyChanged("thread", setOf("run"))
        store.show("thread", Any(), listOf("run"))
        runCurrent()
        assertEquals(15L, store.state.value.results["run"]?.usage?.totalCredits)

        store.invalidate("thread")
        runCurrent()
        assertEquals(listOf("thread"), denied)
        assertTrue(store.state.value.results.isEmpty())

        store.historyChanged("thread", setOf("run"))
        store.show("thread", Any(), listOf("run"))
        runCurrent()
        assertEquals(3, calls)
        store.close()
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(ConversationUsageSnapshot(), store.state.value)
    }

    @Test
    fun oneHintedFooterPerRunFollowsSteerFailureAndStoppedStatus() {
        val stoppedRun = "stopped-run"
        val failedRun = "failed-run"
        val rows =
            listOf(
                historyRow(1, "input.prompt"),
                historyRow(2, "output.message"),
                historyRow(3, "input.prompt"),
                historyRow(4, "output.message"),
                historyRow(5, "run.completed"),
                historyRow(6, "usage.recorded"),
                historyRow(7, "usage.recorded"),
                historyRow(8, "control.revoke", run = null, revoke = "event-7"),
                historyRow(9, "input.prompt", failedRun),
                historyRow(10, "run.failed", failedRun),
                historyRow(11, "usage.recorded", failedRun),
                historyRow(12, "input.prompt", stoppedRun),
                historyRow(13, "output.message", stoppedRun),
                historyRow(14, "control.interrupt", stoppedRun),
                historyRow(15, "run.cancelled", stoppedRun),
                historyRow(16, "usage.recorded", stoppedRun),
                historyRow(17, "output.message", "without-hint"),
            )
        val transcript = projectEvents(rows)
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
            historyRow(seq, type, run = run, includePromptPayload = true)
        fun anchorsFor(vararg events: HistoryEvent): Map<Any, String> {
            val transcript = projectEvents(events.toList())
            val turns = conversationTurns(transcript.messages, transcript.liveRunIds.toSet())
            val timeline =
                conversationTimeline(
                    content = turns.messages,
                    activity = null,
                    activeMessage = null,
                    replying = false,
                    completion = turns.completion,
                    summarizeRun = null,
                    nextModelNotice = null,
                )
            return runUsageAnchors(timeline, transcript.terminatedRunIds)
        }
        assertEquals(
            mapOf("event-3" to steeredRun),
            anchorsFor(
                row(1, "input.prompt"),
                row(2, "output.message"),
                row(3, "input.prompt"),
                row(4, "run.completed"),
            ),
        )

        // Once a later turn starts, the ended textless steer keeps its run-usage anchor while
        // intermediate bare same-run steers remain free of actions.
        val laterRun = "later-run"
        assertEquals(
            mapOf("event-7" to laterRun, "event-3" to steeredRun),
            anchorsFor(
                row(1, "input.prompt"),
                row(2, "output.message"),
                row(3, "input.prompt"),
                row(4, "run.completed"),
                row(5, "input.prompt", laterRun),
                row(6, "input.prompt", laterRun),
                row(7, "output.message", laterRun),
                row(8, "run.completed", laterRun),
            ),
        )

        val midHistoryEmptyRun = "mid-history-empty-run"
        assertEquals(
            mapOf("event-4" to laterRun, "event-1" to midHistoryEmptyRun),
            anchorsFor(
                row(1, "input.prompt", midHistoryEmptyRun),
                row(2, "run.completed", midHistoryEmptyRun),
                row(3, "input.prompt", laterRun),
                row(4, "output.message", laterRun),
                row(5, "run.completed", laterRun),
            ),
        )

        assertEquals(
            mapOf(ConversationCompletionKey to promptlessRun),
            anchorsFor(row(1, "run.completed", promptlessRun)),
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

        fun resolve(
            row: ConversationTimelineRow,
            usageAnchors: Map<Any, String> = emptyMap(),
            usageResults: Map<String, RunUsageResult> = emptyMap(),
            debugRunLinksEnabled: Boolean = false,
            shareSelectionActive: Boolean = false,
            canReplyActions: Boolean = true,
        ) =
            resolveTurnActions(
                row = row,
                transcript = null,
                usageAnchors = usageAnchors,
                usageResults = usageResults,
                debugRunLinksEnabled = debugRunLinksEnabled,
                shareSelectionActive = shareSelectionActive,
                canShareReply = canReplyActions,
                canForkReply = canReplyActions,
            )

        val activeActions = resolve(activeRow, debugRunLinksEnabled = true)
        assertEquals("live-run", activeActions?.activeDebugRunId)
        assertEquals(true, activeActions?.isVisible)

        assertEquals(false, resolve(activeRow)?.isVisible)

        val emptyUsageCompletion =
            resolve(
                completionRow,
                usageAnchors = mapOf(ConversationCompletionKey to "done-run"),
                usageResults = mapOf("done-run" to RunUsageResult(0, null)),
                canReplyActions = false,
            )
        assertEquals("done-run", emptyUsageCompletion?.usageRunId)
        assertEquals(false, emptyUsageCompletion?.isVisible)

        assertNull(
            resolve(
                completionRow,
                usageAnchors = mapOf(ConversationCompletionKey to "done-run"),
                debugRunLinksEnabled = true,
                shareSelectionActive = true,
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
                CreditUsageDisplayLabel.Managed(CreditUsageManagedLabel.AppName) to 10.0,
                CreditUsageDisplayLabel.Name("Retired model") to 17.0,
                CreditUsageDisplayLabel.Managed(CreditUsageManagedLabel.DataSearch) to 5.0,
                CreditUsageDisplayLabel.Name("Nano Banana 2 Lite") to 9.0,
                CreditUsageDisplayLabel.Name("Seedance 2.5") to 7.0,
                CreditUsageDisplayLabel.Name("Bytedance Custom Video") to 4.0,
                CreditUsageDisplayLabel.Name("vendor/blank-name") to 6.0,
            ),
            creditUsageRows(usage).map { it.label to it.credits },
        )
    }

    @Test
    fun runDebugUrlBuildsProductionRunsPathAndEncodesPathSegment() {
        val runId = "4c4f797d-fe54-46b2-bf18-3e997647f7d0"
        assertEquals("https://debug.okou.ai/runs/$runId", runDebugUrl(runId).toString())
        val encoded = runDebugUrl("run/1?env=dev#frag")
        assertEquals(
            "https://debug.okou.ai/runs/run%2F1%3Fenv=dev%23frag",
            encoded.toString(),
        )
        assertEquals(listOf("runs", "run/1?env=dev#frag"), encoded.pathSegments)
        assertNull(encoded.query)
        assertNull(encoded.fragment)

        val blankDebug = ResolvedTurnActions(debugRunId = "   ")
        assertNull(blankDebug.activeDebugRunId)
        assertFalse(blankDebug.isVisible)

        val orphanedUsage =
            ResolvedTurnActions(usageRunId = null, usageResult = RunUsageResult(0L, usage(148L)))
        assertNull(orphanedUsage.credits)
        assertFalse(orphanedUsage.isVisible)
    }

    private fun historyRow(
        seq: Long,
        type: String,
        run: String? = HISTORY_RUN,
        revoke: String? = null,
        includePromptPayload: Boolean = false,
    ) =
        HistoryEvent.decode(
            historyEventWire(
                id = "event-$seq",
                seq = seq,
                type = type,
                payload =
                    when {
                        type == "output.message" -> """{"content":"Reply $seq"}"""
                        includePromptPayload && type == "input.prompt" ->
                            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Prompt $seq"}]}}"""
                        else -> "null"
                    },
                run = run,
                revoke = revoke,
            ),
        )

    private fun TestScope.showRun(
        store: ConversationRunUsageStore,
        thread: String,
        viewport: Any = Any(),
    ): RunUsageResult {
        store.historyChanged(thread, setOf("run"))
        store.show(thread, viewport, listOf("run"))
        runCurrent()
        return store.state.value.results.getValue("run")
    }

    private fun TestScope.usageStore(
        onFailure: (Exception) -> Unit = { throw it },
        onDenied: (String, Exception) -> Unit = { _, error -> throw error },
        service: ConversationRunUsageService,
    ) =
        ConversationRunUsageStore(
            service = service,
            scope = this,
            authorized = { true },
            onFailure = onFailure,
            onDenied = onDenied,
        )

    private fun usage(amount: Long) =
        SettledRunUsage(CanonicalInteger1, amount, "settled", emptyList())

    private fun http(status: Int) = ApiFailure.Http(status, null, null, null)
}
