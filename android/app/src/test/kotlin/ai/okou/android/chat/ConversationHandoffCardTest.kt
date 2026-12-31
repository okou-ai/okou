package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.httpStatusResponse
import android.content.Intent
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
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

    @Test
    fun presentationPaywallCardHidesRawUrlAndOpensPreservedDestinationAcrossPlans() {
        val paywallUrl =
            "https://app.okou.ai/?settings=billing&billingView=plans&presentationPaywallRun=11111111-1111-4111-8111-111111111111"
        val markdown = "Free workspaces can create up to 12 slides.\n\n($paywallUrl)"
        billingPlanTest(markdown) { emitTier ->
            compose.waitForCardText("Current plan: Free")
            assertDisplayed("Free workspaces can create up to 12 slides.")
            assertMissing(
                partialText("presentationPaywallRun"),
                partialText("("),
                compose.onApprovalText("Action unavailable"),
            )
            text("Compare plans on Web").assertIsEnabled()
            compose.tapDialogAction("Compare plans on Web")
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

    private fun billingPlanTest(
        markdown: String,
        block: ((String?) -> Unit) -> Unit,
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
                } ?: httpStatusResponse(403)
            }
            render(fixture, markdown, invalidations = changes)
            block { nextTier ->
                compose.runOnIdle {
                    tier.set(nextTier)
                    check(changes.tryEmit(ChatChanges(billing = true)))
                }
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
        invalidations: Flow<ChatChanges>,
    ) {
        compose.renderConversationCard(
            { ActionCardMarkdown(markdown, ConversationActionContext(threadId)) },
            invalidations,
            fontScale = 1f,
        ) { scope ->
            val apkFinancialCards =
                ApkFinancialCards(
                    conversationHandoffs =
                        ConversationHandoffModel(
                            fixture.service.conversationActions::handoff,
                            {},
                            scope = scope,
                        ),
                )
            ConversationActionCardStores(financialCards = apkFinancialCards)
        }
        compose.openApproval("conversation_handoff")
    }
}
