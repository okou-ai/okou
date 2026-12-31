package ai.okou.android.chat

import org.junit.Assert.*
import org.junit.Test

class BrowserConversationLinksTest {
    private val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    private val otherThreadId = "01a24a49-3810-796a-a869-67ff8a19c3ff"
    private val suffix = "aB9-_" + "A".repeat(38)
    private val authorizationToken = "vm0_browser_authorization_request_$suffix"
    private val inputToken = "vm0_browser_user_action_$suffix"
    private val authorization = "/browser/authorize/$authorizationToken"
    private val input = "/browser/actions/$inputToken"
    private val callback = "?threadId=$threadId&callbackPrompt=Resume+%2B+check"

    private fun url(value: String) =
        checkNotNull(TrustedPlatformUrls.parseTrustedPlatformUrl(value)).withFormQuerySpaces()

    private fun authorize(value: String) =
        classifyBrowserAuthorizationLink(url(value), threadId.uppercase())

    private fun userAction(value: String) =
        classifyBrowserUserActionLink(value, url(value), threadId.uppercase())

    @Test
    fun sessionsMatchOnlyTheCurrentChatAndIgnoreQueryAndFragment() {
        val path = "/browsers/$threadId"
        for (value in
            listOf(path, "/browsers/${threadId.uppercase()}/", "$path?mode=view#screen")) {
            assertEquals(value, threadId, browserSessionThreadId(url(value), threadId))
        }
        for (value in
            listOf(
                "/browsers/not-a-chat",
                "/browsers/$otherThreadId",
                path.replace("-", "%2D"),
                "$path/extra",
                "$path//",
                "/chats/$threadId",
            )) {
            assertNull(value, browserSessionThreadId(url(value), threadId))
        }
    }

    @Test
    fun eachActionClaimsOnlyItsOwnPrefixAndRequiresItsOwnExactToken() {
        assertNull(authorize(input + callback))
        assertNull(userAction(authorization + callback))
        assertNull(authorize("/browser/authorize"))
        assertNull(userAction("/browser/actions"))
        for (badSuffix in
            listOf(
                "",
                suffix.dropLast(1),
                suffix + "a",
                suffix.replace("-", "."),
                suffix.replace("-", "%2D"),
                "$suffix/nested",
            )) {
            val auth = authorization.removeSuffix(suffix) + badSuffix
            val action = input.removeSuffix(suffix) + badSuffix + callback
            assertEquals(auth, BrowserAuthorizationLink.Unavailable, authorize(auth))
            assertEquals(action, BrowserUserActionLink.Unavailable, userAction(action))
        }
        assertEquals(
            BrowserAuthorizationLink.Unavailable,
            authorize("/browser/authorize/$inputToken"),
        )
        assertEquals(
            BrowserUserActionLink.Unavailable,
            userAction("/browser/actions/$authorizationToken$callback"),
        )
    }

    @Test
    fun onlyAuthorizationAllowsOmittingTheCallbackAndPreservesContextCasing() {
        val target = BrowserAuthorizationTarget(authorizationToken, threadId.uppercase(), null)
        assertEquals(target, authorize(authorization))
        assertEquals(BrowserUserActionLink.Unavailable, userAction(input))
        assertEquals(target.copy(prompt = "Resume + check"), authorize(authorization + callback))
        val request = BrowserUserActionRequest(inputToken, threadId, "Resume + check")
        assertEquals(request, userAction(input + callback))
    }

    @Test
    fun callbacksRequireExactlyOneMatchingThreadAndOneNonblankPromptWithNoFragment() {
        for (query in
            listOf(
                "?threadId=$threadId",
                "?callbackPrompt=Resume",
                "?threadId=$threadId&callbackPrompt",
                "?threadId=$threadId&callbackPrompt=+%20",
                callback.replace(threadId, otherThreadId),
                "$callback&threadId=$threadId",
                "$callback&callbackPrompt=Again",
                "$callback&extra=1",
                "$callback#fragment",
                "$callback#",
            )) {
            assertEquals(
                query,
                BrowserAuthorizationLink.Unavailable,
                authorize(authorization + query),
            )
            assertEquals(query, BrowserUserActionLink.Unavailable, userAction(input + query))
        }
        assertEquals(BrowserAuthorizationLink.Unavailable, authorize("$authorization#fragment"))
    }

    @Test
    fun inputChecksRawEncodingAndLimitsTheDecodedPromptTo200Utf16Units() {
        val prefix = "?threadId=$threadId&callbackPrompt="
        val prompt = "a".repeat(198) + "%F0%9F%8C%90"
        val decoded = "a".repeat(198) + "🌐"
        assertEquals(
            BrowserUserActionRequest(inputToken, threadId, decoded),
            userAction(input + prefix + prompt),
        )
        for (invalid in listOf("Bad%ZZ", "Bad%FF", "${prompt}a")) {
            assertEquals(
                invalid,
                BrowserUserActionLink.Unavailable,
                userAction(input + prefix + invalid),
            )
        }
        assertEquals(
            BrowserAuthorizationTarget(authorizationToken, threadId.uppercase(), "${decoded}a"),
            authorize(authorization + prefix + prompt + "a"),
        )
    }
}
