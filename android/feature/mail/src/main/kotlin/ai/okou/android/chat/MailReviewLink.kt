package ai.okou.android.chat

import java.util.Locale

private const val MailDraftBatchPath = "/mail/drafts/batch"

sealed interface MailReviewLink {
    val id: String

    data class Single(override val id: String) : MailReviewLink

    data class Batch(override val id: String) : MailReviewLink
}

fun mailReviewLink(value: String, webOrigin: String, apiOrigin: String): MailReviewLink? {
    if (!value.contains("/mail/drafts/")) return null
    val url =
        TrustedPlatformUrls.parseTrustedPlatformUrl(value, webOrigin, apiOrigin) ?: return null
    val path = url.encodedPath
    if (path != MailDraftBatchPath) {
        if (!path.startsWith("/mail/drafts/")) return null
        val id = path.removePrefix("/mail/drafts/").removeSuffix("/")
        return if (isStrictUuid(id)) {
            MailReviewLink.Single(id.lowercase(Locale.ROOT))
        } else null
    }
    if (url.querySize != 1 || !url.encodedFragment.isNullOrEmpty()) return null
    val id = url.queryParameter("batch") ?: return null
    return if (isStrictUuid(id)) {
        MailReviewLink.Batch(id.lowercase(Locale.ROOT))
    } else null
}
