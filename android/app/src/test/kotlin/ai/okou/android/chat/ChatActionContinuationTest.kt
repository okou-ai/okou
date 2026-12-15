package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ComposerApiFixture
import ai.okou.android.TEST_APP_VERSION
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.auth.CanonicalWorkspaceSession
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test

internal fun historyWithInput(
    threadId: String,
    eventId: String,
    outcome: FollowupDelivery? = null,
) =
    ConversationUiState(
        thread =
            ConfirmedChat(
                threadId,
                title = "Chat",
                sortAt = CHAT_DATE,
                createdAt = CHAT_DATE,
                updatedAt = CHAT_DATE,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            ),
        transcript =
            HistoryTranscript(
                listOf(
                    HistoryMessage(
                        eventId,
                        null,
                        HistoryRole.User,
                        emptyList(),
                        sourceSeqId = 1,
                    ),
                ),
                HistoryExecution.Idle,
                0,
                persistedIds = setOf(eventId),
                pendingInputIds =
                    if (outcome == FollowupDelivery.Sent) setOf(eventId) else emptySet(),
                inputReceipts = outcome?.let { mapOf(eventId to it) }.orEmpty(),
            ),
    )

class ChatActionContinuationTest {
    // The same assistant events and wire IDs are exercised through the Web page tests.
    private val thread = "b0000000-0000-4000-a000-000000000801"
    private val context = ConversationActionContext(thread, "org_default", "test-user-123")
    private val bankingUrl =
        "https://app.okou.ai/banking/access?reason=Review+recent+cash-flow+activity&threadId=$thread&callbackPrompt=Continue+the+cash-flow+review"

    @Test
    fun webBankingReceiptOnlySettlesItsOwnMessage() = runTest {
        val block =
            classifyConversationActionUrl(bankingUrl, context) as ConversationActionBlock.Banking
        val first =
            BankingCardKey.forCard(block.request, "capability-first-assistant/0", bankingUrl)
        val next =
            BankingCardKey.forCard(block.request, "capability-second-assistant/0", bankingUrl)
        val webId = "c00ceb02-fb2b-3ed3-b87a-b59ff1f6c327"
        val webSort = "61ab6a41-090d-3b05-8d96-4e47bdf4288d"
        assertEquals(BankingCardKey(webId, webSort), first)
        ComposerApiFixture().use { api ->
            val prompt = block.request.callbackPrompt
            ChatActionContinuation(api.service).sendOnce(thread, webId, prompt, webSort)
            api.inputDisposition = "revoked"
            val action = ChatActionContinuation(api.service)
            assertEquals(
                FollowupDelivery.Revoked,
                action.sendIfAllowed(thread, first.clientEventId, prompt, first.sortEventId) {
                    error("Already recorded")
                },
            )
            assertEquals(1, api.requests.count { it.method == "POST" })
            assertEquals(
                FollowupDelivery.Sent,
                action.sendIfAllowed(thread, next.clientEventId, prompt, next.sortEventId) { true },
            )
            assertEquals(2, api.requests.count { it.method == "POST" })
            assertEquals(
                "4c1d2b33-2b00-335a-b4c1-857c882a9bf4",
                api.inputs
                    .getValue("fbcf4413-d6be-35b9-83ea-f1b5f9430aa5")
                    .getValue("chatThreadSortEventId")
                    .jsonPrimitive
                    .content,
            )
        }
    }

    @Test
    fun exactReconnectUsesTheSameAccountLinkAndMessageAsWeb() {
        val link =
            "https://app.okou.ai/connectors/github/reconnect/f0000000-0000-4000-8000-000000000022?threadId=$thread&callbackPrompt=Continue+account+maintenance"
        val block =
            classifyConversationActionUrl(link, context) as ConversationActionBlock.Connector
        assertEquals(
            "9148b345-42a2-3383-bf30-32e5410143d0",
            connectorConversationId(block, "review-copy/0"),
        )
    }

    @Test
    fun competingConnectorAndPermissionCallbacksUseTheSameWireIdsAsWeb() = runTest {
        val links =
            mapOf(
                "/connectors/public-data/authorize?threadId=$thread&callbackPrompt=Resume+with+public+data" to
                    "9fff1d70-374f-3772-9dd0-dc77e7a738d1",
                "https://app.okou.ai/connectors/permissions?orgId=org_default&userId=test-user-123&connectorSlug=reports-service&permission=reports.read&action=allow&callbackPrompt=Reports+access+is+ready.+Continue+the+summary.&threadId=$thread" to
                    "210f3701-d4c4-3a96-8d0c-8aa5a444f4ef",
                "https://app.okou.ai/connectors/permissions/batch?orgId=org_default&userId=test-user-123&items=%5B%7B%22connectorSlug%22%3A%22calendar-service%22%2C%22permission%22%3A%22events%3Aread%22%7D%2C%7B%22connectorSlug%22%3A%22reports-service%22%2C%22permission%22%3A%22reports%3Aread%22%7D%5D&action=allow&threadId=$thread&callbackPrompt=Continue+the+summary" to
                    "a031a765-7f60-3fc1-a0d5-83eec0c5bd2b",
            )
        for ((link, webId) in links) {
            val block =
                classifyConversationActionUrl(link, context) as ConversationActionBlock.Connector
            val id = connectorConversationId(block, "capability-first-assistant/0")
            val prompt = checkNotNull(block.request.prompt)
            ComposerApiFixture().use { api ->
                val checked = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                val racing = async {
                    ChatActionContinuation(api.service).sendIfAllowed(thread, id, prompt) {
                        checked.complete(Unit)
                        resume.await()
                        true
                    }
                }
                checked.await()
                ChatActionContinuation(api.service).sendOnce(thread, webId, prompt, webId)
                resume.complete(Unit)
                assertEquals(FollowupDelivery.Sent, racing.await())
                assertEquals(2, api.requests.count { it.method == "POST" })
                assertEquals(setOf(webId), api.inputs.keys)
                assertEquals(
                    webId,
                    api.inputs.getValue(id).getValue("chatThreadSortEventId").jsonPrimitive.content,
                )
                api.inputDisposition = "rejected"
                assertEquals(
                    FollowupDelivery.Rejected,
                    ChatActionContinuation(api.service).sendIfAllowed(thread, id, prompt) { false },
                )
                assertEquals(2, api.requests.count { it.method == "POST" })
            }
        }
    }

    @Test
    fun missingReceiptAfterRenewalResendsTheSameInput() = runTest {
        ComposerApiFixture().use { api ->
            val tokens =
                object : WorkspaceTokenProvider {
                    private var current = "original-token"

                    override suspend fun token() = current

                    override suspend fun renew(rejectedToken: String): String {
                        assertEquals("original-token", rejectedToken)
                        current = "renewed-token"
                        return current
                    }
                }
            val respond = api.chats.commandResponse
            val expired = AtomicBoolean(false)
            api.chats.commandResponse = { request ->
                if (
                    request.getHeader("Authorization") == "Bearer original-token" &&
                        (request.method == "POST" || expired.get())
                ) {
                    expired.set(true)
                    MockResponse().setResponseCode(401)
                } else respond(request)
            }
            val session =
                CanonicalWorkspaceSession(
                    api.identity,
                    tokens,
                    { error("No images expected") },
                    TEST_APP_VERSION,
                )
            session.use {
                val id = "11111111-1111-4111-8111-111111111111"
                val sort = "22222222-2222-4222-8222-222222222222"
                assertEquals(
                    FollowupDelivery.Sent,
                    ChatActionContinuation(it).sendIfAllowed(
                        CHAT_PERSONAL,
                        id,
                        "Continue",
                        sort,
                    ) {
                        true
                    },
                )
                val server = api.chats.server
                assertEquals(5, server.requestCount)
                val requests = List(5) { server.requireRequest() }
                assertEquals(
                    listOf("GET", "POST", "GET", "GET", "POST"),
                    requests.map { it.method },
                )
                assertEquals(
                    List(3) { "Bearer original-token" } + List(2) { "Bearer renewed-token" },
                    requests.map { it.getHeader("Authorization") },
                )
                assertEquals(requests[1].body.readUtf8(), requests[4].body.readUtf8())
                assertEquals(setOf(id), api.inputs.keys)
                assertEquals(
                    sort,
                    api.inputs.getValue(id).getValue("chatThreadSortEventId").jsonPrimitive.content,
                )
            }
        }
    }

    @Test
    fun recordedReceiptAfterUnauthorizedSettlesWithoutResending() = runTest {
        ComposerApiFixture().use { api ->
            val respond = api.chats.commandResponse
            val posts = AtomicInteger()
            api.chats.commandResponse = { request ->
                if (request.method == "POST") {
                    posts.incrementAndGet()
                    respond(request)?.setResponseCode(401)
                } else respond(request)
            }
            assertEquals(
                FollowupDelivery.Sent,
                ChatActionContinuation(api.service).sendIfAllowed(
                    CHAT_PERSONAL,
                    BANK_ACCOUNT,
                    "Continue",
                ) {
                    true
                },
            )
            assertEquals(1, posts.get())
            assertEquals(setOf(BANK_ACCOUNT), api.inputs.keys)
        }
    }

    @Test
    fun unauthorizedRecoveryStopsWhenThePrerequisiteExpires() = runTest {
        ComposerApiFixture().use { api ->
            val respond = api.chats.commandResponse
            val posts = AtomicInteger()
            api.chats.commandResponse = { request ->
                if (request.method == "POST") {
                    posts.incrementAndGet()
                    MockResponse().setResponseCode(401)
                } else respond(request)
            }
            val visible = VisibleConversationCards<String>()
            visible.enter("card")
            assertEquals(
                FollowupDelivery.PrerequisiteLost,
                ChatActionContinuation(api.service).sendAutomatically(
                    CHAT_PERSONAL,
                    BANK_ACCOUNT,
                    "Continue",
                    visible,
                    "card",
                    recheck = false,
                ) {
                    posts.get() == 0
                },
            )
            assertEquals(1, posts.get())
            assertTrue(api.inputs.isEmpty())
        }
    }

    @Test
    fun unauthorizedRecoveryResendsAtMostOnceAndDoesNotReplayOtherRejections() = runTest {
        for ((status, expectedPosts) in listOf(401 to 2, 403 to 1)) {
            ComposerApiFixture().use { api ->
                val respond = api.chats.commandResponse
                val posts = AtomicInteger()
                api.chats.commandResponse = { request ->
                    if (request.method == "POST") {
                        posts.incrementAndGet()
                        MockResponse().setResponseCode(status)
                    } else respond(request)
                }
                assertEquals(
                    if (status == 401) FollowupDelivery.Unconfirmed else FollowupDelivery.Refused,
                    ChatActionContinuation(api.service).sendIfAllowed(
                        CHAT_PERSONAL,
                        BANK_ACCOUNT,
                        "Continue",
                    ) {
                        true
                    },
                )
                assertEquals(expectedPosts, posts.get())
                assertTrue(api.inputs.isEmpty())
            }
        }
    }

    @Test
    fun competingReceiptSettlesAManualSendEvenWhenThePostIsRefused() = runTest {
        ComposerApiFixture().use { api ->
            val history = MutableStateFlow(ConversationUiState())
            val respond = api.chats.commandResponse
            api.chats.commandResponse = { request ->
                if (request.method == "POST") {
                    history.value =
                        historyWithInput(CHAT_PERSONAL, BANK_ACCOUNT, FollowupDelivery.Sent)
                    MockResponse().setResponseCode(403)
                } else respond(request)
            }
            val delivery =
                ChatActionContinuation(api.service, history).sendIfAllowed(
                    CHAT_PERSONAL,
                    BANK_ACCOUNT,
                    "Continue",
                ) {
                    true
                }
            assertEquals(FollowupDelivery.Sent, delivery)
            assertEquals(2, api.chats.server.requestCount)
        }
    }

    @Test
    fun separateIdsSurviveAnAmbiguousReceiptAndDefaultCallersKeepTheirIdentity() = runTest {
        ComposerApiFixture().use { api ->
            val continuation = ChatActionContinuation(api.service)
            val id = "11111111-1111-4111-8111-111111111111"
            val sort = "22222222-2222-4222-8222-222222222222"
            api.disconnectSend = true
            assertEquals(
                FollowupDelivery.Sent,
                continuation.sendIfAllowed(CHAT_PERSONAL, id, "Continue", sort) { true },
            )
            assertEquals(
                sort,
                api.inputs.getValue(id).getValue("chatThreadSortEventId").jsonPrimitive.content,
            )
            assertEquals(
                FollowupDelivery.Sent,
                continuation.sendIfAllowed(CHAT_PERSONAL, id, "Continue", sort) { false },
            )
            assertEquals(1, api.requests.count { it.method == "POST" })
            api.disconnectSend = false
            assertEquals(
                FollowupDelivery.Sent,
                continuation.sendIfAllowed(CHAT_PERSONAL, sort, "Continue") { true },
            )
            assertEquals(
                sort,
                api.inputs.getValue(sort).getValue("chatThreadSortEventId").jsonPrimitive.content,
            )
        }
    }

    @Test
    fun lostPrerequisitesNeverDispatchANewInput() = runTest {
        ComposerApiFixture().use { api ->
            assertEquals(
                FollowupDelivery.PrerequisiteLost,
                ChatActionContinuation(api.service).sendIfAllowed(
                    CHAT_PERSONAL,
                    BANK_ACCOUNT,
                    "Continue",
                    BANK_SESSION,
                ) {
                    false
                },
            )
            assertTrue(api.inputs.isEmpty())
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun recordedRevocationSurvivesLeavingChatAndAFailedPrerequisiteCheck() = runTest {
        ComposerApiFixture().use { api ->
            val history = MutableStateFlow(ConversationUiState())
            val visible = VisibleConversationCards<String>()
            visible.enter("card")
            val checking = CompletableDeferred<Unit>()
            val reply = CompletableDeferred<Unit>()
            val delivery = async {
                ChatActionContinuation(api.service, history).sendAutomatically(
                    CHAT_PERSONAL,
                    BANK_ACCOUNT,
                    "Continue",
                    visible,
                    "card",
                    recheck = true,
                ) {
                    checking.complete(Unit)
                    reply.await()
                    throw ApiFailure.Http(404, null, null, null)
                }
            }
            checking.await()
            history.value = historyWithInput(CHAT_PERSONAL, BANK_ACCOUNT, FollowupDelivery.Revoked)
            runCurrent()
            visible.leave("card")
            history.value = ConversationUiState()
            reply.complete(Unit)
            assertEquals(FollowupDelivery.Revoked, delivery.await())
            assertTrue(api.inputs.isEmpty())
        }
    }

    @Test
    fun automaticRetryPreservesSeparateSortEventId() = runTest {
        ComposerApiFixture().use { api ->
            val continuation = ChatActionContinuation(api.service)
            val visible = VisibleConversationCards<String>()
            visible.enter("card")
            val id = "33333333-3333-4333-8333-333333333333"
            val sort = "44444444-4444-4444-8444-444444444444"
            val previous = api.chats.commandResponse
            var posts = 0
            api.chats.commandResponse = { request ->
                if (
                    request.method == "POST" &&
                        request.requestUrl?.encodedPath == "/api/chat/events" &&
                        ++posts <= 2
                ) {
                    jsonResponse("""{"error":{"code":"UNAVAILABLE","message":"Retry"}}""")
                        .setResponseCode(if (posts == 1) 429 else 503)
                } else {
                    previous(request)
                }
            }
            assertEquals(
                FollowupDelivery.Sent,
                continuation.sendAutomatically(
                    CHAT_PERSONAL,
                    id,
                    "Continue",
                    visible,
                    "card",
                    recheck = true,
                    sortEventId = sort,
                ) {
                    true
                },
            )
            assertEquals(3, posts)
            assertEquals(
                sort,
                api.inputs.getValue(id).getValue("chatThreadSortEventId").jsonPrimitive.content,
            )
            assertEquals(1, api.inputs.size)
        }
    }

    @Test
    fun recordedMatchesThreadIdCaseInsensitivelyAndLowercasedReceiptKeys() = runTest {
        ComposerApiFixture().use { api ->
            val mixedActionId = "AAAAAAAA-BBBB-4CCC-8DDD-EEEEEEEEEEEE"
            val history =
                MutableStateFlow(
                    historyWithInput(
                        CHAT_PERSONAL.uppercase(),
                        mixedActionId.lowercase(),
                        FollowupDelivery.Sent,
                    ),
                )
            val continuation = ChatActionContinuation(api.service, history)
            assertEquals(
                FollowupDelivery.Sent,
                continuation.recorded(CHAT_PERSONAL, mixedActionId),
            )
        }
    }
}
