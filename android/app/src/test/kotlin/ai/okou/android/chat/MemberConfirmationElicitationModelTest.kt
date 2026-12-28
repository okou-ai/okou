package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.auth.FeatureSwitchSnapshot
import ai.okou.android.chat.FollowupState.*
import ai.okou.android.chat.MemberConfirmationState.*
import ai.okou.android.connectors.*
import ai.okou.android.connectors.MemberConfirmationCallback as Confirmation
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

private fun Confirmation.toElicitation(): ElicitationConfirmationCallback =
    ElicitationConfirmationCallback(message = message, refused = refused)

@OptIn(ExperimentalCoroutinesApi::class)
internal abstract class MemberConfirmationModelTestFixture {
    protected val request = memberConfirmationFixtureRequest()

    protected fun httpFail(code: Int): Nothing = throw ApiFailure.Http(code, null, null, null)

    protected fun networkFail(message: String): Nothing =
        throw ApiFailure.Network(IOException(message))

    protected inner class Env(
        val scope: TestScope,
        val composer: RecordingChatComposerService,
        val backend: FakeMemberConfirmationBackend,
        val model: ElicitationActionModel,
        val history: MutableStateFlow<ConversationUiState>,
        val accepted: List<String>,
    ) {
        fun onRead(block: suspend () -> MemberConfirmationForm<McpElicitationPayload>) {
            backend.onRead = { _, _ -> block() }
        }

        fun onAnswer(block: suspend () -> Confirmation) {
            backend.onAnswer = { _, _, _, _ -> block() }
        }

        fun activate(r: ElicitationActionRequest = request) = runStep { model.activate(r) }

        fun deactivate(r: ElicitationActionRequest = request) = runStep { model.deactivate(r) }

        fun submit(r: ElicitationActionRequest = request) = runStep { model.submit(r) }

        fun notifySaved() = runStep {
            model.notifySavedDecision(request)
        }

        fun resync() = runStep { model.onChatChanges(ChatChanges(resync = true)) }

        fun activateEmptyPending(): McpElicitationPayload {
            val payload = memberPayload(fields = "", required = "")
            onRead { pendingMemberForm(payload) }
            activate()
            return payload
        }

        fun activateGrant(): ElicitationActionRequest {
            val grant = memberGrantRequest()
            onRead { memberGrantForm() }
            activate(grant)
            return grant
        }

        fun runCurrent() = scope.runCurrent()

        inline fun runStep(action: () -> Unit) = scope.runStep(action)

        fun advanceTimeBy(delayTimeMillis: Long) = scope.advanceTimeBy(delayTimeMillis)

        suspend fun card(r: ElicitationActionRequest = request) = model.observe(r).first()
    }

    protected fun runWithModel(
        withService: Boolean = true,
        onSessionFailure: (ApiFailure) -> Unit = { throw it },
        switches: FeatureSwitchSnapshot = FeatureSwitchSnapshot(),
        block: suspend Env.() -> Unit,
    ) {
        val composer = RecordingChatComposerService()
        val backend = FakeMemberConfirmationBackend()
        val history = MutableStateFlow(ConversationUiState())
        val accepted = mutableListOf<String>()
        runActionCardModelTest(
            key = "elicitation",
            build = { scope ->
                val elicitationActionModel =
                    ElicitationActionModel(
                        composer = composer,
                        history = history,
                        onAccepted = { accepted += it },
                        onSessionFailure = onSessionFailure,
                        scope = scope,
                        memberConfirmations =
                            if (withService) backend.service().elicitationClient else null,
                        featureSwitches = MutableStateFlow(switches),
                    )
                ConversationActionCardStores(elicitationActions = elicitationActionModel)
            },
        ) { cards ->
            Env(this, composer, backend, checkNotNull(cards.elicitationActions), history, accepted)
                .block()
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class MemberConfirmationElicitationModelTest : MemberConfirmationModelTestFixture() {

    @Test
    fun chatFormsNeverAllowsWriteInsForMemberProviderOrToolDecisions() {
        val switches =
            FeatureSwitchSnapshot(full = setOf("chatForms", "_googleDriveOAuthRemediation"))
        for (source in listOf("google-drive", "other-service")) runWithModel(switches = switches) {
            onRead { pendingMemberForm(memberPayload(source = source)) }
            activate()
            val state = card()
            assertEquals(source == "google-drive", state.workspaceApproval != null)
            assertNull(state.inlineWriteIn)
            model.selectInlineChoice(request, JsonPrimitive("other"))
            submit()
            assertAllTrue(backend.answers.isEmpty(), composer.writes.isEmpty())
        }
        runWithModel(switches = switches) {
            val grant = activateGrant()
            assertNull(card(grant).inlineWriteIn)
            model.selectInlineChoice(grant, JsonPrimitive("other"))
            submit(grant)
            assertEquals(0, backend.reverifyCount)
            assertAllTrue(backend.answers.isEmpty(), composer.writes.isEmpty())
        }
    }

    @Test
    fun duplicateActivationSharesReadSkipsReceiptsAndFailsClosedWithoutService() {
        runWithModel {
            model.activate(request)
            activate()
            assertTrue(composer.observations.isEmpty())
            assertNull(card().readStatus)
            assertTrue(card().memberConfirmation is Pending)
            assertEquals(1, backend.reads.size)
            assertTrue(backend.answers.isEmpty())
            assertEquals(0, backend.reverifyCount)
        }
        runWithModel {
            history.value = historyWithInput(request.threadId, request.requestId)
            activate()
            assertEquals(Sent, card().entry)
            assertTrue(backend.reads.isEmpty())
        }
        runWithModel(withService = false) {
            activate()
            assertEquals(Unavailable, card().memberConfirmation)
        }
    }

    @Test
    fun loadHandlesTransientErrorsRetryUnavailableAnsweredAndSessionFailure() {
        val sessionFailures = mutableListOf<ApiFailure>()
        runWithModel(onSessionFailure = { sessionFailures += it }) {
            onRead { networkFail("offline") }
            model.activate(request)
            advanceTimeBy(6_000L)
            runCurrent()
            assertEquals(3, backend.reads.size)
            assertEquals(LoadFailed, card().memberConfirmation)

            onRead { httpFail(401) }
            resync()
            assertEquals(1, sessionFailures.size)
            assertEquals(Unloaded, card().memberConfirmation)

            val loaded = memberPayload()
            onRead { pendingMemberForm(loaded) }
            resync()
            val pending = card().memberConfirmation as Pending
            assertEquals(loaded, pending.payload)
            assertEquals("google-drive · share · user@example.com", pending.payload.toolContext)
        }
        runWithModel {
            onRead { httpFail(404) }
            activate()
            assertEquals(Unavailable, card().memberConfirmation)
        }
        runWithModel {
            val callback = Confirmation("Already refused", refused = true)
            onRead { answeredMemberForm(callback) }
            activate()
            val state = card()
            assertEquals(
                Answered(memberPayload(), callback.toElicitation()),
                state.memberConfirmation,
            )
            assertEquals(Idle, state.entry)
            assertTrue(composer.writes.isEmpty())
        }
    }

    @Test
    fun okouAcceptReverifiesBeforeAnsweringAndSendsServerCallbackMessage() = runWithModel {
        val callback = Confirmation("Authoritative callback text", refused = false)
        onAnswer { callback }
        val grant = activateGrant()

        model.selectInlineChoice(grant, JsonPrimitive("24h"))
        submit(grant)

        assertEquals(listOf("read", "reverify", "answer:accept"), backend.events)
        val answer = backend.answers.single()
        assertEquals(grant.threadId, answer.threadId)
        assertEquals(grant.requestId, answer.requestId)
        assertEquals(MemberConfirmationTestToken, answer.token)
        assertEquals(grant.payload.grant?.toMemberToolGrant(), answer.grant)
        val expected = JsonObject(mapOf("duration" to JsonPrimitive("24h")))
        assertEquals(expected, (answer.response as ElicitationResponse.Accept).content)
        val sent = composer.writes.single()
        assertEquals(grant.requestId, sent.clientEventId)
        assertEquals(grant.requestId, sent.chatThreadSortEventId)
        assertEquals("Authoritative callback text", sent.prompt)
        val expectedValue =
            questionAnswerDocument("Authoritative callback text", "I approved this request.")
        assertEquals(expectedValue, sent.userMessage)
        assertEquals(Sent, card(grant).entry)
        assertEquals(listOf(grant.threadId), accepted)
    }

    @Test
    fun okouDeclineAndCancelAndProviderAcceptSkipReverification() {
        for ((source, action) in
            listOf(
                MemberConfirmationSource.Okou to "decline",
                MemberConfirmationSource.Okou to "cancel",
                MemberConfirmationSource.Provider to "accept",
            )) runWithModel {
            val target =
                if (source == MemberConfirmationSource.Okou) {
                    activateGrant()
                } else {
                    activateEmptyPending()
                    request
                }

            when (action) {
                "decline" -> model.decline(target)
                "cancel" -> model.cancelRequest(target)
                "accept" -> model.submit(target)
            }
            runCurrent()

            assertEquals("$source/$action", 0, backend.reverifyCount)
            assertEquals(target.payload.grant?.toMemberToolGrant(), backend.answers.single().grant)
            assertEquals("$source/$action", action, backend.answers.single().response.action)
            assertEquals("$source/$action", Sent, card(target).entry)
            assertEquals("$source/$action", 1, composer.writes.size)
        }
    }

    @Test
    fun reverificationCancellationAndFailureKeepDraftIntactWithoutMarkingUnconfirmed() =
        runWithModel {
            val grant = activateGrant()
            model.selectInlineChoice(grant, JsonPrimitive("7d"))

            backend.onReverify = { throw CancellationException("User cancelled") }
            submit(grant)
            val afterCancel = card(grant)
            assertEquals(Idle, afterCancel.entry)
            assertEquals(JsonPrimitive("7d"), afterCancel.inlineDraft["duration"])
            val actual = (afterCancel.memberConfirmation as Pending).answerStatus
            assertEquals(MemberAnswerStatus.Ready, actual)
            assertTrue(backend.answers.isEmpty())

            backend.onReverify = { networkFail("reverify failed") }
            submit(grant)
            val afterError = card(grant)
            assertEquals(Failed, afterError.entry)
            assertEquals(JsonPrimitive("7d"), afterError.inlineDraft["duration"])
            val actualAnswerStatus = (afterError.memberConfirmation as Pending).answerStatus
            assertEquals(MemberAnswerStatus.Ready, actualAnswerStatus)
            assertTrue(backend.answers.isEmpty())

            backend.onReverify = {}
            submit(grant)
            assertEquals(Sent, card(grant).entry)
            assertEquals(1, backend.answers.size)
        }

    @Test
    fun chatSendFailureAfterAnswerClosesEditorAndNotifiesWithoutReSubmitting() = runWithModel {
        val fields = """"reason":{"type":"string","title":"Reason"}"""
        val formPayload = memberPayload(fields = fields, required = """"reason"""")
        onRead { pendingMemberForm(formPayload) }
        val callback = Confirmation("Saved approval body", refused = false)
        onAnswer { callback }
        activate()
        assertTrue(model.open(request))
        model.edit(request, "reason", JsonPrimitive("Quarterly audit"))

        composer.send = { networkFail("Chat send failed") }
        submit()

        val failed = card()
        assertEquals(Failed, failed.entry)
        assertNull(failed.editor)
        assertEquals(Answered(formPayload, callback.toElicitation()), failed.memberConfirmation)
        assertEquals(0, backend.reverifyCount)
        assertEquals(1, backend.answers.size)

        composer.send = {}
        notifySaved()

        assertEquals(Sent, card().entry)
        assertEquals(0, backend.reverifyCount)
        assertEquals(1, backend.answers.size)
        assertEquals(2, composer.writes.size)
        val lastWrite = composer.writes.last()
        assertEquals("Saved approval body", lastWrite.prompt)
        val expected = questionAnswerDocument("Saved approval body", "I approved this request.")
        assertEquals(expected, lastWrite.userMessage)
        assertEquals(request.requestId, lastWrite.clientEventId)
    }

    @Test
    fun ambiguousPostFailureReconcilesViaReadFormBeforeRetrying() {
        runWithModel {
            val savedCallback = Confirmation("Server already saved", refused = false)
            val grant = activateGrant()

            onAnswer { networkFail("Lost reply") }
            submit(grant)
            val afterDrop = card(grant)
            assertEquals(Failed, afterDrop.entry)
            val actualAnswerStatus = (afterDrop.memberConfirmation as Pending).answerStatus
            assertEquals(MemberAnswerStatus.Unconfirmed, actualAnswerStatus)

            // Server already recorded the answer: reconcile without re-verifying or re-POSTing.
            onRead { answeredMemberForm(savedCallback, memberGrantForm().payload) }
            submit(grant)
            val reconciled = card(grant)
            assertEquals(Idle, reconciled.entry)
            val expected = Answered(memberGrantForm().payload, savedCallback.toElicitation())
            assertEquals(expected, reconciled.memberConfirmation)
            assertEachCount(1, backend.reverifyCount, backend.answers.size)
            assertTrue(composer.writes.isEmpty())
        }
        runWithModel {
            val grant = activateGrant()

            onAnswer { networkFail("Dropped") }
            submit(grant)

            // Server still pending: retry reconciles via readForm then re-submits cleanly.
            onAnswer { Confirmation("Submitted on retry", refused = false) }
            submit(grant)
            val expectedValue =
                listOf("read", "reverify", "answer:accept", "read", "reverify", "answer:accept")
            assertEquals(expectedValue, backend.events)
            assertEquals(Sent, card(grant).entry)
            assertEquals("Submitted on retry", composer.writes.single().prompt)
        }
    }

    @Test
    fun post404And409RecoverASavedDecisionOrMarkItUnavailable() {
        runWithModel {
            val payload = activateEmptyPending()
            val callback = Confirmation("Answered elsewhere", refused = true)

            onAnswer { httpFail(404) }
            onRead { answeredMemberForm(callback, payload) }
            submit()
            assertEquals(Idle, card().entry)
            assertEquals(Answered(payload, callback.toElicitation()), card().memberConfirmation)
            assertTrue(composer.writes.isEmpty())
        }
        runWithModel {
            activateEmptyPending()
            onAnswer { httpFail(404) }
            onRead { httpFail(404) }
            submit()
            assertEquals(Idle, card().entry)
            assertEquals(Unavailable, card().memberConfirmation)
        }
        runWithModel {
            activateEmptyPending()
            onAnswer { httpFail(409) }
            submit()
            assertTrue(card().isUnavailable)
            submit()
            assertEquals(1, backend.answers.size)
        }
    }

    @Test
    fun rejectionSurvivesAnInterruptedStatusReadWithoutRepeatingTheGrant() = runWithModel {
        val grant = activateGrant()
        onAnswer { httpFail(409) }
        onRead { networkFail("Offline") }
        submit(grant)
        advanceTimeBy(6_000)
        assertEquals(3, backend.reads.size)
        runCurrent()
        assertEquals(4, backend.reads.size)
        assertEquals(Failed, card(grant).entry)
        onRead { memberGrantForm() }
        submit(grant)
        assertTrue(card(grant).isUnavailable)
        assertEachCount(1, backend.reverifyCount, backend.answers.size)
        assertTrue(composer.writes.isEmpty())
    }

    @Test
    fun changedTokenAfterAnAmbiguousWriteDoesNotAuthorizeASecondAnswer() = runWithModel {
        val grant = activateGrant()
        onAnswer { networkFail("Dropped") }
        submit(grant)
        onRead { memberGrantForm().copy(token = "22222222-3333-4444-8444-555555555555") }
        submit(grant)
        assertTrue(card(grant).isUnavailable)
        assertEquals(1, backend.answers.size)
    }

    @Test
    fun savedDecisionChecksForAChatReceiptOutsideLoadedHistory() = runWithModel {
        onRead { answeredMemberForm("Saved", refused = false) }
        composer.observe = { threadId, eventId ->
            InputObservation(threadId, eventId, TextDisposition.Queued)
        }
        activate()
        assertEquals(Sent, card().entry)
        notifySaved()
        assertTrue(composer.writes.isEmpty())
    }

    @Test
    fun duplicateLinksShareLoadedStateEditorAndSubmission() = runWithModel {
        val second = memberConfirmationFixtureRequest("""{"confirmation":"member","v":1}""")
        val fields = """"note":{"type":"string","title":"Note"}"""
        val payload = memberPayload(fields = fields, required = """"note"""")
        onRead { pendingMemberForm(payload) }
        model.activate(request)
        activate(second)

        assertEquals(card(request).memberConfirmation, card(second).memberConfirmation)
        assertTrue(model.open(request))
        assertEquals(card(request).editor, card(second).editor)
        model.edit(second, "note", JsonPrimitive("Shared edit"))
        submit(second)

        assertEachCount(1, backend.reads.size, backend.answers.size)
        assertEquals(Sent, card(request).entry)
        assertEquals(Sent, card(second).entry)
    }

    @Test
    fun passiveReceiptDuringConflictRecoveryIsNotOverwrittenWithIdle() = runWithModel {
        val payload = activateEmptyPending()
        val readGate = CompletableDeferred<Unit>()

        onAnswer { httpFail(404) }
        onRead {
            readGate.await()
            answeredMemberForm("Saved elsewhere", refused = false, payload = payload)
        }
        submit()

        history.value =
            historyWithInput(request.threadId, request.requestId, FollowupDelivery.Revoked)
        runStep { readGate.complete(Unit) }

        runStep { history.value = ConversationUiState() }
        assertEquals(Revoked, card().entry)
    }

    @Test
    fun passiveReceiptDuringReverifyAbortsBeforeAnsweringForm() = runWithModel {
        val grant = activateGrant()
        val reverifyGate = CompletableDeferred<Unit>()
        backend.onReverify = { reverifyGate.await() }
        submit(grant)
        completeOnExit(reverifyGate) {
            history.value =
                historyWithInput(grant.threadId, grant.requestId, FollowupDelivery.Revoked)
        }
        runCurrent()

        runStep { history.value = ConversationUiState() }
        assertEquals(Revoked, card(grant).entry)
        assertEquals(1, backend.reverifyCount)
        assertAllTrue(backend.answers.isEmpty(), composer.writes.isEmpty())
    }

    @Test
    fun actionsAreBlockedBeforeAuthoritativePayloadLoads() = runWithModel {
        val spoofed = memberGrantRequest()
        model.activate(spoofed)
        assertFalse(model.open(spoofed))
        model.selectInlineChoice(spoofed, JsonPrimitive("x"))
        model.submit(spoofed)
        model.decline(spoofed)
        model.cancelRequest(spoofed)
        runStep { model.notifySavedDecision(spoofed) }

        assertEquals(1, backend.reads.size)
        assertEquals(Unavailable, card(spoofed).memberConfirmation)
        assertAllTrue(backend.answers.isEmpty(), composer.writes.isEmpty())
        assertNull(card(spoofed).editor)
    }

    @Test
    fun serviceRoundTripsToolFormReverifyAndAnswerOverHttp() = runTest {
        var reverified = false
        MockWebServer().use { server ->
            val tokens =
                object : WorkspaceTokenProvider {
                    override suspend fun token() = "session-token"

                    override suspend fun reverify(required: suspend () -> Boolean) {
                        reverified = true
                        assertFalse(required())
                    }
                }
            ApiClient(server.url("/"), tokens, version = "0.1.0", allowLoopbackCleartext = true)
                .use { api ->
                    val connectors = ConnectorService(api.transport, api::reverify)
                    val service = MemberConfirmationService(connectors.memberConfirmations)
                    val jsonText =
                        """{"payload":{"v":1,"source":"Okou","grant":{"slug":"google-drive","toolName":"share"},"title":"Allow connector tool?","message":"Allow google-drive to use share across your accounts and chats?","requestedSchema":{"type":"object","properties":{"duration":{"type":"string","title":"Allow for","enum":["1h","24h","7d","always"],"enumNames":["1 hour","24 hours","7 days","Always"],"default":"1h"}},"required":["duration"]}},"token":"$MemberConfirmationTestToken","source":"okou"}"""
                    server.enqueueJson(jsonText, """{"enabled":true,"required":false}""")
                    server.enqueueJson(
                        """{"message":"Approved share.","refused":false}""",
                        """{"payload":{"v":1,"source":"google-drive","toolContext":"google-drive · share · drive · user@example.com","message":"Allow sharing?","requestedSchema":{"type":"object","properties":{}}},"callback":{"message":"Refused share.","refused":true}}""",
                    )
                    server.enqueueJson(
                        """{"payload":{"v":1,"confirmation":"member","message":"Invalid","requestedSchema":{"type":"object","properties":{}}},"token":"$MemberConfirmationTestToken","source":"okou"}""",
                    )

                    val pending =
                        service.readForm(CHAT_PERSONAL, ElicitationTestId)
                            as ElicitationConfirmationForm.Pending
                    assertEquals(MemberConfirmationTestToken, pending.token)
                    assertEquals(ElicitationConfirmationSource.Okou, pending.source)
                    assertEquals(
                        JsonPrimitive("1h"),
                        pending.payload.schema.fields.getValue("duration").default,
                    )

                    service.reverify()
                    assertTrue(reverified)

                    val callback =
                        service.answerForm(
                            CHAT_PERSONAL,
                            ElicitationTestId,
                            pending.token,
                            ElicitationResponse.Accept(
                                JsonObject(mapOf("duration" to JsonPrimitive("24h"))),
                            ),
                            pending.payload.grant,
                        )
                    assertEquals(
                        ElicitationConfirmationCallback("Approved share.", false),
                        callback,
                    )

                    val answered =
                        service.readForm(CHAT_PERSONAL, "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
                            as ElicitationConfirmationForm.Answered
                    val expectedText = "google-drive · share · drive · user@example.com"
                    assertEquals(expectedText, answered.payload.toolContext)
                    assertEquals(
                        ElicitationConfirmationCallback("Refused share.", true),
                        answered.callback,
                    )

                    val badPayloadError = runCatching {
                        service.readForm(CHAT_PERSONAL, ElicitationTestId)
                    }
                        .exceptionOrNull()
                    assertTrue(badPayloadError is ApiFailure.IncompatibleResponse)

                    val getRequest =
                        server.requireRequest(
                            "GET",
                            "/api/mcp-connectors/tools/form?requestId=$ElicitationTestId&threadId=$CHAT_PERSONAL",
                        )
                    assertEquals("Bearer session-token", getRequest.getHeader("Authorization"))

                    assertEquals("/api/org/reverification", server.requireRequest().path)

                    val postRequest =
                        server.requireRequest("POST", "/api/mcp-connectors/tools/answer")
                    assertEquals("Bearer session-token", postRequest.getHeader("Authorization"))
                    assertEquals(
                        Json.parseToJsonElement(
                            """{"requestId":"$ElicitationTestId","threadId":"$CHAT_PERSONAL","token":"$MemberConfirmationTestToken","grant":{"slug":"google-drive","toolName":"share"},"answer":{"action":"accept","content":{"duration":"24h"}}}""",
                        ),
                        Json.parseToJsonElement(postRequest.body.readUtf8()),
                    )

                    // Drain the two readForm requests above, then verify decline/cancel omit
                    // content.
                    repeat(2) { server.requireRequest() }
                    for (response in
                        listOf(ElicitationResponse.Decline, ElicitationResponse.Cancel)) {
                        server.enqueueJson("""{"message":"Refused.","refused":true}""")
                        service.answerForm(
                            CHAT_PERSONAL,
                            ElicitationTestId,
                            MemberConfirmationTestToken,
                            response,
                            grant = null,
                        )
                        val body = Json.parseToJsonElement(server.requireRequest().body.readUtf8())
                        val expected =
                            Json.parseToJsonElement("""{"action":"${response.action}"}""")
                        assertEquals(expected, body.jsonObject.getValue("answer"))
                    }
                }
        }
    }

    @Test
    fun memberFormRetryCoversResyncDuringBackoff() = runWithModel {
        val times = mutableListOf<Long>()
        val loaded = memberPayload()
        onRead {
            times += scope.testScheduler.currentTime
            if (times.size == 1) networkFail("offline")
            pendingMemberForm(loaded)
        }
        activate()
        advanceTimeBy(1_000L)
        resync()
        assertEquals(listOf(0L), times)
        assertEquals(Loading, card().memberConfirmation)

        scope.advanceAndRun(2_000L)
        assertEquals(listOf(0L, 3_000L), times)
        assertEquals(loaded, (card().memberConfirmation as Pending).payload)
    }

    @Test
    fun forbidden403MarksConfirmationUnavailableAndClosesEditorAcrossLoadRespondAndReconcile() {
        val fields = """"reason":{"type":"string","title":"Reason"}"""
        val formPayload = memberPayload(fields = fields, required = """"reason"""")
        fun assertSubmitForbidden(
            configure: Env.() -> Unit,
            verify: () -> Unit = {},
        ) = runWithModel {
            onRead { pendingMemberForm(formPayload) }
            configure()
            activate()
            assertTrue(model.open(request))
            model.edit(request, "reason", JsonPrimitive("approved"))
            submit()
            verify()
            assertEquals(Unavailable, card().memberConfirmation)
            assertNull(card().editor)
        }
        // Load 403 -> Unavailable
        runWithModel {
            onRead { httpFail(403) }
            activate()
            assertEquals(Unavailable, card().memberConfirmation)
        }
        runWithModel {
            val grant = activateGrant()
            backend.onReverify = { httpFail(403) }
            submit(grant)
            assertEquals(Unavailable, card(grant).memberConfirmation)
            assertTrue(backend.answers.isEmpty())
        }
        // Answer 403 -> Unavailable + closes editor
        assertSubmitForbidden({ onAnswer { httpFail(403) } })
        // Reconcile 403 after 409 -> Unavailable + closes editor
        var reads = 0
        assertSubmitForbidden(
            configure = {
                onRead { if (++reads == 1) pendingMemberForm(formPayload) else httpFail(403) }
                onAnswer { httpFail(409) }
            },
            verify = { assertEquals(2, reads) },
        )
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class MemberConfirmationRefreshModelTest : MemberConfirmationModelTestFixture() {
    private val formPayload =
        memberPayload(
            fields = """"reason":{"type":"string","title":"Reason"}""",
            required = """"reason"""",
        )

    @Test
    fun resyncDoesNotRestartRateLimitedFormReads() = runWithModel {
        val times = mutableListOf<Long>()
        onRead {
            times += scope.testScheduler.currentTime
            throw httpError(429, retryAfter = 9)
        }
        activate()
        advanceTimeBy(1_000L)
        resync()
        scope.advanceUntilIdle()

        assertEquals(listOf(0L, 9_000L, 18_000L), times)
        assertEquals(LoadFailed, card().memberConfirmation)
    }

    @Test
    fun resyncAfterRetryDispatchPicksUpOneNewAnswer() = runWithModel {
        val times = mutableListOf<Long>()
        val retry = SuspendGate()
        val callback = Confirmation("Saved elsewhere", refused = false)
        onRead {
            times += scope.testScheduler.currentTime
            when (times.size) {
                1 -> networkFail("offline")
                2 -> {
                    retry.hold()
                    pendingMemberForm()
                }
                else -> answeredMemberForm(callback)
            }
        }
        completeOnExit(retry.release) {
            activate()
            advanceTimeBy(3_500L)
            assertTrue(retry.started.isCompleted)
            repeat(2) { resync() }
        }
        runCurrent()

        assertEquals(listOf(0L, 3_000L, 3_500L), times)
        assertEquals(Answered(memberPayload(), callback.toElicitation()), card().memberConfirmation)
        assertTrue(backend.answers.isEmpty())
    }

    @Test
    fun memberDenialOrSessionLossStopsAQueuedResync() {
        val update = ApiFailure.UpdateRequired(RequiredUpdate("0.4.0"))
        for (failure in
            listOf(httpError(403), httpError(404), httpError(410), httpError(401), update)) {
            val sessions = mutableListOf<ApiFailure>()
            runWithModel(onSessionFailure = { sessions += it }) {
                val gate = SuspendGate()
                val times = mutableListOf<Long>()
                onRead {
                    times += scope.testScheduler.currentTime
                    gate.hold()
                    throw failure
                }
                completeOnExit(gate.release) {
                    activate()
                    advanceTimeBy(1_000L)
                    resync()
                }
                scope.advanceUntilIdle()

                assertEquals(listOf(0L), times)
                if (failure is ApiFailure.Http && failure.status != 401) {
                    assertEquals(Unavailable, card().memberConfirmation)
                    assertTrue(sessions.isEmpty())
                } else {
                    assertEquals(Unloaded, card().memberConfirmation)
                    assertEquals(listOf(failure), sessions)
                }
            }
        }
    }

    @Test
    fun resyncDuringReceiptBackoffDoesNotRestartTheAnsweredForm() = runWithModel {
        val times = mutableListOf<Long>()
        onRead { answeredMemberForm(Confirmation("Saved elsewhere", refused = false)) }
        composer.observe = { _, _ ->
            times += scope.testScheduler.currentTime
            throw httpError(429, retryAfter = 9)
        }
        activate()
        advanceTimeBy(1_000L)
        resync()
        scope.advanceUntilIdle()

        assertEquals(1, backend.reads.size)
        assertEquals(listOf(0L, 9_000L, 18_000L), times)
        assertEquals(LoadFailed, card().memberConfirmation)
        assertTrue(backend.answers.isEmpty())
    }

    @Test
    fun resyncAndResumeAfterLastCopyLeavesRecheckPendingAndCloseEditorWhenExpired() {
        runWithModel {
            val second = memberConfirmationFixtureRequest("""{"confirmation":"member","v":1}""")
            onRead { pendingMemberForm(formPayload) }
            model.activate(request)
            activate(second)
            assertEquals(1, backend.reads.size)

            assertTrue(model.open(request))
            model.edit(request, "reason", JsonPrimitive("Quarterly audit"))
            val input = checkNotNull(card().editor?.textInputs?.get("reason"))
            assertEquals("Quarterly audit", input.state.text.toString())

            // Leaving one of two visible copies does not trigger a re-read on return.
            deactivate(request)
            activate(request)
            assertEquals(1, backend.reads.size)

            // Leaving the last visible copy and returning revalidates while preserving edits.
            deactivate(request)
            deactivate(second)
            activate(request)
            assertEquals(2, backend.reads.size)
            assertTrue(card().memberConfirmation is Pending)
            assertEquals("Quarterly audit", input.state.text.toString())
            assertNotNull(card().editor)

            // A 410 on resync marks the request unavailable, closes and clears the editor.
            onRead { httpFail(410) }
            resync()
            assertEquals(3, backend.reads.size)
            assertTrue(card().isUnavailable)
            assertEquals(Unavailable, card().memberConfirmation)
            assertNull(card().editor)
            assertEquals("", input.state.text.toString())

            // Terminal unavailability does not re-read on further resync or resume.
            resync()
            deactivate()
            activate()
            assertEquals(3, backend.reads.size)
        }
        // Resume after pause also detects 410 expiration without an intervening resync.
        runWithModel {
            onRead { pendingMemberForm(formPayload) }
            activate()
            assertTrue(model.open(request))
            model.edit(request, "reason", JsonPrimitive("Audit"))
            onRead { httpFail(410) }
            deactivate()
            activate()
            assertEquals(2, backend.reads.size)
            assertTrue(card().isUnavailable)
            assertNull(card().editor)
        }
    }

    @Test
    fun heldInitialReadCoalescesMultipleResyncsIntoAtMostOneFollowUpAndCancelsWhenHidden() {
        runWithModel {
            val firstGate = CompletableDeferred<Unit>()
            var reads = 0
            onRead {
                if (++reads == 1) {
                    firstGate.await()
                    pendingMemberForm()
                } else {
                    httpFail(410)
                }
            }
            completeOnExit(firstGate) {
                activate()
                assertEquals(1, backend.reads.size)
                assertEquals(Loading, card().memberConfirmation)
                resync()
                resync()
                resync()
                assertEquals(1, backend.reads.size)
            }
            runCurrent()
            assertEquals(2, backend.reads.size)
            assertEquals(Unavailable, card().memberConfirmation)
        }
        runWithModel {
            val firstGate = CompletableDeferred<Unit>()
            val callback = Confirmation("Saved elsewhere", refused = false)
            onRead {
                firstGate.await()
                answeredMemberForm(callback)
            }
            completeOnExit(firstGate) {
                activate()
                resync()
                resync()
                assertEquals(1, backend.reads.size)
            }
            runCurrent()
            assertEquals(1, backend.reads.size)
            assertEquals(
                Answered(memberPayload(), callback.toElicitation()),
                card().memberConfirmation,
            )
        }
        runWithModel {
            val firstGate = CompletableDeferred<Unit>()
            var reads = 0
            onRead {
                if (++reads == 1) {
                    firstGate.await()
                    pendingMemberForm()
                } else {
                    pendingMemberForm()
                }
            }
            completeOnExit(firstGate) {
                activate()
                resync()
                assertEquals(Loading, card().memberConfirmation)
                deactivate()
                assertEquals(Unloaded, card().memberConfirmation)
            }
            runCurrent()
            assertEquals(1, backend.reads.size)
            assertEquals(Unloaded, card().memberConfirmation)

            activate()
            assertEquals(2, backend.reads.size)
            assertTrue(card().memberConfirmation is Pending)
        }
    }

    @Test
    fun revalidationAdoptsSavedAnswerFromAnotherClientAndSkipsFurtherReads() {
        runWithModel {
            val callback = Confirmation("Saved on web", refused = false)
            onRead { pendingMemberForm(formPayload) }
            activate()
            assertTrue(model.open(request))
            model.edit(request, "reason", JsonPrimitive("Draft"))
            val input = checkNotNull(card().editor?.textInputs?.get("reason"))

            onRead { answeredMemberForm(callback, formPayload) }
            val receipt = SuspendGate()
            composer.observe = { threadId, eventId ->
                receipt.hold()
                InputObservation(threadId, eventId, null)
            }
            completeOnExit(receipt.release) {
                resync()
                assertTrue(receipt.started.isCompleted)
                assertEquals(Loading, card().memberConfirmation)
                assertNull(card().editor)
                assertEquals("", input.state.text.toString())
                submit()
                resync()
                assertTrue(backend.answers.isEmpty())
                assertTrue(composer.writes.isEmpty())
            }
            runCurrent()
            val answered = card()
            assertEquals(2, backend.reads.size)
            assertEquals(1, composer.observations.size)
            assertEquals(
                Answered(formPayload, callback.toElicitation()),
                answered.memberConfirmation,
            )
            assertEquals(Idle, answered.entry)
            assertNull(answered.editor)

            // Answered confirmations are not re-read via readForm on resync or resume.
            resync()
            deactivate()
            activate()
            assertEquals(2, backend.reads.size)

            notifySaved()
            assertEquals(Sent, card().entry)
            assertTrue(backend.answers.isEmpty())
            assertEquals("Saved on web", composer.writes.single().prompt)
        }
        runWithModel {
            onRead { pendingMemberForm(formPayload) }
            activate()
            assertTrue(model.open(request))
            onRead { answeredMemberForm("Delivered elsewhere", refused = false, formPayload) }
            composer.observe = { threadId, eventId ->
                InputObservation(threadId, eventId, TextDisposition.Queued)
            }
            deactivate()
            activate()
            assertEquals(Sent, card().entry)
            assertNull(card().editor)
            notifySaved()
            assertTrue(composer.writes.isEmpty())
        }
    }

    @Test
    fun mismatchedTargetBecomesUnavailableAndClosesEditorWhileValidAndTransientFailureKeepEdits() {
        runWithModel {
            val grant = activateGrant()
            model.selectInlineChoice(grant, JsonPrimitive("24h"))

            // Same form on resync preserves inline selection.
            resync()
            assertEquals(2, backend.reads.size)
            assertEquals(JsonPrimitive("24h"), card(grant).inlineDraft["duration"])

            // Transient refresh failure preserves the usable pending grant and selection.
            onRead { networkFail("offline") }
            model.onChatChanges(ChatChanges(resync = true))
            advanceTimeBy(6_000L)
            runCurrent()
            assertEquals(5, backend.reads.size)
            assertTrue(card(grant).memberConfirmation is Pending)
            assertEquals(JsonPrimitive("24h"), card(grant).inlineDraft["duration"])

            // Mismatched grant target on resync marks unavailable and clears inline selection.
            onRead { pendingMemberForm(memberPayload()) }
            resync()
            assertEquals(Unavailable, card(grant).memberConfirmation)
            assertTrue(card(grant).inlineDraft.isEmpty())
        }
        runWithModel {
            onRead { pendingMemberForm(formPayload) }
            activate()
            assertTrue(model.open(request))
            model.edit(request, "reason", JsonPrimitive("Keep draft"))
            val input = checkNotNull(card().editor?.textInputs?.get("reason"))

            // Transient 503 during refresh keeps the editor open and draft intact.
            onRead { httpFail(503) }
            model.onChatChanges(ChatChanges(resync = true))
            advanceTimeBy(6_000L)
            runCurrent()
            assertTrue(card().memberConfirmation is Pending)
            assertNotNull(card().editor)
            assertEquals("Keep draft", input.state.text.toString())

            // Changed confirmation token becomes unavailable and closes/clears the editor.
            val rotated = "22222222-3333-4444-8444-555555555555"
            onRead { pendingMemberForm(formPayload).copy(token = rotated) }
            resync()
            assertEquals(Unavailable, card().memberConfirmation)
            assertNull(card().editor)
            assertEquals("", input.state.text.toString())
        }
    }

    @Test
    fun transcriptReceiptSkipsRevalidationAndStopsHeldRefresh() = runWithModel {
        onRead { pendingMemberForm(formPayload) }
        activate()
        assertEquals(1, backend.reads.size)

        val refreshGate = CompletableDeferred<Unit>()
        onRead {
            refreshGate.await()
            httpFail(410)
        }
        completeOnExit(refreshGate) {
            resync()
            assertEquals(2, backend.reads.size)
            resync()
            history.value =
                historyWithInput(request.threadId, request.requestId, FollowupDelivery.Revoked)
        }
        runCurrent()

        assertEquals(2, backend.reads.size)
        assertEquals(Revoked, card().entry)
        assertFalse(card().isUnavailable)

        resync()
        deactivate()
        activate()
        assertEquals(2, backend.reads.size)
    }

    @Test
    fun submissionAndSavedDecisionRecoverySurviveRefreshWithoutReplayingAnswers() {
        // Explicit submit cancels an in-flight refresh instead of being dropped.
        runWithModel {
            val grant = activateGrant()
            model.selectInlineChoice(grant, JsonPrimitive("24h"))
            val refreshGate = CompletableDeferred<Unit>()
            onRead {
                refreshGate.await()
                httpFail(410)
            }
            completeOnExit(refreshGate) {
                resync()
                assertEquals(2, backend.reads.size)
                submit(grant)
                assertEquals(Sent, card(grant).entry)
                assertEachCount(1, backend.reverifyCount, backend.answers.size)
                assertEquals(1, composer.writes.size)
            }
            runCurrent()
            assertEquals(Sent, card(grant).entry)
            assertEquals(1, backend.answers.size)
        }
        // An in-flight submission is not cancelled by deactivate or interrupted by resync.
        runWithModel {
            activateEmptyPending()
            val answerGate = CompletableDeferred<Unit>()
            onAnswer {
                answerGate.await()
                Confirmation("Submitted cleanly", refused = false)
            }
            completeOnExit(answerGate) {
                submit()
                assertEquals(Sending, card().entry)
                resync()
                deactivate()
                assertEquals(1, backend.reads.size)
            }
            runCurrent()
            assertEquals(Sent, card().entry)
            assertEachCount(1, backend.answers.size, composer.writes.size)
        }
        // Rejected answer cannot be re-enabled by resync; unconfirmed preserves reconciliation.
        runWithModel {
            val grant = activateGrant()
            onAnswer { httpFail(409) }
            onRead { networkFail("offline") }
            submit(grant)
            resync()
            assertEquals(2, backend.reads.size)
            advanceTimeBy(6_000)
            runCurrent()
            assertEquals(4, backend.reads.size)
            assertEquals(Failed, card(grant).entry)

            onRead { memberGrantForm() }
            resync()
            assertTrue(card(grant).isUnavailable)
            submit(grant)
            assertEquals(1, backend.answers.size)
            assertTrue(composer.writes.isEmpty())
        }
        runWithModel {
            val grant = activateGrant()
            onAnswer { networkFail("lost reply") }
            submit(grant)
            assertEquals(Failed, card(grant).entry)
            assertEquals(
                MemberAnswerStatus.Unconfirmed,
                (card(grant).memberConfirmation as Pending).answerStatus,
            )

            // Same pending form keeps Unconfirmed so a retry still reconciles.
            resync()
            assertEquals(Failed, card(grant).entry)
            assertEquals(
                MemberAnswerStatus.Unconfirmed,
                (card(grant).memberConfirmation as Pending).answerStatus,
            )

            // Once the server reports the saved answer, resync recovers it without replaying.
            val callback = Confirmation("Recovered on resync", refused = false)
            onRead { answeredMemberForm(callback, memberGrantForm().payload) }
            resync()
            assertEquals(Idle, card(grant).entry)
            val expected = Answered(memberGrantForm().payload, callback.toElicitation())
            assertEquals(expected, card(grant).memberConfirmation)
            assertEachCount(1, backend.reverifyCount, backend.answers.size)
            assertTrue(composer.writes.isEmpty())
        }
    }
}
