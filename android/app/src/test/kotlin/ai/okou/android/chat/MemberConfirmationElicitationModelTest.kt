package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.RecordingChatComposerService
import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.auth.FeatureSwitchSnapshot
import ai.okou.android.chat.FollowupState.*
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.connectors.MemberConfirmationCallback
import ai.okou.android.connectors.MemberConfirmationForm
import ai.okou.android.connectors.MemberConfirmationSource
import ai.okou.android.connectors.MemberToolGrant
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class FakeMemberConfirmationBackend {
    val events = mutableListOf<String>()
    val reads = mutableListOf<Pair<String, String>>()
    val answers = mutableListOf<AnsweredCall>()
    var reverifyCount = 0

    var onRead: suspend (String, String) -> MemberConfirmationForm<McpElicitationPayload> =
        { _, _ ->
            MemberConfirmationForm.Pending(
                payload = memberPayload(),
                token = MemberConfirmationTestToken,
                source = MemberConfirmationSource.Provider,
            )
        }
    var onReverify: suspend () -> Unit = {}
    var onAnswer:
        suspend (String, String, String, ElicitationResponse) -> MemberConfirmationCallback =
        { _, _, _, response ->
            MemberConfirmationCallback(
                message = "Saved callback (${response.action})",
                refused = response !is ElicitationResponse.Accept,
            )
        }

    data class AnsweredCall(
        val threadId: String,
        val requestId: String,
        val token: String,
        val response: ElicitationResponse,
        val grant: MemberToolGrant?,
    )

    fun service(): MemberConfirmationService =
        MemberConfirmationService(
            readFormAction = { threadId, requestId ->
                events += "read"
                reads += threadId to requestId
                onRead(threadId, requestId)
            },
            reverifyAction = {
                events += "reverify"
                reverifyCount++
                onReverify()
            },
            answerFormAction = { threadId, requestId, token, response, grant ->
                events += "answer:${response.action}"
                answers += AnsweredCall(threadId, requestId, token, response, grant)
                onAnswer(threadId, requestId, token, response)
            },
        )
}

internal const val MemberConfirmationTestToken = "11111111-2222-4333-8444-555555555555"

internal fun memberPayload(
    source: String? = "google-drive",
    title: String? = "Share file?",
    toolContext: String? = "google-drive · share · user@example.com",
    message: String = "Share launch plan with team@example.com?",
    fields: String =
        """"approval_choice":{"type":"string","title":"File access","enum":["ALLOW_ONCE","ALLOW_RESOURCE_ALWAYS","DENY_ONCE"],"enumNames":["Allow once","Always allow this file","Don't allow"]}""",
    required: String = """"approval_choice"""",
): McpElicitationPayload {
    val sourcePart = source?.let { """"source":"$it",""" }.orEmpty()
    val titlePart = title?.let { """"title":"$it",""" }.orEmpty()
    val contextPart = toolContext?.let { """"toolContext":"$it",""" }.orEmpty()
    val json =
        """{"v":1,$sourcePart$titlePart$contextPart"message":"$message","requestedSchema":{"type":"object","properties":{$fields},"required":[$required]}}"""
    return parseMemberConfirmationPayload(Json.parseToJsonElement(json).jsonObject)
}

internal fun memberGrantRequest() =
    memberConfirmationFixtureRequest(
        """{"v":1,"confirmation":"member","grant":{"slug":"gmail","toolName":"create_label"}}""",
    )

internal fun memberGrantForm() =
    MemberConfirmationForm.Pending(
        memberPayload(
                source = "Okou",
                title = "Allow connector tool?",
                toolContext = null,
                message = "Allow gmail to use create_label?",
                fields =
                    """"duration":{"type":"string","enum":["1h","24h","7d","always"],"default":"1h"}""",
                required = """"duration"""",
            )
            .copy(grant = MemberToolGrant("gmail", "create_label")),
        MemberConfirmationTestToken,
        MemberConfirmationSource.Okou,
    )

@OptIn(ExperimentalCoroutinesApi::class)
class MemberConfirmationElicitationModelTest {
    private val request = memberConfirmationFixtureRequest()

    private inner class Env(
        private val scope: TestScope,
        val composer: RecordingChatComposerService,
        val backend: FakeMemberConfirmationBackend,
        val model: ElicitationActionModel,
        val history: MutableStateFlow<ConversationUiState>,
        val accepted: List<String>,
    ) {
        fun activateGrant(): ElicitationActionRequest {
            val grant = memberGrantRequest()
            backend.onRead = { _, _ -> memberGrantForm() }
            model.activate(grant)
            runCurrent()
            return grant
        }

        fun runCurrent() = scope.runCurrent()

        fun advanceTimeBy(delayTimeMillis: Long) = scope.advanceTimeBy(delayTimeMillis)

        suspend fun card(r: ElicitationActionRequest = request) = model.observe(r).first()
    }

    private fun runWithModel(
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
                ConversationActionCardStores(
                    elicitationActions =
                        ElicitationActionModel(
                            composer = composer,
                            history = history,
                            onAccepted = { accepted += it },
                            onSessionFailure = onSessionFailure,
                            scope = scope,
                            memberConfirmations = if (withService) backend.service() else null,
                            featureSwitches = MutableStateFlow(switches),
                        ),
                )
            },
        ) { cards ->
            Env(this, composer, backend, checkNotNull(cards.elicitationActions), history, accepted)
                .block()
        }
    }

    @Test
    fun chatFormsNeverAllowsWriteInsForMemberProviderOrToolDecisions() {
        val switches = FeatureSwitchSnapshot(full = setOf("chatForms", "_googleOAuthRemediation"))
        for (source in listOf("google-drive", "other-service")) {
            runWithModel(switches = switches) {
                backend.onRead = { _, _ ->
                    MemberConfirmationForm.Pending(
                        memberPayload(source = source),
                        MemberConfirmationTestToken,
                        MemberConfirmationSource.Provider,
                    )
                }
                model.activate(request)
                runCurrent()
                val state = card()
                assertEquals(source == "google-drive", state.workspaceApproval != null)
                assertNull(state.inlineWriteIn)
                model.selectInlineChoice(request, JsonPrimitive("other"))
                model.submit(request)
                runCurrent()
                assertTrue(backend.answers.isEmpty())
                assertTrue(composer.writes.isEmpty())
            }
        }
        runWithModel(switches = switches) {
            val grant = activateGrant()
            assertNull(card(grant).inlineWriteIn)
            model.selectInlineChoice(grant, JsonPrimitive("other"))
            model.submit(grant)
            runCurrent()
            assertEquals(0, backend.reverifyCount)
            assertTrue(backend.answers.isEmpty())
            assertTrue(composer.writes.isEmpty())
        }
    }

    @Test
    fun activationLoadsOnceSkipsReceiptsAndFailsClosedWithoutService() {
        runWithModel {
            model.activate(request)
            model.activate(request)
            runCurrent()
            model.onChatChanges(ChatChanges(resync = true))
            runCurrent()
            assertTrue(composer.observations.isEmpty())
            assertNull(card().readStatus)
            assertTrue(card().memberConfirmation is MemberConfirmationState.Pending)
            assertEquals(1, backend.reads.size)
            assertTrue(backend.answers.isEmpty())
            assertEquals(0, backend.reverifyCount)
        }
        runWithModel {
            history.value = historyWithInput(request.threadId, request.requestId)
            model.activate(request)
            runCurrent()
            assertEquals(Sent, card().entry)
            assertTrue(backend.reads.isEmpty())
        }
        runWithModel(withService = false) {
            model.activate(request)
            runCurrent()
            assertEquals(MemberConfirmationState.Unavailable, card().memberConfirmation)
        }
    }

    @Test
    fun loadHandlesTransientErrorsRetryUnavailableAnsweredAndSessionFailure() {
        val sessionFailures = mutableListOf<ApiFailure>()
        runWithModel(onSessionFailure = { sessionFailures += it }) {
            backend.onRead = { _, _ -> throw ApiFailure.Network(IOException("offline")) }
            model.activate(request)
            advanceTimeBy(6_000L)
            runCurrent()
            assertEquals(3, backend.reads.size)
            assertEquals(MemberConfirmationState.LoadFailed, card().memberConfirmation)

            backend.onRead = { _, _ -> throw ApiFailure.Http(401, null, null, null) }
            model.onChatChanges(ChatChanges(resync = true))
            runCurrent()
            assertEquals(1, sessionFailures.size)
            assertEquals(MemberConfirmationState.Unloaded, card().memberConfirmation)

            val loaded = memberPayload()
            backend.onRead = { _, _ ->
                MemberConfirmationForm.Pending(
                    loaded,
                    MemberConfirmationTestToken,
                    MemberConfirmationSource.Provider,
                )
            }
            model.onChatChanges(ChatChanges(resync = true))
            runCurrent()
            val pending = card().memberConfirmation as MemberConfirmationState.Pending
            assertEquals(loaded, pending.payload)
            assertEquals("google-drive · share · user@example.com", pending.payload.toolContext)
        }
        runWithModel {
            backend.onRead = { _, _ -> throw ApiFailure.Http(404, null, null, null) }
            model.activate(request)
            runCurrent()
            assertEquals(MemberConfirmationState.Unavailable, card().memberConfirmation)
        }
        runWithModel {
            val callback = MemberConfirmationCallback("Already refused", refused = true)
            backend.onRead = { _, _ -> MemberConfirmationForm.Answered(memberPayload(), callback) }
            model.activate(request)
            runCurrent()
            val state = card()
            assertEquals(
                MemberConfirmationState.Answered(memberPayload(), callback),
                state.memberConfirmation,
            )
            assertEquals(Idle, state.entry)
            assertTrue(composer.writes.isEmpty())
        }
    }

    @Test
    fun okouAcceptReverifiesBeforeAnsweringAndSendsServerCallbackMessage() = runWithModel {
        val callback = MemberConfirmationCallback("Authoritative callback text", refused = false)
        backend.onAnswer = { _, _, _, _ -> callback }
        val grant = activateGrant()

        model.selectInlineChoice(grant, JsonPrimitive("24h"))
        model.submit(grant)
        runCurrent()

        assertEquals(listOf("read", "reverify", "answer:accept"), backend.events)
        val answer = backend.answers.single()
        assertEquals(grant.threadId, answer.threadId)
        assertEquals(grant.requestId, answer.requestId)
        assertEquals(MemberConfirmationTestToken, answer.token)
        assertEquals(grant.payload.grant, answer.grant)
        assertEquals(
            JsonObject(mapOf("duration" to JsonPrimitive("24h"))),
            (answer.response as ElicitationResponse.Accept).content,
        )
        val sent = composer.writes.single()
        assertEquals(grant.requestId, sent.clientEventId)
        assertEquals(grant.requestId, sent.chatThreadSortEventId)
        assertEquals("Authoritative callback text", sent.prompt)
        assertEquals(
            questionAnswerDocument("Authoritative callback text", "I approved this request."),
            sent.userMessage,
        )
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
            )) {
            runWithModel {
                val target =
                    if (source == MemberConfirmationSource.Okou) memberGrantRequest() else request
                backend.onRead = { _, _ ->
                    if (source == MemberConfirmationSource.Okou) memberGrantForm()
                    else
                        MemberConfirmationForm.Pending(
                            payload = memberPayload(fields = "", required = ""),
                            token = MemberConfirmationTestToken,
                            source = source,
                        )
                }
                model.activate(target)
                runCurrent()

                when (action) {
                    "decline" -> model.decline(target)
                    "cancel" -> model.cancelRequest(target)
                    "accept" -> model.submit(target)
                }
                runCurrent()

                assertEquals("$source/$action", 0, backend.reverifyCount)
                assertEquals(target.payload.grant, backend.answers.single().grant)
                assertEquals("$source/$action", action, backend.answers.single().response.action)
                assertEquals("$source/$action", Sent, card(target).entry)
                assertEquals("$source/$action", 1, composer.writes.size)
            }
        }
    }

    @Test
    fun reverificationCancellationAndFailureKeepDraftIntactWithoutMarkingUnconfirmed() =
        runWithModel {
            val grant = activateGrant()
            model.selectInlineChoice(grant, JsonPrimitive("7d"))

            backend.onReverify = { throw CancellationException("User cancelled") }
            model.submit(grant)
            runCurrent()
            val afterCancel = card(grant)
            assertEquals(Idle, afterCancel.entry)
            assertEquals(JsonPrimitive("7d"), afterCancel.inlineDraft["duration"])
            assertEquals(
                MemberAnswerStatus.Ready,
                (afterCancel.memberConfirmation as MemberConfirmationState.Pending).answerStatus,
            )
            assertTrue(backend.answers.isEmpty())

            backend.onReverify = { throw ApiFailure.Network(IOException("reverify failed")) }
            model.submit(grant)
            runCurrent()
            val afterError = card(grant)
            assertEquals(Failed, afterError.entry)
            assertEquals(JsonPrimitive("7d"), afterError.inlineDraft["duration"])
            assertEquals(
                MemberAnswerStatus.Ready,
                (afterError.memberConfirmation as MemberConfirmationState.Pending).answerStatus,
            )
            assertTrue(backend.answers.isEmpty())

            backend.onReverify = {}
            model.submit(grant)
            runCurrent()
            assertEquals(Sent, card(grant).entry)
            assertEquals(1, backend.answers.size)
        }

    @Test
    fun chatSendFailureAfterAnswerClosesEditorAndNotifiesWithoutReSubmitting() = runWithModel {
        val formPayload =
            memberPayload(
                fields = """"reason":{"type":"string","title":"Reason"}""",
                required = """"reason"""",
            )
        backend.onRead = { _, _ ->
            MemberConfirmationForm.Pending(
                formPayload,
                MemberConfirmationTestToken,
                MemberConfirmationSource.Provider,
            )
        }
        val callback = MemberConfirmationCallback("Saved approval body", refused = false)
        backend.onAnswer = { _, _, _, _ -> callback }
        model.activate(request)
        runCurrent()
        assertTrue(model.open(request))
        model.edit(request, "reason", JsonPrimitive("Quarterly audit"))

        composer.send = { throw ApiFailure.Network(IOException("Chat send failed")) }
        model.submit(request)
        runCurrent()

        val failed = card()
        assertEquals(Failed, failed.entry)
        assertNull(failed.editor)
        assertEquals(
            MemberConfirmationState.Answered(formPayload, callback),
            failed.memberConfirmation,
        )
        assertEquals(0, backend.reverifyCount)
        assertEquals(1, backend.answers.size)

        composer.send = {}
        model.notifySavedDecision(request)
        runCurrent()

        assertEquals(Sent, card().entry)
        assertEquals(0, backend.reverifyCount)
        assertEquals(1, backend.answers.size)
        assertEquals(2, composer.writes.size)
        assertEquals("Saved approval body", composer.writes.last().prompt)
        assertEquals(
            questionAnswerDocument("Saved approval body", "I approved this request."),
            composer.writes.last().userMessage,
        )
        assertEquals(request.requestId, composer.writes.last().clientEventId)
    }

    @Test
    fun ambiguousPostFailureReconcilesViaReadFormBeforeRetrying() {
        runWithModel {
            val savedCallback = MemberConfirmationCallback("Server already saved", refused = false)
            val grant = activateGrant()

            backend.onAnswer = { _, _, _, _ -> throw ApiFailure.Network(IOException("Lost reply")) }
            model.submit(grant)
            runCurrent()
            val afterDrop = card(grant)
            assertEquals(Failed, afterDrop.entry)
            assertEquals(
                MemberAnswerStatus.Unconfirmed,
                (afterDrop.memberConfirmation as MemberConfirmationState.Pending).answerStatus,
            )

            // Server already recorded the answer: reconcile without re-verifying or re-POSTing.
            backend.onRead = { _, _ ->
                MemberConfirmationForm.Answered(memberGrantForm().payload, savedCallback)
            }
            model.submit(grant)
            runCurrent()
            val reconciled = card(grant)
            assertEquals(Idle, reconciled.entry)
            assertEquals(
                MemberConfirmationState.Answered(memberGrantForm().payload, savedCallback),
                reconciled.memberConfirmation,
            )
            assertEquals(1, backend.reverifyCount)
            assertEquals(1, backend.answers.size)
            assertTrue(composer.writes.isEmpty())
        }
        runWithModel {
            val grant = activateGrant()

            backend.onAnswer = { _, _, _, _ -> throw ApiFailure.Network(IOException("Dropped")) }
            model.submit(grant)
            runCurrent()

            // Server still pending: retry reconciles via readForm then re-submits cleanly.
            backend.onAnswer = { _, _, _, _ ->
                MemberConfirmationCallback("Submitted on retry", refused = false)
            }
            model.submit(grant)
            runCurrent()
            assertEquals(
                listOf("read", "reverify", "answer:accept", "read", "reverify", "answer:accept"),
                backend.events,
            )
            assertEquals(Sent, card(grant).entry)
            assertEquals("Submitted on retry", composer.writes.single().prompt)
        }
    }

    @Test
    fun post404And409RecoverASavedDecisionOrMarkItUnavailable() {
        runWithModel {
            val payload = memberPayload(fields = "", required = "")
            val callback = MemberConfirmationCallback("Answered elsewhere", refused = true)
            backend.onRead = { _, _ ->
                MemberConfirmationForm.Pending(
                    payload,
                    MemberConfirmationTestToken,
                    MemberConfirmationSource.Provider,
                )
            }
            model.activate(request)
            runCurrent()

            backend.onAnswer = { _, _, _, _ -> throw ApiFailure.Http(404, null, null, null) }
            backend.onRead = { _, _ -> MemberConfirmationForm.Answered(payload, callback) }
            model.submit(request)
            runCurrent()
            assertEquals(Idle, card().entry)
            assertEquals(
                MemberConfirmationState.Answered(payload, callback),
                card().memberConfirmation,
            )
            assertTrue(composer.writes.isEmpty())
        }
        runWithModel {
            val payload = memberPayload(fields = "", required = "")
            backend.onRead = { _, _ ->
                MemberConfirmationForm.Pending(
                    payload,
                    MemberConfirmationTestToken,
                    MemberConfirmationSource.Provider,
                )
            }
            model.activate(request)
            runCurrent()

            backend.onAnswer = { _, _, _, _ -> throw ApiFailure.Http(404, null, null, null) }
            backend.onRead = { _, _ -> throw ApiFailure.Http(404, null, null, null) }
            model.submit(request)
            runCurrent()
            assertEquals(Idle, card().entry)
            assertEquals(MemberConfirmationState.Unavailable, card().memberConfirmation)
        }
        runWithModel {
            val payload = memberPayload(fields = "", required = "")
            backend.onRead = { _, _ ->
                MemberConfirmationForm.Pending(
                    payload,
                    MemberConfirmationTestToken,
                    MemberConfirmationSource.Provider,
                )
            }
            model.activate(request)
            runCurrent()

            backend.onAnswer = { _, _, _, _ -> throw ApiFailure.Http(409, null, null, null) }
            model.submit(request)
            runCurrent()
            assertTrue(card().isUnavailable)
            model.submit(request)
            runCurrent()
            assertEquals(1, backend.answers.size)
        }
    }

    @Test
    fun rejectionSurvivesAnInterruptedStatusReadWithoutRepeatingTheGrant() = runWithModel {
        val grant = activateGrant()
        backend.onAnswer = { _, _, _, _ -> throw ApiFailure.Http(409, null, null, null) }
        backend.onRead = { _, _ -> throw ApiFailure.Network(IOException("Offline")) }
        model.submit(grant)
        runCurrent()
        assertEquals(Failed, card(grant).entry)
        backend.onRead = { _, _ -> memberGrantForm() }
        model.submit(grant)
        runCurrent()
        assertTrue(card(grant).isUnavailable)
        assertEquals(1, backend.reverifyCount)
        assertEquals(1, backend.answers.size)
        assertTrue(composer.writes.isEmpty())
    }

    @Test
    fun changedTokenAfterAnAmbiguousWriteDoesNotAuthorizeASecondAnswer() = runWithModel {
        val grant = activateGrant()
        backend.onAnswer = { _, _, _, _ -> throw ApiFailure.Network(IOException("Dropped")) }
        model.submit(grant)
        runCurrent()
        backend.onRead = { _, _ ->
            memberGrantForm().copy(token = "22222222-3333-4444-8444-555555555555")
        }
        model.submit(grant)
        runCurrent()
        assertTrue(card(grant).isUnavailable)
        assertEquals(1, backend.answers.size)
    }

    @Test
    fun savedDecisionChecksForAChatReceiptOutsideLoadedHistory() = runWithModel {
        backend.onRead = { _, _ ->
            MemberConfirmationForm.Answered(
                memberPayload(),
                MemberConfirmationCallback("Saved", false),
            )
        }
        composer.observe = { threadId, eventId ->
            InputObservation(threadId, eventId, TextDisposition.Queued)
        }
        model.activate(request)
        runCurrent()
        assertEquals(Sent, card().entry)
        model.notifySavedDecision(request)
        runCurrent()
        assertTrue(composer.writes.isEmpty())
    }

    @Test
    fun duplicateLinksShareLoadedStateEditorAndSubmission() = runWithModel {
        val second =
            memberConfirmationFixtureRequest(
                """{"confirmation":"member","v":1}""",
            )
        val payload =
            memberPayload(
                fields = """"note":{"type":"string","title":"Note"}""",
                required = """"note"""",
            )
        backend.onRead = { _, _ ->
            MemberConfirmationForm.Pending(
                payload,
                MemberConfirmationTestToken,
                MemberConfirmationSource.Provider,
            )
        }
        model.activate(request)
        model.activate(second)
        runCurrent()

        assertEquals(card(request).memberConfirmation, card(second).memberConfirmation)
        assertTrue(model.open(request))
        assertEquals(card(request).editor, card(second).editor)
        model.edit(second, "note", JsonPrimitive("Shared edit"))
        model.submit(second)
        runCurrent()

        assertEquals(1, backend.reads.size)
        assertEquals(1, backend.answers.size)
        assertEquals(Sent, card(request).entry)
        assertEquals(Sent, card(second).entry)
    }

    @Test
    fun passiveReceiptDuringConflictRecoveryIsNotOverwrittenWithIdle() = runWithModel {
        val payload = memberPayload(fields = "", required = "")
        val readGate = CompletableDeferred<Unit>()
        backend.onRead = { _, _ ->
            MemberConfirmationForm.Pending(
                payload,
                MemberConfirmationTestToken,
                MemberConfirmationSource.Provider,
            )
        }
        model.activate(request)
        runCurrent()

        backend.onAnswer = { _, _, _, _ -> throw ApiFailure.Http(404, null, null, null) }
        backend.onRead = { _, _ ->
            readGate.await()
            MemberConfirmationForm.Answered(
                payload,
                MemberConfirmationCallback("Saved elsewhere", refused = false),
            )
        }
        model.submit(request)
        runCurrent()

        history.value =
            historyWithInput(request.threadId, request.requestId, FollowupDelivery.Revoked)
        readGate.complete(Unit)
        runCurrent()

        history.value = ConversationUiState()
        runCurrent()
        assertEquals(Revoked, card().entry)
    }

    @Test
    fun passiveReceiptDuringReverifyAbortsBeforeAnsweringForm() = runWithModel {
        val grant = activateGrant()
        val reverifyGate = CompletableDeferred<Unit>()
        backend.onReverify = { reverifyGate.await() }
        model.submit(grant)
        runCurrent()
        try {
            history.value =
                historyWithInput(grant.threadId, grant.requestId, FollowupDelivery.Revoked)
        } finally {
            reverifyGate.complete(Unit)
        }
        runCurrent()

        history.value = ConversationUiState()
        runCurrent()
        val settled = card(grant)
        assertEquals(Revoked, settled.entry)
        assertEquals(1, backend.reverifyCount)
        assertTrue(backend.answers.isEmpty())
        assertTrue(composer.writes.isEmpty())
    }

    @Test
    fun actionsAreBlockedBeforeAuthoritativePayloadLoads() = runWithModel {
        val spoofed =
            memberConfirmationFixtureRequest(
                """{"v":1,"confirmation":"member","grant":{"slug":"gmail","toolName":"create_label"}}""",
            )
        model.activate(spoofed)
        assertFalse(model.open(spoofed))
        model.selectInlineChoice(spoofed, JsonPrimitive("x"))
        model.submit(spoofed)
        model.decline(spoofed)
        model.cancelRequest(spoofed)
        model.notifySavedDecision(spoofed)
        runCurrent()

        assertEquals(1, backend.reads.size)
        assertEquals(MemberConfirmationState.Unavailable, card(spoofed).memberConfirmation)
        assertTrue(backend.answers.isEmpty())
        assertTrue(composer.writes.isEmpty())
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
            ApiClient(
                    server.url("/"),
                    tokens,
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
                .use { api ->
                    val connectors = ConnectorService(api.transport, api::reverify)
                    val service = MemberConfirmationService(connectors.memberConfirmations)
                    server.enqueue(
                        jsonResponse(
                            """
                            {
                              "payload": {
                                "v": 1,
                                "source": "Okou",
                                "grant": {"slug":"google-drive","toolName":"share"},
                                "title": "Allow connector tool?",
                                "message": "Allow google-drive to use share across your accounts and chats?",
                                "requestedSchema": {
                                  "type": "object",
                                  "properties": {
                                    "duration": {
                                      "type": "string",
                                      "title": "Allow for",
                                      "enum": ["1h", "24h", "7d", "always"],
                                      "enumNames": ["1 hour", "24 hours", "7 days", "Always"],
                                      "default": "1h"
                                    }
                                  },
                                  "required": ["duration"]
                                }
                              },
                              "token": "$MemberConfirmationTestToken",
                              "source": "okou"
                            }
                            """
                                .trimIndent(),
                        ),
                    )
                    server.enqueue(jsonResponse("""{"enabled":true,"required":false}"""))
                    server.enqueue(
                        jsonResponse("""{"message":"Approved share.","refused":false}"""),
                    )
                    server.enqueue(
                        jsonResponse(
                            """
                            {
                              "payload": {
                                "v": 1,
                                "source": "google-drive",
                                "toolContext": "google-drive · share · drive · user@example.com",
                                "message": "Allow sharing?",
                                "requestedSchema": {"type": "object", "properties": {}}
                              },
                              "callback": {"message": "Refused share.", "refused": true}
                            }
                            """
                                .trimIndent(),
                        ),
                    )
                    server.enqueue(
                        jsonResponse(
                            """
                            {
                              "payload": {
                                "v": 1,
                                "confirmation": "member",
                                "message": "Invalid",
                                "requestedSchema": {"type": "object", "properties": {}}
                              },
                              "token": "$MemberConfirmationTestToken",
                              "source": "okou"
                            }
                            """
                                .trimIndent(),
                        ),
                    )

                    val pending =
                        service.readForm(CHAT_PERSONAL, ElicitationTestId)
                            as MemberConfirmationForm.Pending
                    assertEquals(MemberConfirmationTestToken, pending.token)
                    assertEquals(MemberConfirmationSource.Okou, pending.source)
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
                    assertEquals(MemberConfirmationCallback("Approved share.", false), callback)

                    val providerRequestId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
                    val answered =
                        service.readForm(CHAT_PERSONAL, providerRequestId)
                            as MemberConfirmationForm.Answered
                    assertEquals(
                        "google-drive · share · drive · user@example.com",
                        answered.payload.toolContext,
                    )
                    assertEquals(
                        MemberConfirmationCallback("Refused share.", true),
                        answered.callback,
                    )

                    val badPayloadError = runCatching {
                        service.readForm(CHAT_PERSONAL, ElicitationTestId)
                    }
                        .exceptionOrNull()
                    assertTrue(badPayloadError is ApiFailure.IncompatibleResponse)

                    val getRequest = server.requireRequest()
                    assertEquals("GET", getRequest.method)
                    assertEquals(
                        "/api/mcp-connectors/tools/form?requestId=$ElicitationTestId&threadId=$CHAT_PERSONAL",
                        getRequest.path,
                    )
                    assertEquals("Bearer session-token", getRequest.getHeader("Authorization"))

                    val reverifyRequest = server.requireRequest()
                    assertEquals("/api/org/reverification", reverifyRequest.path)

                    val postRequest = server.requireRequest()
                    assertEquals("POST", postRequest.method)
                    assertEquals("/api/mcp-connectors/tools/answer", postRequest.path)
                    assertEquals("Bearer session-token", postRequest.getHeader("Authorization"))
                    assertEquals(
                        Json.parseToJsonElement(
                            """
                            {
                              "requestId": "$ElicitationTestId",
                              "threadId": "$CHAT_PERSONAL",
                              "token": "$MemberConfirmationTestToken",
                              "grant": {"slug": "google-drive", "toolName": "share"},
                              "answer": {
                                "action": "accept",
                                "content": {"duration": "24h"}
                              }
                            }
                            """
                                .trimIndent(),
                        ),
                        Json.parseToJsonElement(postRequest.body.readUtf8()),
                    )

                    // Drain the two readForm requests above, then verify decline/cancel omit
                    // content.
                    repeat(2) { server.requireRequest() }
                    for (response in
                        listOf(ElicitationResponse.Decline, ElicitationResponse.Cancel)) {
                        server.enqueue(jsonResponse("""{"message":"Refused.","refused":true}"""))
                        service.answerForm(
                            CHAT_PERSONAL,
                            ElicitationTestId,
                            MemberConfirmationTestToken,
                            response,
                            grant = null,
                        )
                        val body = Json.parseToJsonElement(server.requireRequest().body.readUtf8())
                        assertEquals(
                            Json.parseToJsonElement("""{"action":"${response.action}"}"""),
                            body.jsonObject.getValue("answer"),
                        )
                    }
                }
        }
    }

    @Test
    fun loadMemberConfirmationRetriesTransientFailureBeforeSucceeding() = runWithModel {
        var attempts = 0
        val loaded = memberPayload()
        backend.onRead = { _, _ ->
            attempts++
            if (attempts == 1) throw ApiFailure.Http(503, null, null, null)
            MemberConfirmationForm.Pending(
                loaded,
                MemberConfirmationTestToken,
                MemberConfirmationSource.Provider,
            )
        }
        model.activate(request)
        runCurrent()
        assertEquals(1, attempts)
        assertEquals(MemberConfirmationState.Loading, card().memberConfirmation)

        advanceTimeBy(3_000L)
        runCurrent()
        assertEquals(2, attempts)
        val pending = card().memberConfirmation as MemberConfirmationState.Pending
        assertEquals(loaded, pending.payload)
    }

    @Test
    fun forbidden403MarksConfirmationUnavailableAndClosesEditorAcrossLoadRespondAndReconcile() {
        val formPayload =
            memberPayload(
                fields = """"reason":{"type":"string","title":"Reason"}""",
                required = """"reason"""",
            )
        fun assertSubmitForbidden(
            configure: FakeMemberConfirmationBackend.() -> Unit,
            verify: () -> Unit = {},
        ) = runWithModel {
            backend.onRead = { _, _ ->
                MemberConfirmationForm.Pending(
                    formPayload,
                    MemberConfirmationTestToken,
                    MemberConfirmationSource.Provider,
                )
            }
            backend.configure()
            model.activate(request)
            runCurrent()
            assertTrue(model.open(request))
            model.edit(request, "reason", JsonPrimitive("approved"))
            model.submit(request)
            runCurrent()
            verify()
            assertEquals(MemberConfirmationState.Unavailable, card().memberConfirmation)
            assertNull(card().editor)
        }
        // Load 403 -> Unavailable
        runWithModel {
            backend.onRead = { _, _ -> throw ApiFailure.Http(403, null, null, null) }
            model.activate(request)
            runCurrent()
            assertEquals(MemberConfirmationState.Unavailable, card().memberConfirmation)
        }
        runWithModel {
            val grant = activateGrant()
            backend.onReverify = { throw ApiFailure.Http(403, null, null, null) }
            model.submit(grant)
            runCurrent()
            assertEquals(MemberConfirmationState.Unavailable, card(grant).memberConfirmation)
            assertTrue(backend.answers.isEmpty())
        }
        // Answer 403 -> Unavailable + closes editor
        assertSubmitForbidden({
            onAnswer = { _, _, _, _ -> throw ApiFailure.Http(403, null, null, null) }
        })
        // Reconcile 403 after 409 -> Unavailable + closes editor
        var reads = 0
        assertSubmitForbidden(
            configure = {
                onRead = { _, _ ->
                    reads++
                    if (reads == 1) {
                        MemberConfirmationForm.Pending(
                            formPayload,
                            MemberConfirmationTestToken,
                            MemberConfirmationSource.Provider,
                        )
                    } else {
                        throw ApiFailure.Http(403, null, null, null)
                    }
                }
                onAnswer = { _, _, _, _ -> throw ApiFailure.Http(409, null, null, null) }
            },
            verify = { assertEquals(2, reads) },
        )
    }
}
