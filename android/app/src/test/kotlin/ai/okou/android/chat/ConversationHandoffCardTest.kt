package ai.okou.android.chat

import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.httpStatusResponse
import ai.okou.android.jsonResponse
import ai.okou.android.releaseLatches
import ai.okou.android.resolvePalette
import ai.okou.android.runWithManualClock
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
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
    private val consentUrl =
        "https://login.link.com/auth?scope=userinfo%3Aread&state=${"a".repeat(43)}"
    private val spendUrl = "https://app.link.com/activity/approve/example?signature=a%2Bb_%2f"

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstSpendReadShowsADelayedStaticSkeletonUntilApprovalArrives() {
        ChatListApiFixture().use { fixture ->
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

            compose.runWithManualClock {
                releaseLatches(approve) {
                    render(fixture, "[Review purchase]($spendUrl)", fontScale = 2f, dark = true)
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
                }
            }
            compose.waitForCardText("Approved. Waiting to continue.")
            skeleton.assertDoesNotExist()
        }
    }

    @Test
    fun hostedVerificationOpensTheOriginalSignedUrlInACustomTab() {
        ChatListApiFixture().use { fixture ->
            val url = "https://HOOKS.stripe.com/3d_secure_2/hosted/example?signature=a%2Bb_%2f"
            render(fixture, "[Verify purchase]($url)")
            compose.tapCardAction("Open Link")
            assertCustomTabLaunched(url)
        }
    }

    @Test
    fun walletConsentCanOpenInLinkAfterStatusRetriesAreExhausted() {
        ChatListApiFixture().use { fixture ->
            val reads = AtomicInteger()
            fixture.commandResponse = { request ->
                if (request.path == "/api/wallet/connect/status") {
                    reads.incrementAndGet()
                    httpStatusResponse(503, retryAfter = "0")
                } else null
            }
            render(fixture, "[Authorize Link Wallet]($consentUrl)")
            compose.waitForCardText("Couldn’t check authorization.")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose.assertStatusColor("Couldn’t check authorization.", colors.onSurfaceVariant)
            assertEquals(3, reads.get())
            compose.onNodeWithText("Continue").assertDoesNotExist()
            compose.tapCardAction("Open Link")
            assertCustomTabLaunched(consentUrl)
        }
    }

    @Test
    fun walletConsentShowsConfirmedProviderFailureInErrorColor() {
        ChatListApiFixture().use { fixture ->
            fixture.commandResponse = { request ->
                if (request.path == "/api/wallet/connect/status") {
                    jsonResponse("""{"status":"failed"}""")
                } else null
            }
            render(fixture, "[Authorize Link Wallet]($consentUrl)", dark = true)
            compose.waitForCardText("Authorization not completed")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = true)
            compose.assertStatusColor("Authorization not completed", colors.error)
        }
    }

    @Test
    fun walletConsentKeepsContinueAfterAFailedSendAndDoesNotAutoSendOnResume() {
        ChatListApiFixture().use { fixture ->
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
                compose.assertStatusColor("Authorized", colors.onSurfaceVariant)
                compose.onNodeWithText("Sending…").assertIsNotEnabled()
                compose.onNodeWithText("Checking request…").assertDoesNotExist()
                compose.onNodeWithTag("conversation_handoff_skeleton").assertDoesNotExist()
            }
            try {
                render(fixture, "[Authorize Link Wallet]($consentUrl)", composer)
                compose.waitForCardText("Authorized")
                compose.tapCardAction("Continue")
                compose.waitUntil(timeoutMillis = 10_000) {
                    compose.runOnIdle { composer.sent.isNotEmpty() }
                }
                assertSending()
            } finally {
                val _ = releaseSend.complete(Unit)
            }
            val failed = "Couldn’t send the follow-up."
            compose.waitForCardText(failed)
            compose.assertStatusColor(failed, colors.error)
            compose.onNodeWithText("Continue").assertIsEnabled()
            val beforeResume = reads.get()
            compose.reenterForeground()
            compose.waitUntil(timeoutMillis = 10_000) { reads.get() > beforeResume }
            compose.waitForCardText(failed)
            compose.onNodeWithText("Continue").assertIsEnabled()
            assertEquals(listOf(authorizationId), composer.sent)
        }
    }

    @Test
    fun spendApprovalCanOpenInLinkWhenTheChatHasNoStatus() {
        ChatListApiFixture().use { fixture ->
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
            releaseLatches(releaseRefresh) {
                render(fixture, "[Review purchase]($spendUrl)")
                compose.waitForCardText("Couldn’t check authorization.")
                compose.tapCardAction("Open Link")
                assertCustomTabLaunched(spendUrl)

                compose.reenterForeground()
                compose.waitForCardText("Checking request…")
                compose.onNodeWithText("Open Link").assertIsNotEnabled()
                compose.onNodeWithText("Couldn’t check authorization.").assertDoesNotExist()
                releaseRefresh.countDown()
                compose.waitForCardText("Approved. Waiting to continue.")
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
                        1 -> httpStatusResponse(400)
                        2 -> {
                            refreshStarted.countDown()
                            check(releaseRefresh.await(5, TimeUnit.SECONDS))
                            jsonResponse("""{"status":"pending"}""")
                        }
                        else -> jsonResponse("""{"status":"pending"}""")
                    }
                }
            }
            releaseLatches(releaseRefresh) {
                render(fixture, "[Authorize Link Wallet]($url)")
                compose.waitForCardText("Couldn’t check authorization.")
                compose.onNodeWithText("Open Link").assertIsDisplayed().assertIsEnabled()

                val scenario = compose.activityRule.scenario
                scenario.moveToState(Lifecycle.State.STARTED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                assertTrue(refreshStarted.await(5, TimeUnit.SECONDS))
                compose.waitForCardText("Checking request…")
                compose.onNodeWithText("Open Link").assertIsDisplayed().assertIsNotEnabled()
                compose.onNodeWithTag("conversation_handoff_skeleton").assertDoesNotExist()

                releaseRefresh.countDown()
                compose.waitForCardText("Waiting for authorization")
                compose.onNodeWithText("Authorize").assertIsDisplayed().assertIsEnabled()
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
                    } ?: httpStatusResponse(400)
                }
            }
            render(
                fixture,
                "[Upgrade](/?settings=billing&billingView=plans)",
                invalidations = changes,
            )
            compose.waitForCardText("Current plan: Free")
            compose.onNodeWithText("Action unavailable").assertIsDisplayed()
            compose.onNodeWithText("Compare plans").assertDoesNotExist()

            compose.runOnIdle {
                tier.set("pro")
                check(changes.tryEmit(ChatChanges(billing = true)))
            }
            compose.waitForCardText("Current plan: Pro")
            compose.onNodeWithText("Compare plans").assertIsEnabled()

            compose.runOnIdle {
                tier.set("team")
                check(changes.tryEmit(ChatChanges(resync = true)))
            }
            compose.waitForCardText("Current plan: Team")
            compose.onNodeWithText("Compare plans").assertIsEnabled()

            compose.runOnIdle {
                tier.set(null)
                check(changes.tryEmit(ChatChanges(billing = true)))
            }
            compose.waitForCardText("Couldn’t check the workspace plan.")
            compose.onNodeWithText("Current plan: Team").assertIsDisplayed()
        }
    }

    @Test
    fun presentationPaywallCardHidesRawUrlAndOpensPreservedDestinationAcrossPlans() {
        ChatListApiFixture().use { fixture ->
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val tier = AtomicReference<String?>("limited-free-1")
            val paywallUrl =
                "https://app.okou.ai/?settings=billing&billingView=plans&presentationPaywallRun=$authorizationId"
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
                    } ?: httpStatusResponse(403)
                }
            }
            render(
                fixture,
                "Free workspaces can create up to 12 slides.\n\n($paywallUrl)",
                invalidations = changes,
            )
            compose.waitForCardText("Current plan: Free")
            compose
                .onNodeWithText("Free workspaces can create up to 12 slides.")
                .assertIsDisplayed()
            compose.onNodeWithText("presentationPaywallRun", substring = true).assertDoesNotExist()
            compose.onNodeWithText("(", substring = true).assertDoesNotExist()
            compose.onNodeWithText("Action unavailable").assertDoesNotExist()
            compose.onNodeWithText("Compare plans").assertIsEnabled()
            compose.tapCardAction("Compare plans")
            assertCustomTabLaunched(paywallUrl)

            compose.runOnIdle {
                tier.set("pro")
                check(changes.tryEmit(ChatChanges(billing = true)))
            }
            compose.waitForCardText("Current plan: Pro")
            compose.onNodeWithText("Compare plans").assertIsEnabled()

            compose.runOnIdle {
                tier.set("free")
                check(changes.tryEmit(ChatChanges(billing = true)))
            }
            compose.waitForCardText("Current plan: Free")
            compose.onNodeWithText("Compare plans").assertIsEnabled()

            compose.runOnIdle {
                tier.set(null)
                check(changes.tryEmit(ChatChanges(billing = true)))
            }
            compose.waitForCardText("Action unavailable")
            compose.onNodeWithText("Compare plans").assertDoesNotExist()
        }
    }

    @Test
    fun malformedPresentationPaywallFollowsStandardPlanAvailabilityAcrossPlans() {
        ChatListApiFixture().use { fixture ->
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val tier = AtomicReference("limited-free-1")
            val malformedUrl =
                "https://app.okou.ai/?settings=billing&billingView=plans&presentationPaywallRun=not-a-uuid"
            fixture.commandResponse = { request ->
                if (request.path != "/api/billing/status") null
                else {
                    jsonResponse(
                        RecoveryApiFixture.billing.replace(
                            "\"tier\":\"free\"",
                            "\"tier\":\"${tier.get()}\"",
                        ),
                    )
                }
            }
            render(
                fixture,
                "Free workspaces can create up to 12 slides.\n\n$malformedUrl",
                invalidations = changes,
            )
            compose.waitForCardText("Current plan: Free")
            compose.onNodeWithText("presentationPaywallRun", substring = true).assertDoesNotExist()
            compose.onNodeWithText("Action unavailable").assertIsDisplayed()
            compose.onNodeWithText("Compare plans").assertDoesNotExist()

            compose.runOnIdle {
                tier.set("free")
                check(changes.tryEmit(ChatChanges(billing = true)))
            }
            compose.waitUntil(timeoutMillis = 10_000) {
                runCatching {
                        compose.onNodeWithText("Compare plans").assertIsEnabled()
                        true
                    }
                    .getOrDefault(false)
            }
            compose.onNodeWithText("Current plan: Free").assertIsDisplayed()
            compose.onNodeWithText("Action unavailable").assertDoesNotExist()

            compose.runOnIdle {
                tier.set("pro")
                check(changes.tryEmit(ChatChanges(billing = true)))
            }
            compose.waitForCardText("Current plan: Pro")
            compose.tapCardAction("Compare plans")
            assertCustomTabLaunched(malformedUrl)
        }
    }

    @Test
    fun historyReceiptReconcilesWalletConsentCardWithoutCompositionLocalReceipts() {
        ChatListApiFixture().use { fixture ->
            val history = MutableStateFlow(ConversationUiState())
            fixture.commandResponse = { request ->
                if (request.path == "/api/wallet/connect/status") {
                    jsonResponse("""{"status":"authorized","authorizationId":"$authorizationId"}""")
                } else null
            }
            render(
                fixture,
                "[Authorize Link Wallet]($consentUrl)",
                TestChatComposerService(),
                history = history,
            )
            compose.waitForCardText("Authorized")
            compose.onNodeWithText("Continue").assertIsEnabled()

            compose.runOnIdle {
                history.value = historyWithInput(threadId, authorizationId, FollowupDelivery.Sent)
            }
            compose.waitForCardText("Follow-up sent")
            compose.onNodeWithText("Continue").assertDoesNotExist()
        }
    }

    @Test
    fun failedRefreshPreservesReceivedAuthorizationStatusAndFollowupError() {
        ChatListApiFixture().use { fixture ->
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
                    httpStatusResponse(400)
                }
            }
            render(fixture, "[Authorize Link Wallet]($consentUrl)", composer)
            compose.waitForCardText("Authorized")
            compose.tapCardAction("Continue")
            val failed = "Couldn’t send the follow-up."
            compose.waitForCardText(failed)
            compose.onNodeWithText("Continue").assertIsEnabled()

            // Observe the refresh before waiting for the same error text to reappear.
            releaseLatches(releaseRefresh) {
                compose.reenterForeground()
                compose.waitForCardText("Checking request…")
                compose.onNodeWithText("Continue").assertIsNotEnabled()
            }
            compose.waitForCardText(failed)
            assertTrue(reads.get() >= 2)
            compose.onNodeWithText(failed).assertIsDisplayed()
            compose.onNodeWithText("Continue").assertIsEnabled()
            compose.onNodeWithText("Couldn’t check authorization.").assertDoesNotExist()
        }
    }

    private fun assertCustomTabLaunched(expectedUrl: String) {
        val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(expectedUrl, intent.dataString)
        assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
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
        compose.renderMarkdownActionCard(
            threadId = threadId,
            markdown = markdown,
            invalidations = invalidations,
            fontScale = fontScale,
            dark = dark,
        ) { scope ->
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
}
