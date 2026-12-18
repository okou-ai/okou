package ai.okou.android.chat

import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.httpStatusResponse
import ai.okou.android.jsonResponse
import ai.okou.android.resolvePalette
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.ext.junit.rules.ActivityScenarioRule
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class BrowserAuthorizationCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val threadId = "10000000-0000-7000-8000-000000000001"
    private val otherThreadId = "10000000-0000-7000-8000-000000000002"
    private val authorizationId = "11111111-1111-4111-8111-111111111111"
    private val browserToken = "vm0_browser_authorization_request_${"A".repeat(43)}"
    private val otherToken = "vm0_browser_authorization_request_${"B".repeat(43)}"

    @Test
    fun browserAppliesAndRetriesFailedContinuationWithSameIdempotentId() {
        ChatListApiFixture().use { fixture ->
            val approvals = AtomicInteger()
            val approved = AtomicBoolean()
            val sends = CopyOnWriteArrayList<SendRequestVariant1>()
            fixture.commandResponse = { request ->
                when {
                    request.path == "/api/browser/authorization-requests/$browserToken" ->
                        browserRequest(threadId, approved.get())
                    request.path == "/api/browser/authorization-requests/$browserToken/apply" -> {
                        assertEquals("POST", request.method)
                        assertEquals("{}", request.body.readUtf8())
                        approvals.incrementAndGet()
                        approved.set(true)
                        jsonResponse("""{"ok":true,"cloudBrowserEnabled":true}""")
                    }
                    else -> null
                }
            }
            val composer =
                object : ChatComposerService by TestChatComposerService() {
                    override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                        sends += request
                        if (sends.size == 1) {
                            throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
                        }
                        return AcceptedInput(threadId)
                    }
                }
            val link =
                "/browser/authorize/$browserToken?threadId=$threadId&callbackPrompt=Continue+the+task"
            render(fixture, "[Enable browser]($link)", composer)
            compose.tapCardAction("Allow Cloud Browser")
            compose.waitForCardText("Access allowed. Couldn’t send the follow-up.")
            compose.onNodeWithText("Continue").assertIsEnabled()

            compose.tapCardAction("Continue")
            compose.waitForCardText("Follow-up sent")

            assertEquals(1, approvals.get())
            assertEquals(listOf(authorizationId, authorizationId), sends.map { it.clientEventId })
            assertEquals(
                listOf(authorizationId, authorizationId),
                sends.map { it.chatThreadSortEventId },
            )
            assertTrue(sends.all { it.threadId == threadId && it.prompt == "Continue the task" })
            compose.onNodeWithText("Allow Cloud Browser").assertDoesNotExist()
            compose.onNodeWithText("Continue").assertDoesNotExist()
        }
    }

    @Test
    fun browserChecksTheAuthoritativeChatAndCancellationDoesNotSubmit() {
        ChatListApiFixture().use { fixture ->
            val writes = AtomicInteger()
            fixture.commandResponse = { request ->
                when {
                    request.method == "POST" &&
                        request.path?.startsWith("/api/browser/") == true -> {
                        writes.incrementAndGet()
                        httpStatusResponse(500)
                    }
                    request.path == "/api/browser/authorization-requests/$browserToken" ->
                        browserRequest(threadId, false)
                    request.path == "/api/browser/authorization-requests/$otherToken" ->
                        browserRequest(otherThreadId, false)
                    else -> null
                }
            }
            render(fixture, "/browser/authorize/$browserToken\n\n/browser/authorize/$otherToken")
            compose.waitForCardText("Action unavailable")
            compose.tapCardAction("Cancel")
            compose.waitForCardText("Request canceled")
            compose.onNodeWithText("Allow Cloud Browser").assertDoesNotExist()
            assertEquals(0, writes.get())
        }
    }

    @Test
    fun failedBrowserReadRecoversOnForegroundAndReusesAllowForAFailedSubmission() {
        ChatListApiFixture().use { fixture ->
            val reads = AtomicInteger()
            val writes = AtomicInteger()
            val approved = AtomicBoolean()
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            fixture.commandResponse = { request ->
                when (request.path) {
                    "/api/browser/authorization-requests/$browserToken" ->
                        if (reads.incrementAndGet() == 1) httpStatusResponse(400)
                        else browserRequest(threadId, approved.get())
                    "/api/browser/authorization-requests/$browserToken/apply" -> {
                        writes.incrementAndGet()
                        httpStatusResponse(400)
                    }
                    else -> null
                }
            }
            render(fixture, "/browser/authorize/$browserToken", invalidations = changes)
            compose.waitForCardText("Couldn’t check this Cloud Browser request.")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose.assertStatusColor(
                "Couldn’t check this Cloud Browser request.",
                colors.onSurfaceVariant,
            )
            compose.onNodeWithText("Try again").assertDoesNotExist()
            compose.reenterForeground()
            compose.tapCardAction("Allow Cloud Browser")
            compose.waitForCardText("Couldn’t allow Cloud Browser access.")
            compose.assertStatusColor("Couldn’t allow Cloud Browser access.", colors.error)
            compose.onNodeWithText("Check status").assertDoesNotExist()
            compose.onNodeWithText("Allow Cloud Browser").assertIsEnabled()

            compose.runOnIdle {
                approved.set(true)
                check(changes.tryEmit(ChatChanges(resync = true)))
            }
            compose.waitForCardText("Cloud Browser access allowed")
            compose.onNodeWithText("Allow Cloud Browser").assertDoesNotExist()
            assertEquals(1, writes.get())
        }
    }

    @Test
    fun browserResyncRecoversAnUnreadRequestAndOffersOnlyContinueAfterExternalApproval() {
        ChatListApiFixture().use { fixture ->
            val readable = AtomicBoolean()
            val approved = AtomicBoolean()
            val writes = AtomicInteger()
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val sent = CopyOnWriteArrayList<String?>()
            fixture.commandResponse = { request ->
                when (request.path) {
                    "/api/browser/authorization-requests/$browserToken" ->
                        if (readable.get()) browserRequest(threadId, approved.get())
                        else httpStatusResponse(400)
                    "/api/browser/authorization-requests/$browserToken/apply" -> {
                        writes.incrementAndGet()
                        httpStatusResponse(400)
                    }
                    else -> null
                }
            }
            val composer =
                object : ChatComposerService by TestChatComposerService() {
                    override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
                        sent += request.clientEventId
                        return AcceptedInput(threadId)
                    }
                }
            val link =
                "/browser/authorize/$browserToken?threadId=$threadId&callbackPrompt=Continue+the+task"
            render(fixture, "[Enable browser]($link)", composer, invalidations = changes)
            compose.waitForCardText("Couldn’t check this Cloud Browser request.")

            compose.runOnIdle {
                readable.set(true)
                check(changes.tryEmit(ChatChanges(resync = true)))
            }
            compose.waitForCardText("Allow Cloud Browser")
            compose.onNodeWithText("Cancel").assertIsEnabled()

            compose.runOnIdle {
                approved.set(true)
                check(changes.tryEmit(ChatChanges(resync = true)))
            }
            compose.waitForCardText("Cloud Browser access allowed")
            compose.onNodeWithText("Cancel").assertDoesNotExist()
            assertTrue(sent.isEmpty())
            compose.tapCardAction("Continue")
            compose.waitForCardText("Follow-up sent")
            assertEquals(listOf(authorizationId), sent.toList())
            assertEquals(0, writes.get())
        }
    }

    @Test
    fun historyReceiptReconcilesBrowserCardWithoutCompositionLocalReceipts() {
        ChatListApiFixture().use { fixture ->
            val history = MutableStateFlow(ConversationUiState())
            fixture.commandResponse = { request ->
                if (request.path == "/api/browser/authorization-requests/$browserToken") {
                    browserRequest(threadId, approved = true)
                } else null
            }
            val link =
                "/browser/authorize/$browserToken?threadId=$threadId&callbackPrompt=Continue+the+task"
            render(fixture, "[Enable browser]($link)", history = history)
            compose.waitForCardText("Continue")

            compose.runOnIdle {
                history.value = historyWithInput(threadId, authorizationId, FollowupDelivery.Sent)
            }
            compose.waitForCardText("Follow-up sent")
            compose.onNodeWithText("Continue").assertDoesNotExist()
        }
    }

    private fun render(
        fixture: ChatListApiFixture,
        markdown: String,
        composer: ChatComposerService = TestChatComposerService(),
        invalidations: Flow<ChatChanges> = emptyFlow(),
        history: StateFlow<ConversationUiState>? = null,
        dark: Boolean = false,
    ) {
        compose.renderMarkdownActionCard(
            threadId = threadId,
            markdown = markdown,
            invalidations = invalidations,
            dark = dark,
        ) { scope ->
            ConversationActionCardStores(
                browserAuthorizations =
                    BrowserAuthorizationModel(
                        fixture.service.conversationActions,
                        composer,
                        {},
                        {},
                        scope,
                        history = history,
                    ),
            )
        }
    }

    private fun browserRequest(chatId: String, approved: Boolean): MockResponse {
        val completion = if (approved) "\"2026-12-08T00:00:00Z\"" else "null"
        return jsonResponse(
            """{"id":"$authorizationId","chatThreadId":"$chatId","expiresAt":"2026-12-08T01:00:00Z","completedAt":$completion,"cloudBrowserEnabled":$approved}""",
        )
    }
}

internal fun ComposeTestRule.assertStatusColor(text: String, expected: Color) {
    onNodeWithText(text, useUnmergedTree = true).assertTextColor(expected)
}

internal fun ComposeTestRule.waitForCardText(value: String) {
    waitUntilAtLeastOneExists(hasText(value), 10_000)
}

internal fun ComposeTestRule.tapCardAction(value: String, fromDialog: Boolean = false) {
    val button =
        hasText(value) and
            hasClickAction() and
            if (fromDialog) hasAnyAncestor(isDialog()) else !hasAnyAncestor(isDialog())
    waitUntilAtLeastOneExists(button, 10_000)
    onNode(button).performClick()
}

internal fun AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>
    .reenterForeground() {
    val scenario = activityRule.scenario
    scenario.moveToState(Lifecycle.State.STARTED)
    scenario.moveToState(Lifecycle.State.RESUMED)
}

internal fun ComposeContentTestRule.renderMarkdownActionCard(
    threadId: String,
    markdown: String,
    invalidations: Flow<ChatChanges> = emptyFlow(),
    fontScale: Float? = null,
    dark: Boolean = false,
    includeOverlayHost: Boolean = false,
    showCard: () -> Boolean = { true },
    stores: (CoroutineScope) -> ConversationActionCardStores,
) {
    setContent {
        val cards = viewModel {
            ConversationActionCards.forTesting(changes = invalidations, build = stores)
        }
        val body: @Composable () -> Unit = {
            OkouTheme(dark = dark) {
                if (includeOverlayHost) ConversationCardOverlayHost(cards)
                if (showCard()) {
                    Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                        HistoryMarkdown(
                            source = markdown,
                            style = MaterialTheme.typography.bodyLarge,
                            artifacts = null,
                            messageId = "assistant-message",
                            artifactTurnKey = "assistant-message",
                            actionContext = ConversationActionContext(threadId),
                        )
                    }
                }
            }
        }
        if (fontScale != null) {
            CompositionLocalProvider(
                LocalConversationActionCards provides cards,
                LocalDensity provides Density(1f, fontScale),
                content = body,
            )
        } else {
            CompositionLocalProvider(LocalConversationActionCards provides cards, content = body)
        }
    }
}
