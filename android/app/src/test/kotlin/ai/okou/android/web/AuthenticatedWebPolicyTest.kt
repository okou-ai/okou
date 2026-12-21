package ai.okou.android.web

import java.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthenticatedWebPolicyTest {
    private val policy =
        AuthenticatedWebPolicy(
            webOrigin = "https://app.okou.ai".toHttpUrl(),
            clerkFrontendApiHost = "clerk.okou.ai",
        )

    private fun encodedKey(kind: String, env: String, payload: String): String =
        "${kind}_${env}_" +
            Base64.getEncoder().withoutPadding().encodeToString(payload.toByteArray(Charsets.UTF_8))

    @Test
    fun extractClerkFrontendApiHostDecodesLiveAndTestKeysAndRejectsMalformedValues() {
        assertEquals(
            "clerk.okou.ai",
            extractClerkFrontendApiHost(encodedKey("pk", "live", "clerk.okou.ai$")),
        )
        assertEquals(
            "informed-calf-6.clerk.accounts.dev",
            extractClerkFrontendApiHost(
                encodedKey("pk", "test", "informed-calf-6.clerk.accounts.dev$"),
            ),
        )
        assertNull(extractClerkFrontendApiHost(""))
        assertNull(extractClerkFrontendApiHost(encodedKey("sk", "live", "clerk.okou.ai$")))
        assertNull(extractClerkFrontendApiHost("pk_" + "live_!!!"))
        // Missing trailing '$'
        assertNull(extractClerkFrontendApiHost(encodedKey("pk", "live", "clerk.okou.ai")))
        // Path injection inside decoded payload
        assertNull(extractClerkFrontendApiHost(encodedKey("pk", "live", "clerk.okou.ai/evil$")))
    }

    @Test
    fun parseWebViewMajorVersionChecksMinimumChromiumFloor() {
        assertEquals(138, parseWebViewMajorVersion("138.0.7204.63"))
        assertEquals(142, parseWebViewMajorVersion("142.1"))
        assertNull(parseWebViewMajorVersion(null))
        assertNull(parseWebViewMajorVersion(""))
        assertNull(parseWebViewMajorVersion("abc.1"))
        assertFalse(isAuthenticatedWebViewVersionSupported("137.0.7151.115"))
        assertTrue(isAuthenticatedWebViewVersionSupported("138.0.7204.63"))
        assertTrue(isAuthenticatedWebViewVersionSupported("140.0.0.0"))
    }

    @Test
    fun canOpenInAppAuthWebChecksVersionBeforeLoadingMultiProfileFeature() {
        var multiProfileChecks = 0
        assertFalse(
            canOpenInAppAuthWeb(
                resolveVersionName = { "137.0.7151.115" },
                checkMultiProfileSupported = {
                    multiProfileChecks++
                    true
                },
            ),
        )
        assertFalse(
            canOpenInAppAuthWeb(
                resolveVersionName = { null },
                checkMultiProfileSupported = {
                    multiProfileChecks++
                    true
                },
            ),
        )
        assertEquals(0, multiProfileChecks)
        assertFalse(
            canOpenInAppAuthWeb(
                resolveVersionName = { "138.0.7204.63" },
                checkMultiProfileSupported = {
                    multiProfileChecks++
                    false
                },
            ),
        )
        assertTrue(
            canOpenInAppAuthWeb(
                resolveVersionName = { "138.0.7204.63" },
                checkMultiProfileSupported = {
                    multiProfileChecks++
                    true
                },
            ),
        )
        assertEquals(2, multiProfileChecks)
    }

    @Test
    fun decideMainFrameNavigationFailsClosedOnTransferFailuresAndAuthForms() {
        assertEquals(
            AuthenticatedWebNavigationDecision.FailClosed,
            policy.decideMainFrameNavigation(
                "https://app.okou.ai/browsers/t-1?__clerk_status=session_transfer_failed&__clerk_error_code=other_user_signed_in",
            ),
        )
        assertEquals(
            AuthenticatedWebNavigationDecision.FailClosed,
            policy.decideMainFrameNavigation(
                "https://app.okou.ai/sign-in?__clerk_status=session_transfer_failed&__clerk_error_code=expired",
            ),
        )
        assertEquals(
            AuthenticatedWebNavigationDecision.FailClosed,
            policy.decideMainFrameNavigation(
                "https://clerk.okou.ai/v1/client?__clerk_status=session_transfer_failed",
            ),
        )
        assertEquals(
            AuthenticatedWebNavigationDecision.FailClosed,
            policy.decideMainFrameNavigation("https://app.okou.ai/sign-in"),
        )
        assertEquals(
            AuthenticatedWebNavigationDecision.FailClosed,
            policy.decideMainFrameNavigation(
                "https://app.okou.ai/sign-in/tasks/choose-organization",
            ),
        )
        assertEquals(
            AuthenticatedWebNavigationDecision.FailClosed,
            policy.decideMainFrameNavigation("https://app.okou.ai/sign-up/continue"),
        )
    }

    @Test
    fun decideMainFrameNavigationAllowsOnlyWebOriginDestinationsAndClerkFrontendApi() {
        assertEquals(
            AuthenticatedWebNavigationDecision.AllowInWebView,
            policy.decideMainFrameNavigation("https://app.okou.ai/browsers/thread-1"),
        )
        assertEquals(
            AuthenticatedWebNavigationDecision.AllowInWebView,
            policy.decideMainFrameNavigation(
                "https://clerk.okou.ai/v1/client/sessions/sess_1/transfer?token=abc",
            ),
        )
        assertEquals(
            AuthenticatedWebNavigationDecision.OpenExternal(
                "https://checkout.stripe.com/c/pay".toHttpUrl(),
            ),
            policy.decideMainFrameNavigation(
                "https://checkout.stripe.com/c/pay?__clerk_handshake=hs-1",
            ),
        )
        assertEquals(
            AuthenticatedWebNavigationDecision.OpenExternal(
                "http://clerk.okou.ai/v1/client".toHttpUrl(),
            ),
            policy.decideMainFrameNavigation("http://clerk.okou.ai/v1/client"),
        )
        assertEquals(
            AuthenticatedWebNavigationDecision.OpenMailto("mailto:support@okou.ai"),
            policy.decideMainFrameNavigation("mailto:support@okou.ai"),
        )
        assertEquals(
            AuthenticatedWebNavigationDecision.BlockUnsafe,
            policy.decideMainFrameNavigation("javascript:alert(1)"),
        )
        assertEquals(
            AuthenticatedWebNavigationDecision.BlockUnsafe,
            policy.decideMainFrameNavigation("javascript:user@example.com"),
        )
        assertEquals(
            AuthenticatedWebNavigationDecision.BlockUnsafe,
            policy.decideMainFrameNavigation("tel:user@example.com"),
        )
        assertEquals(
            AuthenticatedWebNavigationDecision.BlockUnsafe,
            policy.decideMainFrameNavigation("file:///data/local/tmp/x"),
        )
        assertEquals(
            AuthenticatedWebNavigationDecision.BlockUnsafe,
            policy.decideMainFrameNavigation("https://user:pass@app.okou.ai/browsers/thread-1"),
        )
    }

    @Test
    fun decidePopupNavigationBlocksClerkHostsUnsafeSchemesAndStripsClerkParams() {
        assertEquals(
            AuthenticatedWebPopupDecision.OpenExternal(
                "https://docs.example.com/guide?tab=1".toHttpUrl(),
            ),
            policy.decidePopupNavigation(
                "https://docs.example.com/guide?tab=1&__clerk_handshake=secret",
            ),
        )
        assertEquals(
            AuthenticatedWebPopupDecision.Block,
            policy.decidePopupNavigation("https://clerk.okou.ai/v1/client/sessions/s1/transfer"),
        )
        assertEquals(
            AuthenticatedWebPopupDecision.OpenMailto("mailto:support@okou.ai"),
            policy.decidePopupNavigation("mailto:support@okou.ai"),
        )
        assertEquals(
            AuthenticatedWebPopupDecision.Block,
            policy.decidePopupNavigation("javascript:user@example.com"),
        )
        assertEquals(
            AuthenticatedWebPopupDecision.Block,
            policy.decidePopupNavigation("https://user:pass@docs.example.com/guide"),
        )
    }

    @Test
    fun isAllowedDestinationRejectsAuthGatesTransferFailuresAndMismatchedOrigins() {
        assertTrue(policy.isAllowedDestination("https://app.okou.ai/browsers/thread-1".toHttpUrl()))
        assertFalse(policy.isAllowedDestination("https://app.okou.ai/sign-in".toHttpUrl()))
        assertFalse(policy.isAllowedDestination("https://app.okou.ai/sign-up".toHttpUrl()))
        assertFalse(
            policy.isAllowedDestination(
                "https://app.okou.ai/browsers/thread-1?__clerk_status=session_transfer_failed"
                    .toHttpUrl(),
            ),
        )
        assertFalse(policy.isAllowedDestination("https://clerk.okou.ai/v1/transfer".toHttpUrl()))
        assertFalse(
            policy.isAllowedDestination("https://pr-123-app.vm6.ai/browsers/thread-1".toHttpUrl()),
        )
    }

    @Test
    fun isSafeDisplayTitleFiltersUrlsBlankAndClerkHosts() {
        assertTrue(policy.isSafeDisplayTitle("Cloud Browser"))
        assertTrue(policy.isSafeDisplayTitle("Research browser"))
        assertFalse(policy.isSafeDisplayTitle(null))
        assertFalse(policy.isSafeDisplayTitle("   "))
        assertFalse(policy.isSafeDisplayTitle("about:blank"))
        assertFalse(policy.isSafeDisplayTitle("https://app.okou.ai/browsers/thread-1"))
        assertFalse(policy.isSafeDisplayTitle("Sign in · clerk.okou.ai"))
    }

    @Test
    fun stripClerkQueryParamsRemovesOnlyClerkHandshakeParameters() {
        assertEquals(
            "https://app.okou.ai/browsers/thread-1?tab=live".toHttpUrl(),
            policy.stripClerkQueryParams(
                "https://app.okou.ai/browsers/thread-1?tab=live&__clerk_handshake=abc&__clerk_db_jwt=xyz&__CLERK_TICKET=123"
                    .toHttpUrl(),
            ),
        )
        val clean = "https://app.okou.ai/browsers/thread-1?tab=live".toHttpUrl()
        assertEquals(clean, policy.stripClerkQueryParams(clean))
    }
}
