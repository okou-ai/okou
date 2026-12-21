package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.chat.FollowupState.*
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.connectors.MemberConfirmationCallback
import ai.okou.android.connectors.MemberConfirmationForm
import ai.okou.android.connectors.MemberConfirmationSource
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
                source = MemberConfirmationSource.Okou,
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
            answerFormAction = { threadId, requestId, token, response ->
                events += "answer:${response.action}"
                answers += AnsweredCall(threadId, requestId, token, response)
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

@OptIn(ExperimentalCoroutinesApi::class)
class MemberConfirmationElicitationModelTest {
    private val request = memberConfirmationFixtureRequest()

    private inner class Env(
        private val scope: TestScope,
        val composer: ElicitationTestComposer,
        val backend: FakeMemberConfirmationBackend,
        val model: ElicitationActionModel,
        val history: MutableStateFlow<ConversationUiState>,
        val accepted: List<String>,
    ) {
        fun runCurrent() = scope.runCurrent()

        fun advanceTimeBy(delayTimeMillis: Long) = scope.advanceTimeBy(delayTimeMillis)

        suspend fun card(r: ElicitationActionRequest = request) = model.observe(r).first()
    }

    private fun runWithModel(
        withService: Boolean = true,
        onSessionFailure: (ApiFailure) -> Unit = { throw it },
        block: suspend Env.() -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val composer = ElicitationTestComposer()
        val backend = FakeMemberConfirmationBackend()
        val history = MutableStateFlow(ConversationUiState())
        val accepted = mutableListOf<String>()
        val store = ViewModelStore()
        val cards = ConversationActionCards.forTesting { scope ->
            ConversationActionCardStores(
                elicitationActions =
                    ElicitationActionModel(
                        composer = composer,
                        history = history,
                        onAccepted = { accepted += it },
                        onSessionFailure = onSessionFailure,
                        scope = scope,
                        memberConfirmations = if (withService) backend.service() else null,
                    ),
            )
        }
        store.put("elicitation", cards)
        val model = checkNotNull(cards.elicitationActions)
        try {
            Env(this, composer, backend, model, history, accepted).block()
        } finally {
            val owner = cards.viewModelScope.coroutineContext[Job]
            store.clear()
            runCurrent()
            if (owner != null) owner.join()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun startsUnloadedWithoutReadingShortCircuitsReceiptsAndFailsClosedWithoutService() {
        runWithModel {
            model.activate(request)
            runCurrent()
            assertEquals(MemberConfirmationState.Unloaded, card().memberConfirmation)
            assertTrue(backend.reads.isEmpty())

            history.value = historyWithInput(request.threadId, request.requestId)
            model.loadMemberConfirmation(request)
            runCurrent()
            assertEquals(Sent, card().entry)
            assertTrue(backend.reads.isEmpty())
        }
        runWithModel(withService = false) {
            model.activate(request)
            model.loadMemberConfirmation(request)
            runCurrent()
            assertEquals(MemberConfirmationState.Unavailable, card().memberConfirmation)
        }
    }

    @Test
    fun loadHandlesTransientErrorsRetryUnavailableAnsweredAndSessionFailure() {
        val sessionFailures = mutableListOf<ApiFailure>()
        runWithModel(onSessionFailure = { sessionFailures += it }) {
            model.activate(request)
            backend.onRead = { _, _ -> throw ApiFailure.Network(IOException("offline")) }
            model.loadMemberConfirmation(request)
            advanceTimeBy(6_000L)
            runCurrent()
            assertEquals(3, backend.reads.size)
            assertEquals(MemberConfirmationState.LoadFailed, card().memberConfirmation)

            backend.onRead = { _, _ -> throw ApiFailure.Http(401, null, null, null) }
            model.loadMemberConfirmation(request)
            runCurrent()
            assertEquals(1, sessionFailures.size)
            assertEquals(MemberConfirmationState.Unloaded, card().memberConfirmation)

            val loaded = memberPayload()
            backend.onRead = { _, _ ->
                MemberConfirmationForm.Pending(
                    loaded,
                    MemberConfirmationTestToken,
                    MemberConfirmationSource.Okou,
                )
            }
            model.loadMemberConfirmation(request)
            runCurrent()
            val pending = card().memberConfirmation as MemberConfirmationState.Pending
            assertEquals(loaded, pending.payload)
            assertEquals("google-drive · share · user@example.com", pending.payload.toolContext)
        }
        runWithModel {
            model.activate(request)
            backend.onRead = { _, _ -> throw ApiFailure.Http(404, null, null, null) }
            model.loadMemberConfirmation(request)
            runCurrent()
            assertEquals(MemberConfirmationState.Unavailable, card().memberConfirmation)
        }
        runWithModel {
            model.activate(request)
            val callback = MemberConfirmationCallback("Already refused", refused = true)
            backend.onRead = { _, _ -> MemberConfirmationForm.Answered(memberPayload(), callback) }
            model.loadMemberConfirmation(request)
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
        model.activate(request)
        model.loadMemberConfirmation(request)
        runCurrent()

        model.selectInlineChoice(request, JsonPrimitive("ALLOW_ONCE"))
        model.submit(request)
        runCurrent()

        assertEquals(listOf("read", "reverify", "answer:accept"), backend.events)
        val answer = backend.answers.single()
        assertEquals(request.threadId, answer.threadId)
        assertEquals(request.requestId, answer.requestId)
        assertEquals(MemberConfirmationTestToken, answer.token)
        assertEquals(
            JsonObject(mapOf("approval_choice" to JsonPrimitive("ALLOW_ONCE"))),
            (answer.response as ElicitationResponse.Accept).content,
        )
        val sent = composer.writes.single()
        assertEquals(request.requestId, sent.clientEventId)
        assertEquals(request.requestId, sent.chatThreadSortEventId)
        assertEquals("Authoritative callback text", sent.prompt)
        assertEquals(Sent, card().entry)
        assertEquals(listOf(request.threadId), accepted)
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
                backend.onRead = { _, _ ->
                    MemberConfirmationForm.Pending(
                        payload = memberPayload(fields = "", required = ""),
                        token = MemberConfirmationTestToken,
                        source = source,
                    )
                }
                model.activate(request)
                model.loadMemberConfirmation(request)
                runCurrent()

                when (action) {
                    "decline" -> model.decline(request)
                    "cancel" -> model.cancelRequest(request)
                    "accept" -> model.submit(request)
                }
                runCurrent()

                assertEquals("$source/$action", 0, backend.reverifyCount)
                assertEquals("$source/$action", 1, backend.answers.size)
                assertEquals("$source/$action", action, backend.answers.single().response.action)
                assertEquals("$source/$action", Sent, card().entry)
                assertEquals("$source/$action", 1, composer.writes.size)
            }
        }
    }

    @Test
    fun reverificationCancellationAndFailureKeepDraftIntactWithoutMarkingUnconfirmed() =
        runWithModel {
            val formPayload =
                memberPayload(
                    fields = """"reason":{"type":"string","title":"Reason"}""",
                    required = """"reason"""",
                )
            backend.onRead = { _, _ ->
                MemberConfirmationForm.Pending(
                    formPayload,
                    MemberConfirmationTestToken,
                    MemberConfirmationSource.Okou,
                )
            }
            model.activate(request)
            model.loadMemberConfirmation(request)
            runCurrent()
            assertTrue(model.open(request))
            model.edit(request, "reason", JsonPrimitive("Need access"))

            backend.onReverify = { throw CancellationException("User cancelled") }
            model.submit(request)
            runCurrent()
            val afterCancel = card()
            assertEquals(Idle, afterCancel.entry)
            assertEquals(JsonPrimitive("Need access"), afterCancel.editor?.draft?.get("reason"))
            assertFalse(
                (afterCancel.memberConfirmation as MemberConfirmationState.Pending)
                    .answerUnconfirmed,
            )
            assertTrue(backend.answers.isEmpty())

            backend.onReverify = { throw ApiFailure.Network(IOException("reverify failed")) }
            model.submit(request)
            runCurrent()
            val afterError = card()
            assertEquals(Failed, afterError.entry)
            assertEquals(JsonPrimitive("Need access"), afterError.editor?.draft?.get("reason"))
            assertFalse(
                (afterError.memberConfirmation as MemberConfirmationState.Pending)
                    .answerUnconfirmed,
            )
            assertTrue(backend.answers.isEmpty())

            backend.onReverify = {}
            model.submit(request)
            runCurrent()
            assertEquals(Sent, card().entry)
            assertNull(card().editor)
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
                MemberConfirmationSource.Okou,
            )
        }
        val callback = MemberConfirmationCallback("Saved approval body", refused = false)
        backend.onAnswer = { _, _, _, _ -> callback }
        model.activate(request)
        model.loadMemberConfirmation(request)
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
        assertEquals(1, backend.reverifyCount)
        assertEquals(1, backend.answers.size)

        composer.send = {}
        model.notifySavedDecision(request)
        runCurrent()

        assertEquals(Sent, card().entry)
        assertEquals(1, backend.reverifyCount)
        assertEquals(1, backend.answers.size)
        assertEquals(2, composer.writes.size)
        assertEquals("Saved approval body", composer.writes.last().prompt)
        assertEquals(request.requestId, composer.writes.last().clientEventId)
    }

    @Test
    fun ambiguousPostFailureReconcilesViaReadFormBeforeRetrying() {
        runWithModel {
            val payload = memberPayload(fields = "", required = "")
            val savedCallback = MemberConfirmationCallback("Server already saved", refused = false)
            backend.onRead = { _, _ ->
                MemberConfirmationForm.Pending(
                    payload,
                    MemberConfirmationTestToken,
                    MemberConfirmationSource.Okou,
                )
            }
            model.activate(request)
            model.loadMemberConfirmation(request)
            runCurrent()

            backend.onAnswer = { _, _, _, _ -> throw ApiFailure.Network(IOException("Lost reply")) }
            model.submit(request)
            runCurrent()
            val afterDrop = card()
            assertEquals(Failed, afterDrop.entry)
            assertTrue(
                (afterDrop.memberConfirmation as MemberConfirmationState.Pending).answerUnconfirmed,
            )

            // Server already recorded the answer: reconcile without re-verifying or re-POSTing.
            backend.onRead = { _, _ -> MemberConfirmationForm.Answered(payload, savedCallback) }
            model.submit(request)
            runCurrent()
            val reconciled = card()
            assertEquals(Idle, reconciled.entry)
            assertEquals(
                MemberConfirmationState.Answered(payload, savedCallback),
                reconciled.memberConfirmation,
            )
            assertEquals(1, backend.reverifyCount)
            assertEquals(1, backend.answers.size)
            assertTrue(composer.writes.isEmpty())
        }
        runWithModel {
            val payload = memberPayload(fields = "", required = "")
            backend.onRead = { _, _ ->
                MemberConfirmationForm.Pending(
                    payload,
                    MemberConfirmationTestToken,
                    MemberConfirmationSource.Okou,
                )
            }
            model.activate(request)
            model.loadMemberConfirmation(request)
            runCurrent()

            backend.onAnswer = { _, _, _, _ -> throw ApiFailure.Network(IOException("Dropped")) }
            model.submit(request)
            runCurrent()

            // Server still pending: retry reconciles via readForm then re-submits cleanly.
            backend.onAnswer = { _, _, _, _ ->
                MemberConfirmationCallback("Submitted on retry", refused = false)
            }
            model.submit(request)
            runCurrent()
            assertEquals(
                listOf("read", "reverify", "answer:accept", "read", "reverify", "answer:accept"),
                backend.events,
            )
            assertEquals(Sent, card().entry)
            assertEquals("Submitted on retry", composer.writes.single().prompt)
        }
    }

    @Test
    fun post404And409ReconcileImmediatelyToAnsweredUnavailableOrPendingFailure() {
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
            model.loadMemberConfirmation(request)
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
            model.loadMemberConfirmation(request)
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
            model.loadMemberConfirmation(request)
            runCurrent()

            backend.onAnswer = { _, _, _, _ -> throw ApiFailure.Http(409, null, null, null) }
            model.submit(request)
            runCurrent()
            val afterConflict = card()
            assertEquals(Failed, afterConflict.entry)
            assertFalse(
                (afterConflict.memberConfirmation as MemberConfirmationState.Pending)
                    .answerUnconfirmed,
            )
        }
    }

    @Test
    fun duplicateLinksShareLoadedStateEditorAndSubmission() = runWithModel {
        val second =
            memberConfirmationFixtureRequest(
                """{"v":1,"confirmation":"member","title":"Other","message":"Different","requestedSchema":{"type":"object","properties":{}}}""",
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
        model.loadMemberConfirmation(request)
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
        model.loadMemberConfirmation(request)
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
        val formPayload =
            memberPayload(
                fields = """"reason":{"type":"string","title":"Reason"}""",
                required = """"reason"""",
            )
        val reverifyGate = CompletableDeferred<Unit>()
        backend.onRead = { _, _ ->
            MemberConfirmationForm.Pending(
                formPayload,
                MemberConfirmationTestToken,
                MemberConfirmationSource.Okou,
            )
        }
        backend.onReverify = { reverifyGate.await() }
        model.activate(request)
        model.loadMemberConfirmation(request)
        runCurrent()
        assertTrue(model.open(request))
        model.edit(request, "reason", JsonPrimitive("Audit"))

        model.submit(request)
        runCurrent()
        try {
            history.value =
                historyWithInput(request.threadId, request.requestId, FollowupDelivery.Revoked)
        } finally {
            reverifyGate.complete(Unit)
        }
        runCurrent()

        history.value = ConversationUiState()
        runCurrent()
        val settled = card()
        assertEquals(Revoked, settled.entry)
        assertNull(settled.editor)
        assertEquals(1, backend.reverifyCount)
        assertTrue(backend.answers.isEmpty())
        assertTrue(composer.writes.isEmpty())
    }

    @Test
    fun actionsAreBlockedBeforeAuthoritativePayloadLoads() = runWithModel {
        val spoofed =
            memberConfirmationFixtureRequest(
                """{"v":1,"confirmation":"member","message":"Spoofed","requestedSchema":{"type":"object","properties":{"name":{"type":"string"}}}}""",
            )
        model.activate(spoofed)
        assertFalse(model.open(spoofed))
        model.selectInlineChoice(spoofed, JsonPrimitive("x"))
        model.submit(spoofed)
        model.decline(spoofed)
        model.cancelRequest(spoofed)
        model.notifySavedDecision(spoofed)
        runCurrent()

        assertTrue(backend.reads.isEmpty())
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
                }
        }
    }

    @Test
    fun declineAndCancelOmitContentFromTheToolAnswer() = runTest {
        MockWebServer().use { server ->
            ApiTransport(
                    server.url("/"),
                    { "session-token" },
                    version = "0.1.0",
                    allowLoopbackCleartext = true,
                )
                .use { transport ->
                    val connectors = ConnectorService(transport) { error("Unexpected reverify") }
                    val service = MemberConfirmationService(connectors.memberConfirmations)
                    for (response in
                        listOf(ElicitationResponse.Decline, ElicitationResponse.Cancel)) {
                        server.enqueue(jsonResponse("""{"message":"Refused.","refused":true}"""))
                        service.answerForm(
                            CHAT_PERSONAL,
                            ElicitationTestId,
                            MemberConfirmationTestToken,
                            response,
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
                MemberConfirmationSource.Okou,
            )
        }
        model.activate(request)
        model.loadMemberConfirmation(request)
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
        // Load 403 -> Unavailable
        runWithModel {
            backend.onRead = { _, _ -> throw ApiFailure.Http(403, null, null, null) }
            model.activate(request)
            model.loadMemberConfirmation(request)
            runCurrent()
            assertEquals(MemberConfirmationState.Unavailable, card().memberConfirmation)
        }
        // Reverify 403 -> Unavailable + closes editor + drops Pending token
        runWithModel {
            backend.onRead = { _, _ ->
                MemberConfirmationForm.Pending(
                    formPayload,
                    MemberConfirmationTestToken,
                    MemberConfirmationSource.Okou,
                )
            }
            backend.onReverify = { throw ApiFailure.Http(403, null, null, null) }
            model.activate(request)
            model.loadMemberConfirmation(request)
            runCurrent()
            assertTrue(model.open(request))
            model.edit(request, "reason", JsonPrimitive("approved"))
            model.submit(request)
            runCurrent()
            assertEquals(MemberConfirmationState.Unavailable, card().memberConfirmation)
            assertNull(card().editor)
        }
        // Answer 403 -> Unavailable + closes editor
        runWithModel {
            backend.onRead = { _, _ ->
                MemberConfirmationForm.Pending(
                    formPayload,
                    MemberConfirmationTestToken,
                    MemberConfirmationSource.Provider,
                )
            }
            backend.onAnswer = { _, _, _, _ -> throw ApiFailure.Http(403, null, null, null) }
            model.activate(request)
            model.loadMemberConfirmation(request)
            runCurrent()
            assertTrue(model.open(request))
            model.edit(request, "reason", JsonPrimitive("approved"))
            model.submit(request)
            runCurrent()
            assertEquals(MemberConfirmationState.Unavailable, card().memberConfirmation)
            assertNull(card().editor)
        }
        // Reconcile 403 after 409 -> Unavailable + closes editor
        runWithModel {
            var reads = 0
            backend.onRead = { _, _ ->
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
            backend.onAnswer = { _, _, _, _ -> throw ApiFailure.Http(409, null, null, null) }
            model.activate(request)
            model.loadMemberConfirmation(request)
            runCurrent()
            assertTrue(model.open(request))
            model.edit(request, "reason", JsonPrimitive("approved"))
            model.submit(request)
            runCurrent()
            assertEquals(2, reads)
            assertEquals(MemberConfirmationState.Unavailable, card().memberConfirmation)
            assertNull(card().editor)
        }
    }
}
