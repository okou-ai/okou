package ai.okou.android.chat

sealed interface MailReviewLink {
    val id: String

    data class Single(override val id: String) : MailReviewLink

    data class Batch(override val id: String) : MailReviewLink
}
