package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.BrowserUserActionFieldKind as FieldKind
import ai.okou.android.chat.BrowserUserActionInputType as InputType
import ai.okou.android.chat.BrowserUserActionState as ActionState
import android.os.Looper
import android.view.WindowManager
import androidx.activity.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = BrowserTestApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp",
)
class BrowserUserActionCardTest {
    private val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val dark = mutableStateOf(false)
    private val validationError = "Enter a value that matches the website requirements."
    private val cardTag = "browser-user-action-card"
    private val sheetTag = "browser-input-sheet"

    @Test
    fun protectedSheetMasksPasswordsAndDropsEditsOnDismissal() = withApi { api ->
        api.response =
            browserInputResponse(
                browserInputField(
                    "password",
                    FieldKind.PASSWORD,
                    InputType.PASSWORD,
                    label = "Site password",
                ),
            )
        val visible = mutableStateOf(true)
        render(api) { if (visible.value) BrowserUserActionCard(browserInputRequest, it) }
        openSheet("Site password (required)")
        compose.runOnIdle {
            val dialog = checkNotNull(ShadowDialog.getLatestDialog())
            assertTrue(
                checkNotNull(dialog.window).attributes.flags and
                    WindowManager.LayoutParams.FLAG_SECURE != 0,
            )
        }
        compose.onNode(hasSetTextAction()).performTextInput("fixture password")
        compose.runOnIdle { visible.value = false }
        compose.onNode(hasTestTag(cardTag)).assertDoesNotExist()
        desc("Show password").performClick()
        desc("Hide password").assertIsDisplayed()
        compose.runOnIdle { visible.value = true }
        closeSheet()
        openSheet("Site password (required)")
        desc("Show password").assertIsDisplayed()
        text("Fill & return").assertIsDisplayed().assertIsEnabled().performClick()
        text(validationError).assertIsDisplayed()
        api.assertNoApply()
    }

    @Test
    fun revocationIsVisibleWhileTheFollowupPostIsStillWaitingForItsResponse() = withApi { api ->
        val action = browserInputResponse(state = ActionState.SUCCEEDED)
        api.response = action
        val sending = CountDownLatch(1)
        val reply = CompletableDeferred<Unit>()
        api.continuation.onSend = {
            sending.signalAndAwait { reply.await() }
            api.continuation.recorded(it.threadId, it.actionId) ?: FollowupDelivery.Sent
        }
        val settled = CountDownLatch(1)
        render(api) { model ->
            LaunchedEffect(model) {
                model.observe(browserInputRequest).first {
                    it?.followup == FollowupState.Revoked && it.operation == null
                }
                settled.countDown()
            }
            BrowserUserActionCard(browserInputRequest, model)
        }
        completeOnExit(reply) {
            openDetails("Continue")
            click("Continue")
            waitLatch(sending)
            api.continuation.setReceipt(
                browserInputRequest.threadId,
                action.callbackIds.success.clientEventId,
                FollowupDelivery.Revoked,
            )
            assertFollowupRevoked()
        }
        // The transcript can update the label before the owner receives the HTTP response.
        waitLatch(settled)
        text("Follow-up revoked").assertIsDisplayed()
        assertEquals(1, api.continuation.sends.size)
    }

    @Test
    fun transcriptRevocationSettlesFailedBrowserFollowup() = withApi { api ->
        val action = browserInputResponse(state = ActionState.SUCCEEDED)
        api.response = action
        api.continuation.onSend = { throw ApiFailure.Network(IOException("Follow-up failed")) }
        renderCard(api)
        openDetails("Continue")
        click("Continue")
        waitText("Couldn’t send the follow-up.")
        assertEnabled("Continue")
        assertAbsent("Check status")
        compose.runOnIdle {
            api.continuation.setReceipt(
                browserInputRequest.threadId,
                action.callbackIds.cancellation.clientEventId,
                FollowupDelivery.Revoked,
            )
        }
        text("Continue").assertIsDisplayed()
        compose.runOnIdle {
            api.continuation.setReceipt(
                browserInputRequest.threadId,
                action.callbackIds.success.clientEventId,
                FollowupDelivery.Revoked,
            )
        }
        assertFollowupRevoked()
        assertEquals(1, api.continuation.sends.size)
        assertTrue(api.requests.all { it.method == "GET" })
    }

    private inner class CardScope : Closeable {
        private val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        var actionModel: BrowserUserActionModel? = null

        override fun close() {
            try {
                compose.runOnUiThread { actionModel?.clear() }
            } finally {
                job.cancel()
                compose.waitUntil("browser card cancellation to complete", 5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    job.isCompleted
                }
            }
        }
    }

    private fun <T : Closeable> T.useForCard(block: CardScope.(T) -> Unit): Unit = use { api ->
        CardScope().use { owner -> compose.activityRule.scenario.use { owner.block(api) } }
    }

    private fun withApi(block: CardScope.(BrowserUserActionTestFixture) -> Unit) =
        BrowserUserActionTestFixture().useForCard(block)

    private fun text(label: String) = compose.onNodeWithText(label)

    private fun desc(label: String) = compose.onNodeWithContentDescription(label)

    private fun click(label: String) = text(label).performClick()

    private fun CardScope.renderCard(
        api: BrowserUserActionTestFixture,
        changes: Flow<ChatChanges> = emptyFlow(),
        showOverlay: () -> Boolean = { true },
    ) = render(api, changes, showOverlay) { BrowserUserActionCard(browserInputRequest, it) }

    private fun openSheet(readyText: String) {
        openCard()
        waitText(readyText)
        compose.onNodeWithTag(sheetTag).assertExists()
    }

    private fun waitText(text: String) = waitMatcher(hasText(text))

    private fun waitMatcher(matcher: SemanticsMatcher) =
        compose.waitUntilAtLeastOneExists(matcher, 5_000)

    private fun waitLatch(latch: CountDownLatch) =
        compose.waitUntil(5_000) {
            compose.waitForIdle()
            latch.count == 0L
        }

    private fun assertAbsent(vararg labels: String) = labels.forEach {
        text(it).assertDoesNotExist()
    }

    private fun assertEnabled(vararg labels: String) = labels.forEach {
        text(it).assertIsDisplayed().assertIsEnabled()
    }

    private fun assertFollowupRevoked() {
        waitText("Follow-up revoked")
        text("Follow-up revoked").assertIsDisplayed()
        assertAbsent("Check status", "Continue")
    }

    private fun BrowserUserActionTestFixture.assertNoApply() =
        assertTrue(requests.none { it.path.orEmpty().endsWith("/apply") })

    private fun CardScope.render(
        api: BrowserUserActionTestFixture,
        changes: Flow<ChatChanges> = emptyFlow(),
        showOverlay: () -> Boolean = { true },
        content: @Composable (BrowserUserActionModel) -> Unit,
    ) {
        val model = BrowserUserActionModel(api.service, api.continuation, {}, { throw it }, scope)
        actionModel = model
        scope.launch { changes.collect(model::onChatChanges) }
        compose.setContent {
            OkouTheme(dark = dark.value) {
                content(model)
                if (showOverlay()) {
                    val entry = model.activeEntry(browserInputRequest)
                    entry?.editor?.let { editor ->
                        BrowserUserActionSheet(entry, editor, model) {
                            model.dismiss(browserInputRequest)
                        }
                    }
                }
            }
        }
    }

    private val authThreadId = "10000000-0000-7000-8000-000000000001"
    private val authorizationId = "11111111-1111-4111-8111-111111111111"
    private val browserToken = "vm0_browser_authorization_request_${"A".repeat(43)}"
    private val authPath = "/api/browser/authorization-requests/$browserToken"

    @Test
    fun browserAppliesAndRetriesFailedContinuationWithSameIdempotentId() {
        val approvals = AtomicInteger()
        val approved = AtomicBoolean()
        val attempts = AtomicInteger()
        val continuation = FakeBrowserContinuation {
            if (attempts.incrementAndGet() == 1) {
                throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
            }
            FollowupDelivery.Sent
        }
        withAuthCard(
            continuation = continuation,
            respond = { request ->
                when (request.path) {
                    authPath -> browserRequest(authThreadId, approved.get())
                    "$authPath/apply" -> {
                        assertEquals("POST", request.method)
                        assertEquals("{}", request.body.readUtf8())
                        approvals.incrementAndGet()
                        approved.set(true)
                        """{"ok":true,"cloudBrowserEnabled":true}""".toJsonResponse()
                    }
                    else -> null
                }
            },
        ) {
            compose.openAuthorization()
            compose.tapCardAction("Allow Cloud Browser", fromDialog = true)
            compose.waitForCardText("Access allowed. Couldn’t send the follow-up.")
            text("Continue").assertIsEnabled()
            compose.tapCardAction("Continue", fromDialog = true)
            compose.waitForCardText("Follow-up sent")
            assertEquals(1, approvals.get())
            val expected = listOf(authorizationId, authorizationId)
            assertEquals(expected, continuation.sends.map { it.actionId })
            val expectedList = listOf(authorizationId, authorizationId)
            assertEquals(expectedList, continuation.sends.map { it.sortEventId })
            assertTrue(
                continuation.sends.all {
                    it.threadId == authThreadId && it.prompt == "Continue the task"
                },
            )
            assertAbsent("Allow Cloud Browser", "Continue")
        }
    }

    @Test
    fun historyReceiptReconcilesBrowserCardWithoutCompositionLocalReceipts(): Unit =
        withAuthCard(
            respond = { request ->
                if (request.path == authPath) browserRequest(authThreadId, approved = true)
                else null
            },
        ) { continuation ->
            compose.waitForCardText("Cloud Browser access allowed")
            compose.openAuthorization()
            compose.waitForCardText("Continue")
            compose.runOnIdle {
                continuation.setReceipt(authThreadId, authorizationId, FollowupDelivery.Sent)
            }
            compose.waitForCardText("Follow-up sent")
            assertAbsent("Continue")
        }

    private fun authTarget(token: String = browserToken, prompt: String? = "Continue the task") =
        BrowserAuthorizationTarget(token, authThreadId, prompt)

    private fun withAuthCard(
        targets: List<BrowserAuthorizationTarget> = listOf(authTarget()),
        continuation: FakeBrowserContinuation = FakeBrowserContinuation(),
        invalidations: Flow<ChatChanges> = emptyFlow(),
        respond: (RecordedRequest) -> MockResponse?,
        block: (FakeBrowserContinuation) -> Unit,
    ): Unit =
        BrowserHttpFixture(respond).useForCard { fixture ->
            val model =
                BrowserAuthorizationModel(fixture.authorizations, continuation, {}, {}, scope)
            scope.launch { invalidations.collect(model::onChatChanges) }
            compose.setContent {
                OkouTheme(dark = false) {
                    Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                        for (request in targets) {
                            BrowserAuthorizationCard(request, model, Modifier.conversationFrame())
                        }
                    }
                }
            }
            block(continuation)
        }

    private fun browserRequest(chatId: String, approved: Boolean): MockResponse {
        val completion = if (approved) "\"2026-12-08T00:00:00Z\"" else "null"
        return """{"id":"$authorizationId","chatThreadId":"$chatId","expiresAt":"2026-12-08T01:00:00Z","completedAt":$completion,"cloudBrowserEnabled":$approved}"""
            .toJsonResponse()
    }

    private fun openDetails(readyText: String) {
        openCard()
        waitMatcher(
            hasText(readyText) and hasAnyAncestor(hasTestTag("conversation_approval_sheet")),
        )
    }

    private fun openCard() {
        // A card that is still loading has no action, which also counts as enabled.
        waitMatcher(hasTestTag(cardTag) and hasClickAction() and isEnabled())
        compose.onNodeWithTag(cardTag).performClick()
    }

    /** Leaves the form as a swipe or Back does: the request stays open. */
    private fun closeSheet() {
        compose.runOnUiThread {
            (checkNotNull(ShadowDialog.getLatestDialog()) as ComponentDialog)
                .onBackPressedDispatcher
                .onBackPressed()
        }
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag(sheetTag)).fetchSemanticsNodes().isEmpty()
        }
    }

    private fun ComposeTestRule.openAuthorization() {
        val card = hasTestTag("conversation_browser_authorization") and hasClickAction()
        waitUntilAtLeastOneExists(card and isEnabled(), 10_000)
        onNode(card).performClick()
    }
}
