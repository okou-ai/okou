package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.httpStatusResponse
import android.content.Intent
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.mockwebserver.MockResponse
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
internal class ConversationHandoffCardTest : ActivityComposeFixture() {
    private val animationScale = mutableFloatStateOf(1f)
    override val composeEffectContext = TestMotionDurationScale(animationScale)
    private val threadId = "10000000-0000-7000-8000-000000000001"
    private val authorizationId = "11111111-1111-4111-8111-111111111111"
    private val consentUrl =
        "https://login.link.com/auth?scope=userinfo%3Aread&state=${"a".repeat(43)}"
    private val consentRequest = ConversationHandoff.Consent(consentUrl, threadId, "a".repeat(43))

    @Test
    fun hostedVerificationOpensTheOriginalSignedUrlInACustomTab(): Unit =
        ChatListApiFixture().use { fixture ->
            val url = "https://HOOKS.stripe.com/3d_secure_2/hosted/example?signature=a%2Bb_%2f"
            render(fixture, request = ConversationHandoff.Hosted(url))
            compose.tapCardAction("Open in Link", fromDialog = true)
            assertCustomTabLaunched(url)
        }

    @Test
    fun walletConsentCanOpenInLinkAfterStatusRetriesAreExhausted() =
        withWalletConsent({ httpStatusResponse(503, retryAfter = "0") }) { fixture, reads ->
            render(fixture, request = consentRequest)
            compose.waitForCardText("Couldn’t check authorization.")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose.assertStatusColor("Couldn’t check authorization.", colors.onSurfaceVariant)
            assertEquals(3, reads.get())
            assertMissing("Continue")
            compose.tapCardAction("Open in Link", fromDialog = true)
            assertCustomTabLaunched(consentUrl)
        }

    @Test
    fun walletConsentShowsConfirmedProviderFailureInErrorColor() =
        withWalletConsent({ statusJson("failed") }) { fixture, _ ->
            render(fixture, request = consentRequest, dark = true)
            compose.waitForCardText("Authorization failed")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = true)
            compose.assertStatusColor("Authorization failed", colors.error)
        }

    @Test
    fun presentationPaywallCardHidesRawUrlAndOpensPreservedDestinationAcrossPlans() {
        val paywallUrl =
            "https://app.okou.ai/?settings=billing&billingView=plans&presentationPaywallRun=$authorizationId"
        val markdown = "Free workspaces can create up to 12 slides.\n\n($paywallUrl)"
        billingPlanTest(markdown, nullStatus = 403) { emitTier ->
            compose.waitForCardText("Current plan: Free")
            assertDisplayed("Free workspaces can create up to 12 slides.")
            assertMissing(
                partialText("presentationPaywallRun"),
                partialText("("),
                compose.onApprovalText("Action unavailable"),
            )
            text("Compare plans on Web").assertIsEnabled()
            compose.tapCardAction("Compare plans on Web", fromDialog = true)
            assertCustomTabLaunched(paywallUrl)
            emitTier("pro")
            compose.waitForCardText("Current plan: Pro")
            text("Compare plans on Web").assertIsEnabled()
            emitTier("free")
            compose.waitForCardText("Current plan: Free")
            text("Compare plans on Web").assertIsEnabled()
            emitTier(null)
            compose.waitForCardText("Action unavailable")
            assertMissing("Compare plans on Web")
        }
    }

    @Test
    fun historyReceiptReconcilesWalletConsentCardWithoutCompositionLocalReceipts() {
        val history = MutableStateFlow(ConversationUiState())
        withWalletConsent { fixture, _ ->
            render(fixture, request = consentRequest, history = history)
            compose.waitForCardText("Link Wallet connected")
            text("Continue").assertIsEnabled()
            onIdle { history.value = historyWithInput(threadId, authorizationId) }
            compose.waitForCardText("Follow-up sent")
            assertMissing("Continue")
        }
    }

    private fun statusJson(status: String) = """{"status":"$status"}""".toJsonResponse()

    private fun authorizedWalletResponse() =
        """{"status":"authorized","authorizationId":"$authorizationId"}""".toJsonResponse()

    private fun withWalletConsent(
        respond: (Int) -> MockResponse = { authorizedWalletResponse() },
        block: (ChatListApiFixture, AtomicInteger) -> Unit,
    ) = withHandoffFixture("/api/wallet/connect/status", respond, block)

    private fun withHandoffFixture(
        endpoint: String,
        respond: (Int) -> MockResponse,
        block: (ChatListApiFixture, AtomicInteger) -> Unit,
    ): Unit =
        ChatListApiFixture().use { fixture ->
            val reads = AtomicInteger()
            fixture.commandResponse = { request ->
                if (request.path == endpoint) respond(reads.incrementAndGet()) else null
            }
            block(fixture, reads)
        }

    private class TierEmitter(private val emit: (String?, ChatChanges) -> Unit) {
        operator fun invoke(tier: String?, change: ChatChanges = ChatChanges(billing = true)) =
            emit(tier, change)
    }

    private fun billingPlanTest(
        markdown: String,
        nullStatus: Int = 400,
        block: (TierEmitter) -> Unit,
    ): Unit =
        ChatListApiFixture().use { fixture ->
            val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
            val tier = AtomicReference<String?>("limited-free-1")
            fixture.interceptCommandPath("/api/billing/status") {
                tier.get()?.let { value ->
                    RecoveryApiFixture.billing
                        .replace(
                            "\"tier\":\"free\"",
                            "\"tier\":\"$value\"",
                        )
                        .toJsonResponse()
                } ?: httpStatusResponse(nullStatus)
            }
            render(fixture, markdown, invalidations = changes)
            val tierEmitter = TierEmitter { nextTier, change ->
                compose.runOnIdle {
                    tier.set(nextTier)
                    check(changes.tryEmit(change))
                }
            }
            block(tierEmitter)
        }

    private fun assertCustomTabLaunched(expectedUrl: String) {
        val intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(expectedUrl, intent.dataString)
        assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
    }

    private fun render(
        fixture: ChatListApiFixture,
        markdown: String = "",
        request: ConversationHandoff? = null,
        composer: ChatComposerService = TestChatComposerService(),
        fontScale: Float = 1f,
        invalidations: Flow<ChatChanges> = emptyFlow(),
        history: StateFlow<ConversationUiState>? = null,
        dark: Boolean = false,
        open: Boolean = true,
    ) {
        compose.renderConversationCard(
            {
                if (request != null) ConversationHandoffCard(request, androidx.compose.ui.Modifier)
                else ActionCardMarkdown(markdown, ConversationActionContext(threadId))
            },
            invalidations,
            fontScale,
            dark,
        ) { scope ->
            val apkFinancialCards =
                ApkFinancialCards(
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
            ConversationActionCardStores(financialCards = apkFinancialCards)
        }
        if (open) compose.openApproval("conversation_handoff")
    }
}
