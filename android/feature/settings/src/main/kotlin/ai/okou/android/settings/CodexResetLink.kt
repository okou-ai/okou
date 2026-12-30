package ai.okou.android.settings

import ai.okou.android.chat.isStrictUuid
import java.util.Locale
import okhttp3.HttpUrl

private val subscriptionResetPath = Regex("/subscriptions/([^/]+)/reset")

sealed interface CodexResetLink {
    data object Unavailable : CodexResetLink
}

/** Only an exact reset path on a trusted URL claims the link. */
fun classifyCodexResetLink(url: HttpUrl): CodexResetLink? {
    val match = subscriptionResetPath.matchEntire(url.encodedPath) ?: return null
    val accountId = match.groupValues[1]
    val key = url.queryParameter("idempotencyKey") ?: return CodexResetLink.Unavailable
    if (
        url.fragment != null || url.querySize != 1 || !isStrictUuid(accountId) || !isStrictUuid(key)
    ) {
        return CodexResetLink.Unavailable
    }
    return CodexResetRequest(accountId.lowercase(Locale.ROOT), key.lowercase(Locale.ROOT))
}
