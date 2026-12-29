package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.ExternalConversationActionBlock as Block
import ai.okou.android.connectors.*
import ai.okou.android.connectors.ConnectorAccountPolicyChoice as AccountPolicyChoice
import androidx.compose.runtime.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.lifecycle.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class ConnectorConversationCardTest : ActivityComposeFixture() {
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val card = hasTestTag("connector-conversation-card") and hasClickAction()

    @Test
    fun visibleMemberCardRefreshesPolicyAndSettlesFromTheSameChatReceipt() =
        compose.withConnectorApi { fixture ->
            val requestId = "30000000-0000-4000-8000-000000000001"
            val account = CONNECTOR_CALENDAR_PRIMARY
            fixture.expiredExactAccountId = account
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val chat = memberApprovalChat()
            val history = MutableStateFlow(ConversationUiState(thread = chat))
            renderCard(memberApprovalBlock(requestId), invalidations = changes, history = history) {
                error("Refresh must not send another continuation")
            }
            val allow = hasText("Allow") and hasClickAction() and inApprovalSheet
            val scope = "This approval applies to the account across your chats in this workspace."
            waitNode(card and hasText("Reconnect required", substring = true), 5_000)
            node(card).assert(hasText("工作日历", substring = true))
            node(allow).assertDoesNotExist()
            assertTrue(fixture.memberApprovals.isEmpty())

            // Restoring this account elsewhere makes the original approval available again.
            fixture.expiredExactAccountId = null
            emitChange(changes, ChatChanges(connectorSlugs = setOf(CONNECTOR_CALENDAR)))
            waitNode(card and hasText("Approve connector account", substring = true), 5_000)
            compose.openApproval("connector-conversation-card")
            waitNode(hasText("Continue") and hasClickAction() and inApprovalSheet, 5_000)
            listOf("Google Calendar", "工作日历", "calendar@example.com").forEach {
                node(hasText(it, substring = true) and inApprovalSheet).scrollAndAssertDisplayed()
            }
            text(scope).assertDoesNotExist()
            runBlocking {
                fixture.service.setAccountPolicy(
                    CONNECTOR_CALENDAR,
                    account,
                    AccountPolicyChoice.Deny,
                )
            }
            emitChange(changes, ChatChanges(connectorSlugs = setOf(CONNECTOR_CALENDAR)))
            waitAny(allow, 5_000)
            text(scope).assertIsDisplayed()
            fixture.rejectPolicyReadStatus = 400
            emitChange(changes, ChatChanges(connectorSlugs = setOf(CONNECTOR_CALENDAR)))
            waitText("Couldn’t check this request.", 5_000)
            node(allow).assertIsDisplayed().assertIsNotEnabled()
            fixture.rejectPolicyReadStatus = null
            emitChange(changes, ChatChanges(connectorSlugs = setOf(CONNECTOR_CALENDAR)))
            waitAny(allow and isEnabled(), 5_000)
            val transcript = memberApprovalTranscript(requestId)
            onIdle {
                history.value =
                    ConversationUiState(thread = chat.copy(id = account), transcript = transcript)
            }
            node(allow).assertIsDisplayed()
            onIdle {
                history.value =
                    ConversationUiState(
                        thread = chat,
                        transcript = memberApprovalTranscript(requestId, HistoryRole.Assistant),
                    )
            }
            node(allow).assertIsDisplayed()
            onIdle { history.value = ConversationUiState(thread = chat, transcript = transcript) }
            waitText("Follow-up sent", 5_000)
            assertMissing(node(allow), text(scope))
            assertEquals(emptyList<String>(), fixture.memberApprovals.toList())
        }

    @Test
    @KeyboardInput
    fun revokedPermissionUpdatesOpenReviewAndDurationMenuSupportsKeyboardNavigation() {
        val apiFixture = PermissionApi()
        apiFixture.setGrant("github", "repo:read")
        apiFixture.setGrant("slack", "messages:read")
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        val sent = CopyOnWriteArrayList<SendRequestVariant1>()
        compose.withConnectorServer(apiFixture) {
            renderCard(batchRequest(), invalidations = changes) { request ->
                sent += request
                AcceptedInput(checkNotNull(request.threadId))
            }
            openReview()
            compose.onApprovalText("Continue").assertIsDisplayed()
            apiFixture.setGrant("github", null)
            emitChange(changes, ChatChanges(connectorPermissions = true))
            val allow = hasText("Allow") and hasClickAction()
            waitAny(allow)
            assertEquals(emptyList<String>(), apiFixture.writes.toList())
            assertEquals(0, sent.size)
            val duration = text("Access duration")
            duration.scrollAndAssertDisplayed().assertTextContains("24 hours")
            duration.focus()
            duration.assertIsFocused().press(Key.Enter)
            val menu = inTag("workspace_popup")
            val day = compose.onNode(hasText("24 hours") and menu)
            day.assertIsFocused().assertIsSelected().press(Key.DirectionDown)
            val week = compose.onNode(hasText("7 days") and menu)
            week.assertIsFocused().press(Key.Enter)
            duration.assertTextContains("7 days").assertFocusedWhenDialogGainsFocus()
            duration.press(Key.Enter)
            week.assertIsFocused().assertIsSelected().press(Key.Escape)
            duration.assertIsFocused().assertTextContains("7 days")
            node(allow).clickAndExpect { waitText("Follow-up sent") }
            assertEquals(listOf("github:7d"), apiFixture.writes.toList())
            assertEquals(1, sent.size)
        }
    }

    @Test
    fun rejectingTheFirstPermissionWriteKeepsDurationEditableAfterReopeningTheReview() {
        val apiFixture = PermissionApi(rejectFirstWrite = true)
        compose.withConnectorServer(apiFixture) {
            renderCard(batchRequest()) { AcceptedInput(checkNotNull(it.threadId)) }
            openReview()
            text("Allow").clickAndExpect { waitText("Couldn’t save the request.", 5_000) }
            assertEquals(listOf("github:24h"), apiFixture.writes.toList())
            compose.closeApproval()
            openReview("Couldn’t save the request.")
            text("Access duration").assertIsEnabled()
            selectDuration("7 days")
            text("Allow").clickAndExpect { waitText("Follow-up sent", 5_000) }
            assertEquals(listOf("github:24h", "github:7d", "slack:7d"), apiFixture.writes.toList())
        }
    }

    @Test
    fun savedBatchOffersAnEditableReviewAfterRevocation() {
        val api = PermissionApi()
        val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        val block = batchRequest(prompt = null)
        compose.withConnectorServer(api) {
            renderCard(block, invalidations = changes)
            openReview()
            text("Allow").clickAndExpect { waitText("Request saved", 5_000) }
            api.setGrant("slack", null)
            emitChange(changes, ChatChanges(connectorSlugs = setOf("slack")))
            openReview()
            compose.onNodeWithText("Currently allowed", substring = true).assertIsDisplayed()
            text("Access duration").assertIsEnabled()
            selectDuration("7 days")
            assertEquals(listOf("github:24h", "slack:24h"), api.writes.toList())
        }
    }

    private fun waitNode(matcher: SemanticsMatcher, timeoutMs: Long = 10_000) =
        waitAny(matcher, timeoutMs)

    private fun waitText(text: String, timeoutMs: Long = 10_000) =
        waitNode(hasText(text, substring = true), timeoutMs)

    private fun openReview(status: String = "Waiting for your confirmation") {
        val waiting = card and hasText(status, substring = true)
        waitNode(waiting)
        node(waiting).clickAndExpect { waitNode(hasTestTag(ConversationApprovalSheetTag)) }
    }

    private fun emitChange(changes: MutableSharedFlow<ChatChanges>, change: ChatChanges): Unit =
        onIdle {
            check(changes.tryEmit(change))
        }

    private fun selectDuration(label: String) = clickThrough(text("Access duration"), text(label))

    private fun batchRequest(prompt: String? = "Continue after the review") =
        Block.Connector(
            "/connectors/permissions/batch",
            ConnectorConversationRequest(
                threadId,
                prompt,
                ConnectorConversationAction.Permissions(
                    listOf(Permission("github", "repo:read"), Permission("slack", "messages:read")),
                    allow = true,
                    duration = PermissionDuration.Day,
                    batch = true,
                ),
            ),
        )

    private fun memberApprovalTranscript(
        requestId: String,
        role: HistoryRole = HistoryRole.User,
    ): HistoryTranscript =
        projectEvents(
            if (role == HistoryRole.Assistant) testHistoryEvent(requestId, 1, threadId)
            else promptInputHistoryEvent(requestId, threadId, "Calendar"),
            threadId = threadId,
        )

    private fun memberApprovalBlock(requestId: String) =
        Block.Connector(
            "/connectors/accounts/$CONNECTOR_CALENDAR_PRIMARY/member-approval",
            ConnectorConversationRequest(
                threadId,
                "Read the calendar",
                ConnectorConversationAction.MemberApproval(
                    CONNECTOR_CALENDAR,
                    custom = false,
                    CONNECTOR_CALENDAR_PRIMARY,
                    requestId,
                ),
            ),
        )

    private inner class PermissionApi(
        private val failFirstSlackWrite: Boolean = false,
        private val rejectFirstWrite: Boolean = false,
    ) : Dispatcher() {
        val writes = CopyOnWriteArrayList<String>()
        @Volatile var missingGrantTarget: String? = null
        @Volatile var failReads: Boolean = false
        private val grants = ConcurrentHashMap<String, String>()
        private val slackWrites = AtomicInteger()

        fun setGrant(slug: String, permission: String?) {
            if (permission == null) grants.remove(slug) else grants[slug] = permission
        }

        override fun dispatch(request: RecordedRequest): MockResponse {
            val url = checkNotNull(request.requestUrl)
            return when {
                url.encodedPath.startsWith("/api/connector-catalog/") &&
                    url.encodedPath.endsWith("/permissions") -> {
                    if (failReads) return httpStatusResponse(503, retryAfter = "0")
                    val slug = url.pathSegments[2]
                    val label = if (slug == "github") "GitHub" else "Slack"
                    val permission = if (slug == "github") "repo:read" else "messages:read"
                    """{"permissions":{"connectorSlug":"$slug","label":"$label","icon":{"url":"https://example.test/icon.png","invertInDarkMode":false},"permissionCount":1,"permissions":[{"name":"$permission"}],"categories":null,"defaultPolicy":{"permissionDefault":"ask","unknownPolicy":"ask"}}}"""
                        .toJsonResponse()
                }
                url.encodedPath == "/api/connector-permissions" && request.method == "GET" ->
                    rules(checkNotNull(url.queryParameter("connectorSlug")))
                url.encodedPath == "/api/connector-permissions" && request.method == "PUT" -> {
                    val body = parseJsonObject(request.body.readUtf8())
                    assertEquals("patch", body.str("mode"))
                    val slug = body.getValue("target").jsonObject.str("connectorSlug")
                    val grant = body.getValue("grants").jsonArray.single().jsonObject
                    val duration = grant.str("expiresIn")
                    writes += "$slug:$duration"
                    if (rejectFirstWrite && writes.size == 1)
                        return MockResponse().setResponseCode(400)
                    if (
                        slug == "slack" && failFirstSlackWrite && slackWrites.getAndIncrement() == 0
                    )
                        return MockResponse().setResponseCode(503)
                    grants[slug] = grant.str("permission")
                    rules(slug)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        private fun rules(slug: String): MockResponse {
            if (failReads) return httpStatusResponse(503, retryAfter = "0")
            if (slug == missingGrantTarget) return MockResponse().setResponseCode(404)
            val permission = grants[slug]
            val values =
                if (permission == null) "[]"
                else
                    """[{"permission":"$permission","action":"allow","expiresAt":"2099-01-01T00:00:00Z"}]"""
            val body = """{"target":{"kind":"builtin","connectorSlug":"$slug"},"grants":$values}"""
            return body.toJsonResponse()
        }
    }

    private fun memberApprovalChat() = testConfirmedChat(threadId, "Calendar", muted = null)
}
