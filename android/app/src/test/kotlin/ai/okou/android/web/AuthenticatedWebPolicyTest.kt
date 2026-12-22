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
        listOf(
                encodedKey("pk", "live", "clerk.okou.ai$") to "clerk.okou.ai",
                encodedKey("pk", "test", "informed-calf-6.clerk.accounts.dev$") to
                    "informed-calf-6.clerk.accounts.dev",
            )
            .forEach { (key, host) -> assertEquals(host, extractClerkFrontendApiHost(key)) }
        listOf(
                "",
                encodedKey("sk", "live", "clerk.okou.ai$"),
                "pk_" + "live_!!!",
                // Missing trailing '$' and path injection inside decoded payload.
                encodedKey("pk", "live", "clerk.okou.ai"),
                encodedKey("pk", "live", "clerk.okou.ai/evil$"),
            )
            .forEach { assertNull(extractClerkFrontendApiHost(it)) }
    }

    @Test
    fun parseWebViewMajorVersionChecksMinimumChromiumFloor() {
        listOf("138.0.7204.63" to 138, "142.1" to 142, null to null, "" to null, "abc.1" to null)
            .forEach { (raw, expected) -> assertEquals(expected, parseWebViewMajorVersion(raw)) }
        listOf("137.0.7151.115" to false, "138.0.7204.63" to true, "140.0.0.0" to true).forEach {
            (version, supported) ->
            assertEquals(supported, isAuthenticatedWebViewVersionSupported(version))
        }
    }

    @Test
    fun canOpenInAppAuthWebChecksVersionBeforeLoadingMultiProfileFeature() {
        var multiProfileChecks = 0
        fun check(version: String?, multiProfile: Boolean) =
            canOpenInAppAuthWeb(
                resolveVersionName = { version },
                checkMultiProfileSupported = {
                    multiProfileChecks++
                    multiProfile
                },
            )
        assertFalse(check("137.0.7151.115", true))
        assertFalse(check(null, true))
        assertEquals(0, multiProfileChecks)
        assertFalse(check("138.0.7204.63", false))
        assertTrue(check("138.0.7204.63", true))
        assertEquals(2, multiProfileChecks)
    }

    @Test
    fun decideMainFrameNavigationFailsClosedOnTransferFailuresAndAuthForms() {
        listOf(
                "https://app.okou.ai/browsers/t-1?__clerk_status=session_transfer_failed&__clerk_error_code=other_user_signed_in",
                "https://app.okou.ai/sign-in?__clerk_status=session_transfer_failed&__clerk_error_code=expired",
                "https://clerk.okou.ai/v1/client?__clerk_status=session_transfer_failed",
                "https://app.okou.ai/sign-in",
                "https://app.okou.ai/sign-in/tasks/choose-organization",
                "https://app.okou.ai/sign-up/continue",
            )
            .forEach { url ->
                assertEquals(
                    AuthenticatedWebNavigationDecision.FailClosed,
                    policy.decideMainFrameNavigation(url),
                )
            }
    }

    @Test
    fun decideMainFrameNavigationAllowsOnlyWebOriginDestinationsAndClerkFrontendApi() {
        listOf(
                "https://app.okou.ai/browsers/thread-1" to
                    AuthenticatedWebNavigationDecision.AllowInWebView,
                "https://clerk.okou.ai/v1/client/sessions/sess_1/transfer?token=abc" to
                    AuthenticatedWebNavigationDecision.AllowInWebView,
                "https://checkout.stripe.com/c/pay?__clerk_handshake=hs-1" to
                    AuthenticatedWebNavigationDecision.OpenExternal(
                        "https://checkout.stripe.com/c/pay".toHttpUrl(),
                    ),
                "http://clerk.okou.ai/v1/client" to
                    AuthenticatedWebNavigationDecision.OpenExternal(
                        "http://clerk.okou.ai/v1/client".toHttpUrl(),
                    ),
                "mailto:support@okou.ai" to
                    AuthenticatedWebNavigationDecision.OpenMailto("mailto:support@okou.ai"),
                "javascript:alert(1)" to AuthenticatedWebNavigationDecision.BlockUnsafe,
                "javascript:user@example.com" to AuthenticatedWebNavigationDecision.BlockUnsafe,
                "tel:user@example.com" to AuthenticatedWebNavigationDecision.BlockUnsafe,
                "file:///data/local/tmp/x" to AuthenticatedWebNavigationDecision.BlockUnsafe,
                "https://user:pass@app.okou.ai/browsers/thread-1" to
                    AuthenticatedWebNavigationDecision.BlockUnsafe,
            )
            .forEach { (url, expected) ->
                assertEquals(expected, policy.decideMainFrameNavigation(url))
            }
    }

    @Test
    fun decidePopupNavigationBlocksClerkHostsUnsafeSchemesAndStripsClerkParams() {
        listOf(
                "https://docs.example.com/guide?tab=1&__clerk_handshake=secret" to
                    AuthenticatedWebPopupDecision.OpenExternal(
                        "https://docs.example.com/guide?tab=1".toHttpUrl(),
                    ),
                "https://clerk.okou.ai/v1/client/sessions/s1/transfer" to
                    AuthenticatedWebPopupDecision.Block,
                "mailto:support@okou.ai" to
                    AuthenticatedWebPopupDecision.OpenMailto("mailto:support@okou.ai"),
                "javascript:user@example.com" to AuthenticatedWebPopupDecision.Block,
                "https://user:pass@docs.example.com/guide" to AuthenticatedWebPopupDecision.Block,
            )
            .forEach { (url, expected) ->
                assertEquals(expected, policy.decidePopupNavigation(url))
            }
    }

    @Test
    fun isAllowedDestinationRejectsAuthGatesTransferFailuresAndMismatchedOrigins() {
        assertTrue(policy.isAllowedDestination("https://app.okou.ai/browsers/thread-1".toHttpUrl()))
        listOf(
                "https://app.okou.ai/sign-in",
                "https://app.okou.ai/sign-up",
                "https://app.okou.ai/browsers/thread-1?__clerk_status=session_transfer_failed",
                "https://clerk.okou.ai/v1/transfer",
                "https://pr-123-app.vm6.ai/browsers/thread-1",
            )
            .forEach { assertFalse(policy.isAllowedDestination(it.toHttpUrl())) }
    }

    @Test
    fun isSafeDisplayTitleFiltersUrlsBlankAndClerkHosts() {
        listOf("Cloud Browser", "Research browser").forEach {
            assertTrue(policy.isSafeDisplayTitle(it))
        }
        listOf(
                null,
                "   ",
                "about:blank",
                "https://app.okou.ai/browsers/thread-1",
                "Sign in · clerk.okou.ai",
            )
            .forEach { assertFalse(policy.isSafeDisplayTitle(it)) }
    }

    @Test
    fun stripClerkQueryParamsRemovesOnlyClerkHandshakeParameters() {
        val clean = "https://app.okou.ai/browsers/thread-1?tab=live".toHttpUrl()
        assertEquals(
            clean,
            policy.stripClerkQueryParams(
                "https://app.okou.ai/browsers/thread-1?tab=live&__clerk_handshake=abc&__clerk_db_jwt=xyz&__CLERK_TICKET=123"
                    .toHttpUrl(),
            ),
        )
        assertEquals(clean, policy.stripClerkQueryParams(clean))
    }
}
