package ai.okou.android.chat

/** The same two draft identities used by Web; Project is only create-thread context. */
data class ServerDraftTarget(val threadId: String? = null) {
    val key: String
        get() = threadId?.let { "thread:$it" } ?: "new:"
}
