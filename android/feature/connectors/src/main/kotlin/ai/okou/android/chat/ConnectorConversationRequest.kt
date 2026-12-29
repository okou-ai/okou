package ai.okou.android.chat

import ai.okou.android.chat.ConnectorConversationAction.MemberApproval
import ai.okou.android.connectors.PermissionDuration
import java.util.UUID

fun ConnectorConversationRequest.cardId(
    originalUrl: String,
    messageKey: String,
): String =
    (action as? MemberApproval)?.requestId
        ?: UUID.nameUUIDFromBytes(
                "connector-conversation\u0000$threadId\u0000$messageKey\u0000$originalUrl"
                    .toByteArray(),
            )
            .toString()

sealed interface ConnectorConversationLink {
    data class Confirmation(val attemptId: String) : ConnectorConversationLink

    data object Unavailable : ConnectorConversationLink
}

data class ConnectorConversationRequest(
    val threadId: String,
    val prompt: String?,
    val action: ConnectorConversationAction,
) : ConnectorConversationLink

sealed interface ConnectorConversationAction {
    sealed interface Authorization : ConnectorConversationAction

    sealed interface CustomAuthorization : Authorization

    sealed interface Policy : ConnectorConversationAction

    data class Authorize(val slug: String, val connectionId: String?) : Authorization

    data class CustomConnect(val slug: String) : CustomAuthorization

    data class CustomReconnect(val customConnectorId: String, val connectionId: String) :
        CustomAuthorization

    data class MemberApproval(
        val connector: String,
        val custom: Boolean,
        val connectionId: String,
        val requestId: String,
    ) : Policy

    data class Permissions(
        val items: List<Permission>,
        val allow: Boolean,
        val duration: PermissionDuration,
        val batch: Boolean,
        val method: String? = null,
        val path: String? = null,
        val reason: String? = null,
    ) : Policy
}

data class Permission(val slug: String, val name: String)
