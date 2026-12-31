package ai.okou.android.chat

import java.util.Locale
import okhttp3.HttpUrl

private const val SessionPrefix = "/browsers/"
private const val AuthorizationPrefix = "/browser/authorize/"
private const val UserActionPrefix = "/browser/actions/"
private const val MaxUserActionPromptLength = 200

private val authorizationToken = Regex("vm0_browser_authorization_request_[A-Za-z0-9_-]{43}")
private val userActionToken = Regex("vm0_browser_user_action_[A-Za-z0-9_-]{43}")

sealed interface BrowserAuthorizationLink {
    data object Unavailable : BrowserAuthorizationLink
}

sealed interface BrowserUserActionLink {
    data object Unavailable : BrowserUserActionLink
}

/** Session links for other chats stay ordinary links. */
fun browserSessionThreadId(url: HttpUrl, threadId: String): String? {
    val path = url.encodedPath
    if (!path.startsWith(SessionPrefix)) return null
    val id = path.removePrefix(SessionPrefix).removeSuffix("/")
    return if (chatActionIdMatches(id, threadId)) id.lowercase(Locale.ROOT) else null
}

/**
 * The caller supplies a trusted URL with form query spaces. Only authorization may omit both
 * fields.
 */
fun classifyBrowserAuthorizationLink(url: HttpUrl, threadId: String): BrowserAuthorizationLink? {
    val path = url.encodedPath
    if (!path.startsWith(AuthorizationPrefix)) return null
    val token = path.removePrefix(AuthorizationPrefix)
    if (url.fragment != null || !authorizationToken.matches(token)) {
        return BrowserAuthorizationLink.Unavailable
    }
    val prompt =
        if (url.querySize == 0) null
        else url.browserCallbackPrompt(threadId) ?: return BrowserAuthorizationLink.Unavailable
    return BrowserAuthorizationTarget(token, threadId, prompt)
}

/** Validate the original spelling of [value] before accepting the decoded callback. */
fun classifyBrowserUserActionLink(
    value: String,
    url: HttpUrl,
    threadId: String,
): BrowserUserActionLink? {
    val path = url.encodedPath
    if (!path.startsWith(UserActionPrefix)) return null
    val token = path.removePrefix(UserActionPrefix)
    if (
        url.fragment != null || !userActionToken.matches(token) || !hasValidPercentEncoding(value)
    ) {
        return BrowserUserActionLink.Unavailable
    }
    val prompt = url.browserCallbackPrompt(threadId) ?: return BrowserUserActionLink.Unavailable
    if (prompt.length > MaxUserActionPromptLength) return BrowserUserActionLink.Unavailable
    return BrowserUserActionRequest(token, threadId.lowercase(Locale.ROOT), prompt)
}

private fun HttpUrl.browserCallbackPrompt(threadId: String): String? =
    if (querySize == 2 && isValidRequiredCallback(this, threadId)) queryParameter("callbackPrompt")
    else null
