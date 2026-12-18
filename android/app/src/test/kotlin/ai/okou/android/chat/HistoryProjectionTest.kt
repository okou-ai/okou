package ai.okou.android.chat

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.WORKFLOW_RELEASE
import ai.okou.android.WORKFLOW_SHARED
import ai.okou.android.historyEventWire
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class HistoryProjectionTest {
    @Test
    fun onlyPersistedInputFactsResolveTheOriginalRequest() {
        val projected =
            transcript(
                event("CURRENT", 1, "input.prompt", revoke = "REPLACED"),
                event("REJECTION", 2, "input.rejected", revoke = "REJECTED"),
                event("REVOKE", 3, "control.revoke", revoke = "REVOKED"),
                event("ASSISTANT", 4, "output.message", revoke = "OUTPUT"),
                event("AUTOMATION", 5, "input.automation"),
            )
        assertEquals(
            setOf("current", "replaced", "rejected", "revoked"),
            projected.inputReceipts.keys,
        )
        assertEquals(FollowupDelivery.Rejected, projected.inputReceipts["rejected"])
        assertEquals(FollowupDelivery.Revoked, projected.inputReceipts["revoked"])
        assertEquals(FollowupDelivery.Sent, projected.inputReceipts["replaced"])
    }

    @Test
    fun scheduledAndManualTriggersKeepVisibleBodyAheadOfTheirBrief() {
        val cases =
            listOf(
                Triple(
                    "This workflow started on schedule.",
                    WorkflowTriggerKind.Scheduled,
                    HistoryTriggerTemplate.Scheduled,
                ),
                Triple(
                    "The next recurring run started.",
                    WorkflowTriggerKind.Loop,
                    HistoryTriggerTemplate.Loop,
                ),
                Triple(
                    "The one-time scheduled run started.",
                    WorkflowTriggerKind.Once,
                    HistoryTriggerTemplate.Once,
                ),
                Triple(
                    "A manual run of this workflow was requested.",
                    WorkflowTriggerKind.Manual,
                    HistoryTriggerTemplate.Manual,
                ),
                Triple(
                    "A one-off Morning Brief was requested from Debug.",
                    WorkflowTriggerKind.Debug,
                    HistoryTriggerTemplate.Debug,
                ),
            )
        for ((body, kind, template) in cases) {
            val message = triggerMessage(automation(), textPart(body))
            assertEquals(listOf(body), message.blocks.map { it.text })
            assertEquals(
                HistoryTrigger(
                    HistoryTriggerOrigin.Workflow("Release checklist", WORKFLOW_RELEASE, kind),
                    singleLine = true,
                    template,
                ),
                message.trigger,
            )
        }
    }

    @Test
    fun serviceAutomationPreservesEventDetailsAndUnknownHistoryUsesItsOwnText() {
        val bodies =
            listOf(
                "A new email arrived with subject \"Release confirmation\".",
                "GitHub Actions job \"Check\" completed with conclusion \"success\".",
                "Google Calendar event \"Launch\" was created.",
                "A new response from Alex was submitted to Google Form \"Release\".",
                "A Google Meet transcript is ready.",
                "Notion item \"Timeline\" was created in the configured database.",
                "A Notion database item was created.",
                "A signed webhook request was received.",
            )
        for (body in bodies) {
            val message = triggerMessage(automation(), textPart(body))
            assertEquals(body, message.blocks.single().text)
            assertEquals(
                WorkflowTriggerKind.Event,
                (message.trigger?.origin as? HistoryTriggerOrigin.Workflow)?.kind,
            )
        }
        val custom =
            triggerMessage(
                automation(),
                textPart("A response to your question is "),
                textPart(" "),
                textPart("\"here\"."),
            )
        assertEquals("A response to your question is  \"here\".", custom.blocks.single().text)
        assertEquals(
            WorkflowTriggerKind.Unknown,
            (custom.trigger?.origin as? HistoryTriggerOrigin.Workflow)?.kind,
        )
        assertNull(custom.trigger?.template)
        val customNotion = "A Notion database item was created. Check the deadline."
        val notionMessage = triggerMessage(automation(), textPart(customNotion))
        assertEquals(customNotion, notionMessage.blocks.single().text)
        assertEquals(
            WorkflowTriggerKind.Unknown,
            (notionMessage.trigger?.origin as? HistoryTriggerOrigin.Workflow)?.kind,
        )
    }

    @Test
    fun legacyTriggerUsesSummaryOnlyWithoutVisibleTextOrReferences() {
        val fromBrief = triggerMessage(automation("Recorded summary"), textPart("   "))
        assertEquals(listOf("Recorded summary"), fromBrief.blocks.map { it.text })
        val mention =
            """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":"Prior chat"}"""
        val fromReference = triggerMessage(automation("Recorded summary"), mention)
        assertEquals(HistoryBlockKind.Reference, fromReference.blocks.single().kind)
        assertFalse(checkNotNull(fromReference.trigger).singleLine)
        val sourceOnly = triggerMessage(automation(brief = null))
        assertTrue(sourceOnly.blocks.isEmpty())
        assertTrue(sourceOnly.visibleInConversation())
    }

    @Test
    fun watchedRunAndActualForwardReuseTheSameAnchoredSourceWithDifferentBodyLayout() {
        val originRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val origin =
            """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","runId":"$originRun","titleSnapshot":"Release planning"}"""
        val expectedSource =
            HistoryTriggerOrigin.Chat(
                ChatResourceOrigin.Forwarded(CHAT_IN_PROJECT, originRun),
                "Release planning",
            )
        val states =
            mapOf(
                "completed" to HistoryTriggerTemplate.ChatCompleted,
                "failed" to HistoryTriggerTemplate.ChatFailed,
                "was cancelled" to HistoryTriggerTemplate.ChatCancelled,
            )
        for ((state, template) in states) {
            val body = "A run in the watched chat thread $state."
            val message = triggerMessage(origin, textPart(body))
            assertEquals(
                HistoryTrigger(expectedSource, singleLine = true, template),
                message.trigger,
            )
            assertEquals(body, message.blocks.single().text)
        }
        val text = "Review the first item.\nThen update the checklist."
        val mention =
            """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":"Related chat"}"""
        val file =
            """{"type":"file","fileId":"file-1","filenameSnapshot":"release.txt","contentType":"text/plain"}"""
        val forwarded = triggerMessage(origin, textPart(text), mention, file, type = "input.prompt")
        assertEquals(
            HistoryTrigger(expectedSource, singleLine = false, template = null),
            forwarded.trigger,
        )
        assertEquals(
            listOf(HistoryBlockKind.Text, HistoryBlockKind.Reference, HistoryBlockKind.Attachment),
            forwarded.blocks.map { it.kind },
        )
        assertEquals(text, forwarded.blocks.first().text)
        assertEquals("Related chat", forwarded.blocks[1].title)
        assertEquals("release.txt", forwarded.blocks.last().attachment?.filename)
        assertNull(triggerMessage(mention, textPart(text), type = "input.prompt").trigger)
        assertEquals(
            ConversationLink.Chat(CHAT_IN_PROJECT, MessageLinkAnchor(originRun, true)),
            expectedSource.destination(),
        )
        val output = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        val fork =
            """{"type":"chat_fork","threadId":"$CHAT_IN_PROJECT","runId":"$originRun","eventId":"$output","titleSnapshot":"Release planning"}"""
        val branch = triggerMessage(textPart(text), fork, type = "input.prompt")
        assertEquals(text, branch.blocks.single().text)
        assertEquals(
            ConversationLink.Chat(CHAT_IN_PROJECT, MessageLinkAnchor(output, false)),
            branch.trigger?.origin?.destination(),
        )
        assertNull(
            triggerMessage(fork.replace(output, "invalid"), textPart(text), type = "input.prompt")
                .trigger,
        )
    }

    @Test
    fun integrationAndMcpSourcesPreserveTheirMessageAndAvailableLink() {
        val body = "Line one.\nLine two."
        val slack =
            """{"type":"source","kind":"slack","href":"https://app.slack.com/archives/C123/p456"}"""
        val mcp = """{"type":"source","kind":"mcp","clientName":"Release tools"}"""
        val integration =
            checkNotNull(triggerMessage(slack, textPart(body), type = "input.prompt").trigger)
        assertFalse(integration.singleLine)
        assertEquals(
            "https://app.slack.com/archives/C123/p456",
            (integration.origin.destination() as? ConversationLink.Web)?.url.toString(),
        )
        val message = triggerMessage(mcp, textPart(body), type = "input.prompt")
        val source = checkNotNull(message.trigger).origin as HistoryTriggerOrigin.Integration
        assertEquals("Release tools", source.source.clientName)
        assertNull(source.destination())
        assertEquals(body, message.blocks.single().text)
    }

    @Test
    fun sourcesAppearOnlyOnDeliveredAutomationsAndSkippedInputsStayOut() {
        val payload = userPayload(automation(), textPart("This workflow started on schedule."))
        val queued = event("queued", 1, "input.automation", run = null, payload = payload)
        val pending = transcript(queued)
        assertNull(pending.messages.single().trigger)
        assertEquals("Release checklist", pending.messages.single().queuedWorkflow?.name)
        val delivered =
            event("delivery", 2, "input.automation", payload = payload, revoke = queued.id)
        val next = transcript(queued, delivered)
        assertTrue(next.pendingInputIds.isEmpty())
        assertEquals(HistoryTriggerTemplate.Scheduled, next.messages.single().trigger?.template)
        val skipped =
            event("skip", 2, "input.rejected", run = null, payload = payload, revoke = queued.id)
        assertTrue(transcript(queued, skipped).messages.isEmpty())
    }

    private fun automation(brief: String? = "Recorded summary"): String =
        """{"type":"automation","workflowName":"Release checklist","workflowId":"$WORKFLOW_RELEASE","automationBrief":${JsonPrimitive(brief)}}"""

    private fun textPart(text: String) = """{"type":"text","text":${JsonPrimitive(text)}}"""

    private fun userPayload(vararg parts: String) =
        """{"userMessage":{"version":1,"parts":[${parts.joinToString(",")}]}}"""

    private fun triggerMessage(vararg parts: String, type: String = "input.automation") =
        transcript(event("trigger", 1, type, payload = userPayload(*parts))).messages.single()

    @Test
    fun chatResourcesUseTheFirstLaunchAndOnlyAdmittedWorkflowReferences() {
        val launch =
            event(
                HISTORY_RUN,
                2,
                "input.automation",
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowId":"$WORKFLOW_RELEASE","workflowName":"Historical title"},{"type":"source","kind":"slack","href":"https://app.slack.com/archives/channel/p123"}]}}""",
            )
        val queued =
            event(
                "queued",
                1,
                "input.automation",
                run = null,
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowId":"$WORKFLOW_SHARED","workflowName":"Queued only"}]}}""",
            )
        val nextRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val later =
            event(
                nextRun,
                3,
                "input.automation",
                run = nextRun,
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"source","kind":"discord"},{"type":"automation","workflowId":"$WORKFLOW_RELEASE","workflowName":"Renamed"}]}}""",
            )
        val projected = checkNotNull(transcript(queued, launch, later).resources)
        assertEquals(
            ChatResourceOrigin.External(
                "slack",
                "https://app.slack.com/archives/channel/p123",
                null,
            ),
            projected.origin,
        )
        assertEquals(setOf(WORKFLOW_RELEASE), projected.workflowIds)
    }

    @Test
    fun onlyAServerRecordedForwardInTheFirstLaunchIsAnOrigin() {
        val mention =
            """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":"Prior chat"}"""
        val originRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val forwarded =
            """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":"Origin","runId":"$originRun"}"""
        val launch =
            event(
                HISTORY_RUN,
                1,
                "input.prompt",
                payload = """{"userMessage":{"version":1,"parts":[$mention,$forwarded]}}""",
            )
        assertEquals(
            ChatResourceOrigin.Forwarded(CHAT_IN_PROJECT, originRun),
            transcript(launch).resources?.origin,
        )
        val plain =
            event(
                HISTORY_RUN,
                1,
                "input.prompt",
                payload = """{"userMessage":{"version":1,"parts":[$mention]}}""",
            )
        val steer =
            event(
                "steer",
                2,
                "input.prompt",
                payload = """{"userMessage":{"version":1,"parts":[$forwarded]}}""",
            )
        assertNull(transcript(plain, steer).resources?.origin)
    }

    @Test
    fun searchTargetsTheDeliveredMessageWhenAnEarlierPromptIsStillQueued() {
        val queued = input("queued", 1, run = null)
        val delivered = input("delivered", 2)
        val history = transcript(queued, delivered)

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
            val row = HistoryEvent.decode(RecoveryApiFixture.failure(reason))
            val message = transcript(row).messages.single()
            assertEquals(reason, message.failureReason)
        }
    }

    @Test
    fun oomAndRequestTimeoutRetryWithoutInventingAccountOrResetHints() {
        for (reason in listOf("guest_memory_oom_killed", "provider_request_timeout")) {
            val failure = AssistantFailure.Run("failed", reason)
            val recovery = classifyFailure(failure, RecoveryFramework.Codex)
            assertEquals(FailureKind.Retryable, recovery.kind)
            assertTrue(recovery.canContinue)
            assertNull(recovery.framework)
            assertNull(recovery.limit)
        }
    }

    @Test
    fun runFailuresIgnoreRetainedDiagnosticsWhileOutputErrorsRemainVisible() {
        for (payload in
            listOf("null", """{"content":"private diagnostic","error":"private diagnostic"}""")) {
            val decoded = event("failed", 1, "run.failed", payload = payload)
            assertNull(decoded.outputError)
            val failed = transcript(decoded)
            assertEquals(HistoryExecution.Failed, failed.execution)
            assertEquals("run.failed", failed.messages.single().status)
            assertFalse(
                failed.messages
                    .flatMap { it.blocks }
                    .any { it.text.contains("private diagnostic") },
            )
        }
        val output =
            transcript(
                event(
                    "output",
                    1,
                    "output.error",
                    payload = """{"error":"Ordinary output error"}""",
                ),
            )
        assertTrue(output.messages.flatMap { it.blocks }.any { it.text == "Ordinary output error" })
        val rejected =
            event(
                "rejected",
                1,
                "input.rejected",
                run = null,
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Hello"}]},"error":"insufficient_credits"}""",
            )
        val pairedFailure =
            event(
                "failure",
                2,
                "output.error",
                run = null,
                payload = """{"content":"Insufficient credits.","error":"insufficient_credits"}""",
            )
        val creditRejection = transcript(rejected, pairedFailure)
        val userBubble = creditRejection.messages.first()
        assertTrue(userBubble.rejected)
        assertEquals(listOf(HistoryBlock(HistoryBlockKind.Text, "Hello")), userBubble.blocks)
        val failureCard = creditRejection.messages.last()
        assertEquals("output.error", failureCard.status)
        assertEquals("insufficient_credits", failureCard.failureReason)
        assertEquals(
            listOf(HistoryBlock(HistoryBlockKind.Text, "Insufficient credits.")),
            failureCard.blocks,
        )
    }

    @Test
    fun activeOutputTargetUsesNewestLiveRunLikeWeb() {
        val nextRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val old = input("older", 1)
        val next = input("newer", 2, nextRun)
        val lateOld = event("older-late", 3, "output.message")
        assertEquals(nextRun, transcript(old, next, lateOld).activeRunId)
        val terminal = event("newer-terminal", 4, "run.completed", nextRun)
        val stillLate = event("still-older-late", 5, "output.message")
        assertEquals(HISTORY_RUN, transcript(old, next, lateOld, terminal, stillLate).activeRunId)
        assertNull(
            transcript(old, next, terminal, event("older-terminal", 5, "run.completed"))
                .activeRunId,
        )
        assertEquals(
            nextRun,
            transcript(old, event("new-output", 2, "output.message", nextRun)).activeRunId,
        )
        assertNull(transcript(input("queued", 1, null)).activeRunId)
    }

    private fun event(
        id: String,
        seq: Long,
        type: String,
        run: String? = HISTORY_RUN,
        payload: String = "null",
        revoke: String? = null,
    ) =
        HistoryEvent.decode(
            historyEventWire(id, seq, type = type, run = run, payload = payload, revoke = revoke),
        )

    private fun input(id: String, seq: Long, run: String? = HISTORY_RUN) =
        event(
            id,
            seq,
            "input.prompt",
            run,
            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$id"}]}}""",
        )

    private fun transcript(vararg rows: HistoryEvent) =
        projectHistory(
            HistoryCheckpoint(
                CHAT_PERSONAL,
                rows.toList(),
                HistoryCursor(rows.last().id, rows.last().seqId),
            ),
        )

    @Test
    fun anInterruptStopsTheRunAndTheTerminalDoesNotDuplicateItsOutcome() {
        val prompt = input("prompt", 1)
        val partial =
            event("partial", 2, "output.message", payload = """{"content":"Partial reply"}""")
        val interrupt = event("interrupt", 3, "control.interrupt")
        val stopped = transcript(prompt, partial, interrupt)
        assertEquals(HistoryExecution.Cancelled, stopped.execution)
        assertEquals(1, stopped.messages.count { it.status == "run.cancelled" })
        assertTrue(stopped.messages.flatMap { it.blocks }.any { it.text == "Partial reply" })

        val terminal =
            event("terminal", 4, "run.cancelled", payload = """{"error":"Stopped by user"}""")
        val confirmed = transcript(prompt, partial, interrupt, terminal)
        assertEquals(HistoryExecution.Cancelled, confirmed.execution)
        assertEquals(1, confirmed.messages.count { it.status == "run.cancelled" })

        val completed = event("completed", 3, "run.completed")
        val lateInterrupt = event("late-interrupt", 4, "control.interrupt")
        val lateStop = transcript(prompt, partial, completed, lateInterrupt)
        assertEquals(
            listOf("run.completed", "run.cancelled"),
            lateStop.messages.mapNotNull { it.status },
        )
        assertEquals(HistoryExecution.Cancelled, lateStop.execution)
    }

    @Test
    fun terminalOrderingKeepsOldActivityFromOverridingTheLatestRun() {
        val nextRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val old = input("older", 1)
        val next = input("newer", 2, nextRun)
        assertEquals(
            HistoryExecution.Completed,
            transcript(old, next, event("completed-newer", 3, "run.completed", nextRun)).execution,
        )
        assertEquals(
            HistoryExecution.Running,
            transcript(old, next, event("completed-older", 3, "run.completed")).execution,
        )
    }

    @Test
    fun aLateTerminalFromAnOlderRunDoesNotReplaceTheLatestTurnOutcome() {
        val nextRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val result =
            transcript(
                input("older", 1),
                input("newer", 2, nextRun),
                event("failed-newer", 3, "run.failed", nextRun),
                event("completed-older", 4, "run.completed"),
            )
        assertEquals("run.failed", result.messages.last().status)
        assertEquals(HistoryExecution.Failed, result.execution)
    }

    @Test
    fun pendingPromptsRemainInTheTranscriptWhileAutomationWaitsInTheQueue() {
        val waiting = input("waiting", 1, null)
        val reply = event("reply", 2, "output.message", payload = """{"content":"Earlier work"}""")
        val automation =
            event(
                "scheduled",
                3,
                "input.automation",
                null,
                """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Scheduled work"}]}}""",
            )
        val nextAutomation =
            event(
                "a-later-automation",
                4,
                "input.automation",
                null,
                """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Next scheduled work"}]}}""",
            )
        val result = transcript(waiting, reply, automation, nextAutomation)
        assertEquals(
            listOf("waiting", "reply", "scheduled", "a-later-automation"),
            result.messages.map { it.id },
        )
        assertFalse(result.messages.first().queued)
        assertTrue(result.messages.last().queued)
        assertEquals(setOf(waiting.id, automation.id, nextAutomation.id), result.pendingInputIds)
        assertEquals(HistoryExecution.Running, result.execution)
        assertEquals(HistoryExecution.Queued, transcript(waiting).execution)
    }

    @Test
    fun queuedAutomationWithoutAUserDocumentKeepsItsActionTarget() {
        val queued = event("automation", 1, "input.automation", run = null)
        val pending = transcript(queued)
        assertEquals(setOf(queued.id), pending.pendingInputIds)
        val message = pending.messages.single()
        assertEquals(queued.id, message.id)
        assertTrue(message.queued)
        assertTrue(message.blocks.isEmpty())

        val delivered = event("delivered", 2, "input.automation", revoke = queued.id)
        val consumed = transcript(queued, delivered)
        assertTrue(consumed.pendingInputIds.isEmpty())
        assertTrue(consumed.messages.isEmpty())
    }

    @Test
    fun internalInputsDoNotBecomeUserTurnsAndAutomationErrorsRemainVisible() {
        val scheduled =
            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Scheduled work"}]}}"""
        val result =
            transcript(
                input("request", 1),
                event(
                    "budget",
                    2,
                    "input.budget",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Internal time budget"}]}}""",
                ),
                event("reply", 3, "output.message", payload = """{"content":"Result"}"""),
                event("completed", 4, "run.completed"),
                event("automation", 5, "input.automation", null, scheduled),
                event(
                    "automation-rejected",
                    6,
                    "input.rejected",
                    null,
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Scheduled work"}]},"error":"Automation unavailable"}""",
                    revoke = "automation",
                ),
                event(
                    "automation-error",
                    7,
                    "output.error",
                    null,
                    """{"error":"Automation unavailable"}""",
                ),
            )
        assertEquals(
            listOf("request", "reply", "completed", "automation-error"),
            result.messages.map { it.id },
        )
        assertEquals("Automation unavailable", result.messages.last().blocks.single().text)
    }
}
