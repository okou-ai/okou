package ai.okou.android.settings

import ai.okou.android.chat.TrustedPlatformUrls
import ai.okou.android.chat.withFormQuerySpaces
import org.junit.Assert.*
import org.junit.Test

class CodexResetLinkTest {
    private val account = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val key = "bbbbbbbb-bbbb-4bbb-abbb-bbbbbbbbbbbb"
    private val path = "/subscriptions/$account/reset"
    private val reset = "$path?idempotencyKey=$key"

    private fun classify(value: String) =
        classifyCodexResetLink(
            checkNotNull(TrustedPlatformUrls.parseTrustedPlatformUrl(value)).withFormQuerySpaces(),
        )

    @Test
    fun onlyTheExactResetPathClaimsTheLink() {
        for (value in
            listOf(
                "/subscriptions/$account",
                "/subscriptions//reset",
                "$path/",
                "$path/extra",
                "/reset",
            )) {
            assertNull(value, classify(value))
        }
    }

    @Test
    fun preservesTheSuppliedKeyAndNormalizesBothUuids() {
        val request = CodexResetRequest(account, key)
        assertEquals(request, classify(reset))
        assertEquals(
            request,
            classify(
                "/subscriptions/${account.uppercase()}/reset?idempotencyKey=${key.uppercase()}",
            ),
        )
        assertEquals(request, classify("$path?idempotencyKey=${key.replace("-", "%2D")}"))
    }

    @Test
    fun malformedClaimsRequireStrictUuidsExactlyOneKeyAndNoFragment() {
        for (value in
            listOf(
                reset.replace(account, "not-an-account"),
                reset.replace(account, account.replace("-4aaa-", "-0aaa-")),
                reset.replace(account, account.replace("-", "%2D")),
                path,
                "$path?idempotencyKey",
                "$path?idempotencyKey=",
                "$path?other=$key",
                "$path?idempotencyKey=${key.replace("-abbb-", "-cbbb-")}",
                "$reset&idempotencyKey=$key",
                "$reset&callbackPrompt=Continue",
                "$reset#",
                "$reset#fragment",
            )) {
            assertEquals(value, CodexResetLink.Unavailable, classify(value))
        }
    }
}
