package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.BuildConfig
import ai.okou.android.api.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.FollowupState.*
import ai.okou.android.settings.WorkspaceBillingSummary
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

private val thread = "10000000-0000-7000-8000-000000000001"
private val spend = "https://app.link.com/activity/approve/example?signature=a%2Bb_"
private val state = "a".repeat(43)
private val consent = "https://login.link.com/auth?scope=userinfo%3Aread&state=$state"
private val planUrl = "https://app.okou.ai/?settings=billing&billingView=plans"
private val planReq = ConversationHandoff.Plan(planUrl)

class ConversationHandoffRequestTest {
    @Test
    fun providerLinksStayOrdinaryAndPlanLinksKeepTheirDestination() {
        val context = ConversationActionContext(thread)
        fun request(url: String) =
            (classifyConversationActionUrl(url, context) as? HandoffAction)?.request

        assertNull(classifyConversationActionUrl(spend, context))
        assertNull(classifyConversationActionUrl(consent, context))
        val stripe = "https://hooks.stripe.com/3d_secure_2/hosted/example"
        assertNull(classifyConversationActionUrl(stripe, context))
        for (invalid in
            listOf(
                "https://hooks.stripe.com/3d_secure_2/hosted-elsewhere",
                "https://app.link.com:443/approve/example",
                "https://app.link.com.example/approve/example",
                "https://someone@app.link.com/approve/example",
                consent.replace("userinfo%3Aread", "profile"),
                consent.replace("&state=$state", "&signature=auth_"),
            )) assertNull(invalid, request(invalid))
        assertEquals(ConversationHandoff.Plan(planUrl), request(planUrl))
        val relativePaywall = "/?settings=billing&billingView=plans&presentationPaywallRun=$thread"
        val expectedValue =
            ConversationHandoff.Plan(
                "${BuildConfig.WEB_ORIGIN}$relativePaywall",
                presentationPaywall = true,
            )
        assertEquals(expectedValue, request(relativePaywall))
        val malformedPaywall = "/?settings=billing&billingView=plans&presentationPaywallRun=invalid"
        val expected = ConversationHandoff.Plan("${BuildConfig.WEB_ORIGIN}$malformedPaywall")
        assertEquals(expected, request(malformedPaywall))
    }

    @Test
    fun readHandoffAllowsLimitedFreeUpgradesOnlyForPresentationPaywalls() = runTest {
        val paywallReq =
            ConversationHandoff.Plan(
                "$planUrl&presentationPaywallRun=$thread",
                presentationPaywall = true,
            )
        val url = "https://api.okou.ai/".toHttpUrl()
        ApiClient(url, WorkspaceTokenProvider { "test-session" }, version = "0.1.0").use { api ->
            for ((tier, expectedStandard, expectedPaywall) in
                listOf(
                    Triple("limited-free-1", HandoffStatus.Unavailable, HandoffStatus.Open),
                    Triple("free", HandoffStatus.Open, HandoffStatus.Open),
                    Triple("pro", HandoffStatus.Open, HandoffStatus.Open),
                    Triple("team", HandoffStatus.Open, HandoffStatus.Open),
                )) {
                val summary =
                    WorkspaceBillingSummary(
                        credits = 500.0,
                        planKey = tier,
                        tier = tier,
                        restrictedBuiltInModels = tier == "limited-free-1",
                    )
                assertEquals(
                    "standard:$tier",
                    HandoffResult(
                        expectedStandard,
                        tier = tier,
                        planKey = tier,
                        restrictedModels = summary.restrictedBuiltInModels,
                    ),
                    api.readHandoff(planReq) { summary },
                )
                assertEquals(
                    "paywall:$tier",
                    HandoffResult(
                        expectedPaywall,
                        tier = tier,
                        planKey = tier,
                        restrictedModels = summary.restrictedBuiltInModels,
                    ),
                    api.readHandoff(paywallReq) { summary },
                )
            }
        }
    }
}
