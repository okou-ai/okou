package ai.okou.android.chat

import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.api.ApiFailure
import ai.okou.android.jsonResponse
import ai.okou.android.resolvePalette
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = BrowserTestApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp",
)
class BrowserAuthorizationCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val threadId = "10000000-0000-7000-8000-000000000001"
    private val otherThreadId = "10000000-0000-7000-8000-000000000002"
    private val authorizationId = "11111111-1111-4111-8111-111111111111"
    private val browserToken = "vm0_browser_authorization_request_${"A".repeat(43)}"
    private val otherToken = "vm0_browser_authorization_request_${"B".repeat(43)}"

    @Test
    fun browserAppliesAndRetriesFailedContinuationWithSameIdempotentId() {
        BrowserHttpFixture().use { fixture ->
            val approvals = AtomicInteger()
            val approved = AtomicBoolean()
            val attempts = AtomicInteger()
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
            val continuation =
                FakeBrowserContinuation(
                    onSend = {
                        if (attempts.incrementAndGet() == 1) {
                            throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
                        }
                        FollowupDelivery.Sent
                    },
                )
            render(
                fixture,
                listOf(BrowserAuthorizationTarget(browserToken, threadId, "Continue the task")),
                continuation,
            )
            compose.tapCardAction("Allow Cloud Browser")
            compose.waitForCardText("Access allowed. Couldn’t send the follow-up.")
            compose.onNodeWithText("Continue").assertIsEnabled()

            compose.tapCardAction("Continue")
            compose.waitForCardText("Follow-up sent")

            assertEquals(1, approvals.get())
            assertEquals(
                listOf(authorizationId, authorizationId),
                continuation.sends.map { it.actionId },
            )
            assertEquals(
                listOf(authorizationId, authorizationId),
                continuation.sends.map { it.sortEventId },
            )
            assertTrue(
                continuation.sends.all {
                    it.threadId == threadId && it.prompt == "Continue the task"
                },
            )
            compose.onNodeWithText("Allow Cloud Browser").assertDoesNotExist()
            compose.onNodeWithText("Continue").assertDoesNotExist()
        }
    }

    @Test
    fun browserChecksTheAuthoritativeChatAndCancellationDoesNotSubmit() {
        BrowserHttpFixture().use { fixture ->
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
            render(
                fixture,
                listOf(
                    BrowserAuthorizationTarget(browserToken, threadId, null),
                    BrowserAuthorizationTarget(otherToken, threadId, null),
                ),
            )
            compose.waitForCardText("Action unavailable")
            compose.tapCardAction("Cancel")
            compose.waitForCardText("Request canceled")
            compose.onNodeWithText("Allow Cloud Browser").assertDoesNotExist()
            assertEquals(0, writes.get())
        }
    }

    @Test
    fun failedBrowserReadRecoversOnForegroundAndReusesAllowForAFailedSubmission() {
        BrowserHttpFixture().use { fixture ->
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
            render(
                fixture,
                listOf(BrowserAuthorizationTarget(browserToken, threadId, null)),
                invalidations = changes,
            )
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
        BrowserHttpFixture().use { fixture ->
            val readable = AtomicBoolean()
            val approved = AtomicBoolean()
            val writes = AtomicInteger()
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val continuation = FakeBrowserContinuation()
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
            render(
                fixture,
                listOf(BrowserAuthorizationTarget(browserToken, threadId, "Continue the task")),
                continuation,
                invalidations = changes,
            )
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
            assertTrue(continuation.sends.isEmpty())
            compose.tapCardAction("Continue")
            compose.waitForCardText("Follow-up sent")
            assertEquals(listOf(authorizationId), continuation.sends.map { it.actionId })
            assertEquals(0, writes.get())
        }
    }

    @Test
    fun historyReceiptReconcilesBrowserCardWithoutCompositionLocalReceipts() {
        BrowserHttpFixture().use { fixture ->
            val continuation = FakeBrowserContinuation()
            fixture.commandResponse = { request ->
                if (request.path == "/api/browser/authorization-requests/$browserToken") {
                    browserRequest(threadId, approved = true)
                } else null
            }
            render(
                fixture,
                listOf(BrowserAuthorizationTarget(browserToken, threadId, "Continue the task")),
                continuation,
            )
            compose.waitForCardText("Continue")

            compose.runOnIdle {
                continuation.setReceipt(threadId, authorizationId, FollowupDelivery.Sent)
            }
            compose.waitForCardText("Follow-up sent")
            compose.onNodeWithText("Continue").assertDoesNotExist()
        }
    }

    private fun render(
        fixture: BrowserHttpFixture,
        requests: List<BrowserAuthorizationTarget>,
        continuation: ConversationActionContinuation = FakeBrowserContinuation(),
        invalidations: Flow<ChatChanges> = emptyFlow(),
        dark: Boolean = false,
    ) {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val model = BrowserAuthorizationModel(fixture.authorizations, continuation, {}, {}, scope)
        scope.launch { invalidations.collect(model::onChatChanges) }
        compose.activity.lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_DESTROY) job.cancel()
            },
        )
        compose.setContent {
            OkouTheme(dark = dark) {
                Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                    for (request in requests) {
                        BrowserAuthorizationCard(request, model, Modifier.conversationFrame())
                    }
                }
            }
        }
    }

    private fun browserRequest(chatId: String, approved: Boolean): MockResponse {
        val completion = if (approved) "\"2026-12-08T00:00:00Z\"" else "null"
        return jsonResponse(
            """{"id":"$authorizationId","chatThreadId":"$chatId","expiresAt":"2026-12-08T01:00:00Z","completedAt":$completion,"cloudBrowserEnabled":$approved}""",
        )
    }
}
