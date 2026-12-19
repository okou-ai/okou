package ai.okou.android.chat

import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.jsonResponse
import ai.okou.android.resolvePalette
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class ConversationHandoffCardTest {
    private val animationScale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = animationScale.floatValue
        }
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))

    private val threadId = "10000000-0000-7000-8000-000000000001"
    private val authorizationId = "11111111-1111-4111-8111-111111111111"

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstSpendReadShowsADelayedStaticSkeletonUntilApprovalArrives() {
        ChatListApiFixture().use { fixture ->
            val url = "https://app.link.com/activity/approve/example?signature=a%2Bb_%2f"
            val approve = CountDownLatch(1)
            fixture.commandResponse = { request ->
                if (request.path == "/api/wallet/spend/status") {
                    check(approve.await(10, TimeUnit.SECONDS))
                    jsonResponse("""{"status":"approved"}""")
                } else null
            }
            val skeleton = compose.onNodeWithTag("conversation_handoff_skeleton")
            val fill = resolvePalette(OkouColorPalette.DEFAULT, dark = true).surfaceContainerHigh
            fun skeletonFill() =
                skeleton.captureToImage().toPixelMap().let { it[it.width / 2, it.height / 2] }

            compose.mainClock.autoAdvance = false
            try {
                render(fixture, "[Review purchase]($url)", fontScale = 2f, dark = true)
                compose.mainClock.advanceTimeBy(224)
                compose.onNodeWithText("Review purchase").assertIsDisplayed()
                compose.onNodeWithText("Checking request…").assertDoesNotExist()
                skeleton.assertDoesNotExist()

                compose.mainClock.advanceTimeBy(64)
                skeleton.assertContentDescriptionEquals("Checking request…").assertIsDisplayed()
                assertEquals(fill, skeletonFill())
                compose.mainClock.advanceTimeBy(800)
                assertEquals(fill, skeletonFill())

                compose.runOnIdle { animationScale.floatValue = 0f }
                compose.mainClock.advanceTimeBy(800)
                assertEquals(fill, skeletonFill())
            } finally {
                approve.countDown()
                compose.mainClock.autoAdvance = true
            }
            waitFor("Approved. Waiting to continue.")
            skeleton.assertDoesNotExist()
        }
    }

    @Test
    fun hostedVerificationOpensTheOriginalSignedUrlInACustomTab() {
        ChatListApiFixture().use { fixture ->
            val url = "https://HOOKS.stripe.com/3d_secure_2/hosted/example?signature=a%2Bb_%2f"
            render(fixture, "[Verify purchase]($url)")
            tap("Open Link")
            val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(url, intent.dataString)
            assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        }
    }

    @Test
    fun walletConsentCanOpenInLinkAfterStatusRetriesAreExhausted() {
        ChatListApiFixture().use { fixture ->
            val url = "https://login.link.com/auth?scope=userinfo%3Aread&state=${"a".repeat(43)}"
            val reads = AtomicInteger()
            fixture.commandResponse = { request ->
                if (request.path == "/api/wallet/connect/status") {
                    reads.incrementAndGet()
                    MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
                } else null
            }
            render(fixture, "[Authorize Link Wallet]($url)")
            waitFor("Couldn’t check authorization.")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            assertStatusColor("Couldn’t check authorization.", colors.onSurfaceVariant)
            assertEquals(3, reads.get())
            compose.onNodeWithText("Continue").assertDoesNotExist()
            tap("Open Link")
            val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(url, intent.dataString)
            assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        }
    }

    @Test
    fun walletConsentShowsConfirmedProviderFailureInErrorColor() {
        ChatListApiFixture().use { fixture ->
            val url = "https://login.link.com/auth?scope=userinfo%3Aread&state=${"a".repeat(43)}"
            fixture.commandResponse = { request ->
                if (request.path == "/api/wallet/connect/status") {
                    jsonResponse("""{"status":"failed"}""")
                } else null
            }
            render(fixture, "[Authorize Link Wallet]($url)", dark = true)
            waitFor("Authorization not completed")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = true)
            assertStatusColor("Authorization not completed", colors.error)
        }
    }

    @Test
    fun walletConsentKeepsContinueAfterAFailedSendAndDoesNotAutoSendOnResume() {
        ChatListApiFixture().use { fixture ->
            val url = "https://login.link.com/auth?scope=userinfo%3Aread&state=${"a".repeat(43)}"
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            val releaseSend = CompletableDeferred<Unit>()
            val reads = AtomicInteger()
            val composer =
                object : ChatComposerService by TestChatComposerService() {
                    val sent = mutableListOf<String?>()

                    override suspend fun sendInput(request: SendRequestVariant1): Nothing {
                        sent += request.clientEventId
                        releaseSend.await()
                        throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
                    }
                }
            fixture.commandResponse = { request ->
                if (request.path == "/api/wallet/connect/status") {
                    reads.incrementAndGet()
                    jsonResponse("""{"status":"authorized","authorizationId":"$authorizationId"}""")
                } else null
            }
            fun assertSending() {
                assertStatusColor("Authorized", colors.onSurfaceVariant)
                compose.onNodeWithText("Sending…").assertIsNotEnabled()
                compose.onNodeWithText("Checking request…").assertDoesNotExist()
                compose.onNodeWithTag("conversation_handoff_skeleton").assertDoesNotExist()
            }
            try {
                render(fixture, "[Authorize Link Wallet]($url)", composer)
                waitFor("Authorized")
                tap("Continue")
                compose.waitUntil(timeoutMillis = 10_000) {
                    compose.runOnIdle { composer.sent.isNotEmpty() }
                }
                assertSending()
            } finally {
                releaseSend.complete(Unit)
            }
            val failed = "Couldn’t send the follow-up."
            waitFor(failed)
            assertStatusColor(failed, colors.error)
            compose.onNodeWithText("Continue").assertIsEnabled()
            val beforeResume = reads.get()
            val scenario = compose.activityRule.scenario
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(timeoutMillis = 10_000) { reads.get() > beforeResume }
            waitFor(failed)
            compose.onNodeWithText("Continue").assertIsEnabled()
            assertEquals(listOf(authorizationId), composer.sent)
        }
    }

    @Test
    fun spendApprovalCanOpenInLinkWhenTheChatHasNoStatus() {
        ChatListApiFixture().use { fixture ->
            val url = "https://app.link.com/activity/approve/example?signature=a%2Bb_%2f"
            val reads = AtomicInteger()
            val releaseRefresh = CountDownLatch(1)
            fixture.commandResponse = { request ->
                if (request.path != "/api/wallet/spend/status") null
                else if (reads.incrementAndGet() == 1) jsonResponse("""{"status":"unavailable"}""")
                else {
                    check(releaseRefresh.await(5, TimeUnit.SECONDS))
                    jsonResponse("""{"status":"approved"}""")
                }
            }
            try {
                render(fixture, "[Review purchase]($url)")
                waitFor("Couldn’t check authorization.")
                tap("Open Link")
                val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
                assertEquals(Intent.ACTION_VIEW, intent.action)
                assertEquals(url, intent.dataString)
                assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))

                val scenario = compose.activityRule.scenario
                scenario.moveToState(Lifecycle.State.STARTED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                waitFor("Checking request…")
                compose.onNodeWithText("Open Link").assertIsNotEnabled()
                compose.onNodeWithText("Couldn’t check authorization.").assertDoesNotExist()
                releaseRefresh.countDown()
                waitFor("Approved. Waiting to continue.")
            } finally {
                releaseRefresh.countDown()
            }
        }
    }

    @Test
    fun uncachedWalletReadErrorKeepsOpenLinkDisabledWithCheckingCopyWhileRefreshing() {
        ChatListApiFixture().use { fixture ->
            val url = "https://login.link.com/auth?scope=userinfo%3Aread&state=${"a".repeat(43)}"
            val reads = AtomicInteger()
            val refreshStarted = CountDownLatch(1)
            val releaseRefresh = CountDownLatch(1)
            fixture.commandResponse = { request ->
                if (request.path != "/api/wallet/connect/status") null
                else {
                    when (reads.incrementAndGet()) {
                        1 -> MockResponse().setResponseCode(400)
                        2 -> {
                            refreshStarted.countDown()
                            check(releaseRefresh.await(5, TimeUnit.SECONDS))
                            jsonResponse("""{"status":"pending"}""")
                        }
                        else -> jsonResponse("""{"status":"pending"}""")
                    }
                }
            }
            try {
                render(fixture, "[Authorize Link Wallet]($url)")
                waitFor("Couldn’t check authorization.")
                compose.onNodeWithText("Open Link").assertIsDisplayed().assertIsEnabled()

                val scenario = compose.activityRule.scenario
                scenario.moveToState(Lifecycle.State.STARTED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                assertTrue(refreshStarted.await(5, TimeUnit.SECONDS))
                waitFor("Checking request…")
                compose.onNodeWithText("Open Link").assertIsDisplayed().assertIsNotEnabled()
                compose.onNodeWithTag("conversation_handoff_skeleton").assertDoesNotExist()

                releaseRefresh.countDown()
                waitFor("Waiting for authorization")
                compose.onNodeWithText("Authorize").assertIsDisplayed().assertIsEnabled()
            } finally {
                releaseRefresh.countDown()
            }
        }
    }

    @Test
    fun visiblePlanShowsDisplayNamesAndRefreshesOnBillingChangeAndResync() {
        ChatListApiFixture().use { fixture ->
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val tier = AtomicReference<String?>("limited-free-1")
            fixture.commandResponse = { request ->
                if (request.path != "/api/billing/status") null
                else {
                    tier.get()?.let { value ->
                        jsonResponse(
                            RecoveryApiFixture.billing.replace(
                                "\"tier\":\"free\"",
                                "\"tier\":\"$value\"",
                            ),
                        )
                    } ?: MockResponse().setResponseCode(400)
                }
            }
            render(
                fixture,
                "[Upgrade](/?settings=billing&billingView=plans)",
                invalidations = changes,
            )
            waitFor("Current plan: Free")
            compose.onNodeWithText("Action unavailable").assertIsDisplayed()
            compose.onNodeWithText("Compare plans").assertDoesNotExist()

            compose.runOnIdle {
                tier.set("pro")
                check(changes.tryEmit(ChatChanges(billing = true)))
            }
            waitFor("Current plan: Pro")
            compose.onNodeWithText("Compare plans").assertIsEnabled()

            compose.runOnIdle {
                tier.set("team")
                check(changes.tryEmit(ChatChanges(resync = true)))
            }
            waitFor("Current plan: Team")
            compose.onNodeWithText("Compare plans").assertIsEnabled()

            compose.runOnIdle {
                tier.set(null)
                check(changes.tryEmit(ChatChanges(billing = true)))
            }
            waitFor("Couldn’t check the workspace plan.")
            compose.onNodeWithText("Current plan: Team").assertIsDisplayed()
        }
    }

    @Test
    fun historyReceiptReconcilesWalletConsentCardWithoutCompositionLocalReceipts() {
        ChatListApiFixture().use { fixture ->
            val url = "https://login.link.com/auth?scope=userinfo%3Aread&state=${"a".repeat(43)}"
            val history = MutableStateFlow(ConversationUiState())
            fixture.commandResponse = { request ->
                if (request.path == "/api/wallet/connect/status") {
                    jsonResponse("""{"status":"authorized","authorizationId":"$authorizationId"}""")
                } else null
            }
            render(
                fixture,
                "[Authorize Link Wallet]($url)",
                TestChatComposerService(),
                history = history,
            )
            waitFor("Authorized")
            compose.onNodeWithText("Continue").assertIsEnabled()

            compose.runOnIdle {
                history.value = historyWithInput(threadId, authorizationId, FollowupDelivery.Sent)
            }
            waitFor("Follow-up sent")
            compose.onNodeWithText("Continue").assertDoesNotExist()
        }
    }

    @Test
    fun failedRefreshPreservesReceivedAuthorizationStatusAndFollowupError() {
        ChatListApiFixture().use { fixture ->
            val url = "https://login.link.com/auth?scope=userinfo%3Aread&state=${"a".repeat(43)}"
            val reads = AtomicInteger()
            val releaseRefresh = CountDownLatch(1)
            val composer =
                object : ChatComposerService by TestChatComposerService() {
                    override suspend fun sendInput(request: SendRequestVariant1): Nothing =
                        throw ApiFailure.Http(503, null, null, retryAfterSeconds = 0)
                }
            fixture.commandResponse = { request ->
                if (request.path != "/api/wallet/connect/status") null
                else if (reads.incrementAndGet() == 1) {
                    jsonResponse("""{"status":"authorized","authorizationId":"$authorizationId"}""")
                } else {
                    check(releaseRefresh.await(5, TimeUnit.SECONDS))
                    MockResponse().setResponseCode(400)
                }
            }
            render(fixture, "[Authorize Link Wallet]($url)", composer)
            waitFor("Authorized")
            tap("Continue")
            val failed = "Couldn’t send the follow-up."
            waitFor(failed)
            compose.onNodeWithText("Continue").assertIsEnabled()

            // Observe the refresh before waiting for the same error text to reappear.
            try {
                val scenario = compose.activityRule.scenario
                scenario.moveToState(Lifecycle.State.STARTED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                waitFor("Checking request…")
                compose.onNodeWithText("Continue").assertIsNotEnabled()
            } finally {
                releaseRefresh.countDown()
            }
            waitFor(failed)
            assertTrue(reads.get() >= 2)
            compose.onNodeWithText(failed).assertIsDisplayed()
            compose.onNodeWithText("Continue").assertIsEnabled()
            compose.onNodeWithText("Couldn’t check authorization.").assertDoesNotExist()
        }
    }

    private fun assertStatusColor(text: String, expected: Color) {
        compose.onNodeWithText(text, useUnmergedTree = true).assertTextColor(expected)
    }

    private fun render(
        fixture: ChatListApiFixture,
        markdown: String,
        composer: ChatComposerService = TestChatComposerService(),
        fontScale: Float = 1f,
        invalidations: Flow<ChatChanges> = emptyFlow(),
        history: StateFlow<ConversationUiState>? = null,
        dark: Boolean = false,
    ) {
        compose.setContent {
            val cards = viewModel {
                ConversationActionCards.forTesting(invalidations) { scope ->
                    ConversationActionCardStores(
                        conversationHandoffs =
                            ConversationHandoffModel(
                                fixture.service.conversationActions::handoff,
                                composer,
                                {},
                                {},
                                scope = scope,
                                history = history,
                            ),
                    )
                }
            }
            CompositionLocalProvider(
                LocalConversationActionCards provides cards,
                LocalDensity provides Density(1f, fontScale),
            ) {
                OkouTheme(dark = dark) {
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
    }

    private fun waitFor(value: String) = compose.waitUntilAtLeastOneExists(hasText(value), 10_000)

    private fun tap(value: String) {
        val button = hasText(value) and hasClickAction() and !hasAnyAncestor(isDialog())
        compose.waitUntilAtLeastOneExists(button, 10_000)
        compose.onNode(button).performClick()
    }
}
