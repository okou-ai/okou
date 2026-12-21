package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.HistoryBlockKind.*
import ai.okou.android.chat.HistoryExecution.*
import ai.okou.android.chat.HistoryTriggerTemplate as Template
import ai.okou.android.chat.WorkflowTriggerKind as TriggerKind
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class HistoryProjectionTest {
    private val nextRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"

    @Test
    fun onlyPersistedInputFactsResolveTheOriginalRequest() {
        val projected =
            transcript(
                ev("CURRENT", 1, "input.prompt", revoke = "REPLACED"),
                ev("REJECTION", 2, "input.rejected", revoke = "REJECTED"),
                ev("REVOKE", 3, "control.revoke", revoke = "REVOKED"),
                ev("ASSISTANT", 4, "output.message", revoke = "OUTPUT"),
                ev("AUTOMATION", 5, "input.automation"),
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
        for ((body, kind, tmpl) in
            listOf(
                Triple(
                    "This workflow started on schedule.",
                    TriggerKind.Scheduled,
                    Template.Scheduled,
                ),
                Triple("The next recurring run started.", TriggerKind.Loop, Template.Loop),
                Triple("The one-time scheduled run started.", TriggerKind.Once, Template.Once),
                Triple(
                    "A manual run of this workflow was requested.",
                    TriggerKind.Manual,
                    Template.Manual,
                ),
                Triple(
                    "A one-off Morning Brief was requested from Debug.",
                    TriggerKind.Debug,
                    Template.Debug,
                ),
            )) {
            val msg = triggerMessage(automation(), textPart(body))
            assertEquals(body, listOf(body), msg.blocks.map { it.text })
            val origin = HistoryTriggerOrigin.Workflow("Release checklist", WORKFLOW_RELEASE, kind)
            assertEquals(body, HistoryTrigger(origin, true, tmpl), msg.trigger)
        }
    }

    @Test
    fun serviceAutomationPreservesEventDetailsAndUnknownHistoryUsesItsOwnText() {
        for (body in
            listOf(
                "A new email arrived with subject \"Release confirmation\".",
                "GitHub Actions job \"Check\" completed with conclusion \"success\".",
                "Google Calendar event \"Launch\" was created.",
                "A new response from Alex was submitted to Google Form \"Release\".",
                "A Google Meet transcript is ready.",
                "Notion item \"Timeline\" was created in the configured database.",
                "A Notion database item was created.",
                "A signed webhook request was received.",
            )) {
            val msg = triggerMessage(automation(), textPart(body))
            assertEquals(body, body, msg.blocks.single().text)
            assertEquals(body, TriggerKind.Event, msg.workflowKind())
        }
        val custom =
            triggerMessage(
                automation(),
                textPart("A response to your question is "),
                textPart(" "),
                textPart("\"here\"."),
            )
        assertEquals("A response to your question is  \"here\".", custom.blocks.single().text)
        assertEquals(TriggerKind.Unknown, custom.workflowKind())
        assertNull(custom.trigger?.template)
        val customNotion = "A Notion database item was created. Check the deadline."
        val notionMsg = triggerMessage(automation(), textPart(customNotion))
        assertEquals(customNotion, notionMsg.blocks.single().text)
        assertEquals(TriggerKind.Unknown, notionMsg.workflowKind())
    }

    @Test
    fun legacyTriggerUsesSummaryOnlyWithoutVisibleTextOrReferences() {
        val fromBrief = triggerMessage(automation("Recorded summary"), textPart("   "))
        assertEquals(listOf("Recorded summary"), fromBrief.blocks.map { it.text })
        val fromRef = triggerMessage(automation("Recorded summary"), chatThreadPart("Prior chat"))
        assertEquals(Reference, fromRef.blocks.single().kind)
        assertFalse(checkNotNull(fromRef.trigger).singleLine)
        val sourceOnly = triggerMessage(automation(null))
        assertTrue(sourceOnly.blocks.isEmpty())
        assertTrue(sourceOnly.visibleInConversation())
    }

    @Test
    fun watchedRunAndActualForwardReuseTheSameAnchoredSourceWithDifferentBodyLayout() {
        val origin = chatThreadPart("Release planning", nextRun)
        val expectedSource =
            HistoryTriggerOrigin.Chat(
                ChatResourceOrigin.Forwarded(CHAT_IN_PROJECT, nextRun),
                "Release planning",
            )
        for ((state, tmpl) in
            mapOf(
                "completed" to Template.ChatCompleted,
                "failed" to Template.ChatFailed,
                "was cancelled" to Template.ChatCancelled,
            )) {
            val body = "A run in the watched chat thread $state."
            val msg = triggerMessage(origin, textPart(body))
            assertEquals(state, HistoryTrigger(expectedSource, true, tmpl), msg.trigger)
            assertEquals(state, body, msg.blocks.single().text)
        }
        val text = "Review the first item.\nThen update the checklist."
        val mention = chatThreadPart("Related chat")
        val file =
            """{"type":"file","fileId":"file-1","filenameSnapshot":"release.txt","contentType":"text/plain"}"""
        val forwarded = triggerMessage(origin, textPart(text), mention, file, type = "input.prompt")
        assertEquals(HistoryTrigger(expectedSource, false, null), forwarded.trigger)
        assertEquals(listOf(Text, Reference, Attachment), forwarded.blocks.map { it.kind })
        assertEquals(text, forwarded.blocks.first().text)
        assertEquals("Related chat", forwarded.blocks[1].title)
        assertEquals("release.txt", forwarded.blocks.last().attachment?.filename)
        assertNull(triggerMessage(mention, textPart(text), type = "input.prompt").trigger)
        assertEquals(
            ConversationLink.Chat(CHAT_IN_PROJECT, MessageLinkAnchor(nextRun, true)),
            expectedSource.destination(),
        )
        val output = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        val fork =
            """{"type":"chat_fork","threadId":"$CHAT_IN_PROJECT","runId":"$nextRun","eventId":"$output","titleSnapshot":"Release planning"}"""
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
        val slack = sourcePart("slack", ""","href":"https://app.slack.com/archives/C123/p456"""")
        val mcp = sourcePart("mcp", ""","clientName":"Release tools"""")
        val integration =
            checkNotNull(triggerMessage(slack, textPart(body), type = "input.prompt").trigger)
        assertFalse(integration.singleLine)
        assertEquals(
            "https://app.slack.com/archives/C123/p456",
            (integration.origin.destination() as? ConversationLink.Web)?.url.toString(),
        )
        val msg = triggerMessage(mcp, textPart(body), type = "input.prompt")
        val source = checkNotNull(msg.trigger).origin as HistoryTriggerOrigin.Integration
        assertEquals("Release tools", source.source.clientName)
        assertNull(source.destination())
        assertEquals(body, msg.blocks.single().text)
    }

    @Test
    fun sourcesAppearOnlyOnDeliveredAutomationsAndSkippedInputsStayOut() {
        val payload = userPayload(automation(), textPart("This workflow started on schedule."))
        val queued = ev("queued", 1, "input.automation", null, payload)
        val pending = transcript(queued)
        assertNull(pending.messages.single().trigger)
        assertEquals("Release checklist", pending.messages.single().queuedWorkflow?.name)
        val next =
            transcript(
                queued,
                ev("delivery", 2, "input.automation", payload = payload, revoke = queued.id),
            )
        assertTrue(next.pendingInputIds.isEmpty())
        assertEquals(Template.Scheduled, next.messages.single().trigger?.template)
        assertTrue(
            transcript(queued, ev("skip", 2, "input.rejected", null, payload, queued.id))
                .messages
                .isEmpty(),
        )
    }

    @Test
    fun chatResourcesUseTheFirstLaunchAndOnlyAdmittedWorkflowReferences() {
        val slackUrl = "https://app.slack.com/archives/channel/p123"
        val launch =
            auto(
                HISTORY_RUN,
                2,
                workflowPart(WORKFLOW_RELEASE, "Historical title"),
                sourcePart("slack", ""","href":"$slackUrl""""),
            )
        val queued = auto("queued", 1, workflowPart(WORKFLOW_SHARED, "Queued only"), run = null)
        val later =
            auto(
                nextRun,
                3,
                sourcePart("discord"),
                workflowPart(WORKFLOW_RELEASE, "Renamed"),
                run = nextRun,
            )
        val projected = checkNotNull(transcript(queued, launch, later).resources)
        assertEquals(ChatResourceOrigin.External("slack", slackUrl, null), projected.origin)
        assertEquals(setOf(WORKFLOW_RELEASE), projected.workflowIds)
    }

    @Test
    fun onlyAServerRecordedForwardInTheFirstLaunchIsAnOrigin() {
        val mention = chatThreadPart("Prior chat")
        val forwarded = chatThreadPart("Origin", nextRun)
        val launch = ev(HISTORY_RUN, 1, "input.prompt", payload = userPayload(mention, forwarded))
        assertEquals(
            ChatResourceOrigin.Forwarded(CHAT_IN_PROJECT, nextRun),
            transcript(launch).resources?.origin,
        )
        val plain = ev(HISTORY_RUN, 1, "input.prompt", payload = userPayload(mention))
        val steer = ev("steer", 2, "input.prompt", payload = userPayload(forwarded))
        assertNull(transcript(plain, steer).resources?.origin)
    }

    @Test
    fun searchTargetsTheDeliveredMessageWhenAnEarlierPromptIsStillQueued() {
        val delivered = input("delivered", 2)
        val history = transcript(input("queued", 1, null), delivered)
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
            assertEquals(reason, reason, transcript(row).messages.single().failureReason)
        }
    }

    @Test
    fun oomAndRequestTimeoutRetryWithoutInventingAccountOrResetHints() {
        for (reason in listOf("guest_memory_oom_killed", "provider_request_timeout")) {
            val recovery =
                classifyFailure(AssistantFailure.Run("failed", reason), RecoveryFramework.Codex)
            assertEquals(reason, FailureKind.Retryable, recovery.kind)
            assertTrue(reason, recovery.canContinue)
            assertNull(reason, recovery.framework)
            assertNull(reason, recovery.limit)
        }
    }

    @Test
    fun runFailuresIgnoreRetainedDiagnosticsWhileOutputErrorsRemainVisible() {
        for (payload in
            listOf("null", """{"content":"private diagnostic","error":"private diagnostic"}""")) {
            val decoded = ev("failed", 1, "run.failed", payload = payload)
            assertNull(payload, decoded.outputError)
            val failed = transcript(decoded)
            assertEquals(payload, Failed, failed.execution)
            assertEquals(payload, "run.failed", failed.messages.single().status)
            assertFalse(payload, failed.texts().any { "private diagnostic" in it })
        }
        val output = transcript(err("output", 1, "Ordinary output error"))
        assertTrue("Ordinary output error" in output.texts())
        val rejected =
            ev(
                "rejected",
                1,
                "input.rejected",
                run = null,
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Hello"}]},"error":"insufficient_credits"}""",
            )
        val pairedFailure =
            ev(
                "failure",
                2,
                "output.error",
                run = null,
                payload = """{"content":"Insufficient credits.","error":"insufficient_credits"}""",
            )
        val creditRejection = transcript(rejected, pairedFailure)
        val userBubble = creditRejection.messages.first()
        assertTrue(userBubble.rejected)
        assertEquals(listOf(HistoryBlock(Text, "Hello")), userBubble.blocks)
        val failureCard = creditRejection.messages.last()
        assertEquals("output.error", failureCard.status)
        assertEquals("insufficient_credits", failureCard.failureReason)
        assertEquals(listOf(HistoryBlock(Text, "Insufficient credits.")), failureCard.blocks)
    }

    @Test
    fun activeOutputTargetUsesNewestLiveRunLikeWeb() {
        val old = input("older", 1)
        val next = input("newer", 2, nextRun)
        val lateOld = ev("older-late", 3, "output.message")
        assertEquals(nextRun, transcript(old, next, lateOld).activeRunId)
        val terminal = ev("newer-terminal", 4, "run.completed", nextRun)
        assertEquals(
            HISTORY_RUN,
            transcript(old, next, lateOld, terminal, ev("still-older-late", 5, "output.message"))
                .activeRunId,
        )
        assertNull(
            transcript(old, next, terminal, ev("older-terminal", 5, "run.completed")).activeRunId,
        )
        assertEquals(
            nextRun,
            transcript(old, ev("new-output", 2, "output.message", nextRun)).activeRunId,
        )
        assertNull(transcript(input("queued", 1, null)).activeRunId)
    }

    @Test
    fun anInterruptStopsTheRunAndTheTerminalDoesNotDuplicateItsOutcome() {
        val prompt = input("prompt", 1)
        val partial = output("partial", 2, "Partial reply")
        val interrupt = ev("interrupt", 3, "control.interrupt")
        val stopped = transcript(prompt, partial, interrupt)
        assertEquals(Cancelled, stopped.execution)
        assertEquals(1, stopped.messages.count { it.status == "run.cancelled" })
        assertTrue("Partial reply" in stopped.texts())

        val confirmed =
            transcript(
                prompt,
                partial,
                interrupt,
                ev("terminal", 4, "run.cancelled", payload = """{"error":"Stopped by user"}"""),
            )
        assertEquals(Cancelled, confirmed.execution)
        assertEquals(1, confirmed.messages.count { it.status == "run.cancelled" })

        val lateStop =
            transcript(
                prompt,
                partial,
                ev("completed", 3, "run.completed"),
                ev("late-interrupt", 4, "control.interrupt"),
            )
        assertEquals(
            listOf("run.completed", "run.cancelled"),
            lateStop.messages.mapNotNull { it.status },
        )
        assertEquals(Cancelled, lateStop.execution)
    }

    @Test
    fun terminalOrderingKeepsOldActivityFromOverridingTheLatestRun() {
        val old = input("older", 1)
        val next = input("newer", 2, nextRun)
        assertEquals(
            Completed,
            transcript(old, next, ev("completed-newer", 3, "run.completed", nextRun)).execution,
        )
        assertEquals(
            Running,
            transcript(old, next, ev("completed-older", 3, "run.completed")).execution,
        )
    }

    @Test
    fun aLateTerminalFromAnOlderRunDoesNotReplaceTheLatestTurnOutcome() {
        val result =
            transcript(
                input("older", 1),
                input("newer", 2, nextRun),
                ev("failed-newer", 3, "run.failed", nextRun),
                ev("completed-older", 4, "run.completed"),
            )
        assertEquals("run.failed", result.messages.last().status)
        assertEquals(Failed, result.execution)
    }

    @Test
    fun pendingPromptsRemainInTheTranscriptWhileAutomationWaitsInTheQueue() {
        val waiting = input("waiting", 1, null)
        val reply = output("reply", 2, "Earlier work")
        val auto1 = auto("scheduled", 3, textPart("Scheduled work"), run = null)
        val auto2 = auto("a-later-automation", 4, textPart("Next scheduled work"), run = null)
        val result = transcript(waiting, reply, auto1, auto2)
        assertEquals(
            listOf("waiting", "reply", "scheduled", "a-later-automation"),
            result.messages.map { it.id },
        )
        assertFalse(result.messages.first().queued)
        assertTrue(result.messages.last().queued)
        assertEquals(setOf(waiting.id, auto1.id, auto2.id), result.pendingInputIds)
        assertEquals(Running, result.execution)
        assertEquals(Queued, transcript(waiting).execution)
    }

    @Test
    fun queuedAutomationWithoutAUserDocumentKeepsItsActionTarget() {
        val queued = ev("automation", 1, "input.automation", null)
        val pending = transcript(queued)
        assertEquals(setOf(queued.id), pending.pendingInputIds)
        val msg = pending.messages.single()
        assertEquals(queued.id, msg.id)
        assertTrue(msg.queued)
        assertTrue(msg.blocks.isEmpty())

        val consumed =
            transcript(queued, ev("delivered", 2, "input.automation", revoke = queued.id))
        assertTrue(consumed.pendingInputIds.isEmpty())
        assertTrue(consumed.messages.isEmpty())
    }

    @Test
    fun internalInputsDoNotBecomeUserTurnsAndAutomationErrorsRemainVisible() {
        val rejectedPayload =
            """{"userMessage":{"version":1,"parts":[${textPart("Scheduled work")}]},"error":"Automation unavailable"}"""
        val result =
            transcript(
                input("request", 1),
                ev(
                    "budget",
                    2,
                    "input.budget",
                    payload = userPayload(textPart("Internal time budget")),
                ),
                output("reply", 3, "Result"),
                ev("completed", 4, "run.completed"),
                auto("automation", 5, textPart("Scheduled work"), run = null),
                ev("automation-rejected", 6, "input.rejected", null, rejectedPayload, "automation"),
                err("automation-error", 7, "Automation unavailable", null),
            )
        assertEquals(
            listOf("request", "reply", "completed", "automation-error"),
            result.messages.map { it.id },
        )
        assertEquals("Automation unavailable", result.messages.last().blocks.single().text)
    }

    private fun automation(brief: String? = "Recorded summary") =
        """{"type":"automation","workflowName":"Release checklist","workflowId":"$WORKFLOW_RELEASE","automationBrief":${JsonPrimitive(brief)}}"""

    private fun workflowPart(id: String, name: String) =
        """{"type":"automation","workflowId":"$id","workflowName":"$name"}"""

    private fun chatThreadPart(title: String, runId: String? = null) =
        """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":"$title"${if (runId != null) ",\"runId\":\"$runId\"" else ""}}"""

    private fun sourcePart(kind: String, extra: String = "") =
        """{"type":"source","kind":"$kind"$extra}"""

    private fun textPart(text: String) = """{"type":"text","text":${JsonPrimitive(text)}}"""

    private fun userPayload(vararg parts: String) =
        """{"userMessage":{"version":1,"parts":[${parts.joinToString(",")}]}}"""

    private fun triggerMessage(vararg parts: String, type: String = "input.automation") =
        transcript(ev("trigger", 1, type, payload = userPayload(*parts))).messages.single()

    private fun HistoryMessage.workflowKind() =
        (trigger?.origin as? HistoryTriggerOrigin.Workflow)?.kind

    private fun HistoryTranscript.texts() = messages.flatMap { it.blocks }.map { it.text }

    private fun ev(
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

    private fun output(id: String, seq: Long, text: String) =
        ev(id, seq, "output.message", payload = """{"content":"$text"}""")

    private fun err(id: String, seq: Long, msg: String, run: String? = HISTORY_RUN) =
        ev(id, seq, "output.error", run, """{"error":"$msg"}""")

    private fun auto(id: String, seq: Long, vararg parts: String, run: String? = HISTORY_RUN) =
        ev(id, seq, "input.automation", run, userPayload(*parts))

    private fun input(id: String, seq: Long, run: String? = HISTORY_RUN) =
        ev(id, seq, "input.prompt", run, userPayload(textPart(id)))

    private fun transcript(vararg rows: HistoryEvent) =
        projectHistory(
            HistoryCheckpoint(
                CHAT_PERSONAL,
                rows.toList(),
                HistoryCursor(rows.last().id, rows.last().seqId),
            ),
        )
}
