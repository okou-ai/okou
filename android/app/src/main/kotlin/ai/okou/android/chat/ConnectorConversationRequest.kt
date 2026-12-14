package ai.okou.android.chat

internal data class ConnectorConversationRequest(
    val threadId: String,
    val prompt: String?,
    val action: ConnectorConversationAction,
)

internal sealed interface ConnectorConversationAction {
    data class Authorize(val slug: String, val connectionId: String?) : ConnectorConversationAction

    data class CustomConnect(val slug: String) : ConnectorConversationAction

    data class CustomReconnect(val customConnectorId: String, val connectionId: String) :
        ConnectorConversationAction

    data class MemberApproval(
        val connector: String,
        val custom: Boolean,
        val connectionId: String,
        val requestId: String,
    ) : ConnectorConversationAction

    data class Permissions(
        val items: List<Permission>,
        val allow: Boolean,
        val duration: PermissionDuration,
        val batch: Boolean,
        val method: String? = null,
        val path: String? = null,
        val reason: String? = null,
    ) : ConnectorConversationAction
}

internal data class Permission(val slug: String, val name: String)

internal enum class PermissionDuration(val wireValue: String) {
    Hour("1h"),
    Day("24h"),
    Week("7d"),
    Always("always"),
}
