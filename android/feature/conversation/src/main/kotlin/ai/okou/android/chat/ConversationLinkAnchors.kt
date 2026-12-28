package ai.okou.android.chat

import ai.okou.android.feature.conversation.R
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

data class ConversationLinkSource(val key: String, val anchor: ConversationAnchor?)

class ConversationLinkPosition(
    val destination: ConversationFindTarget? = null,
    val source: ConversationLinkSource? = null,
)

private val whatsappMessage = Regex("https://wa\\.me/[0-9]+")
private val discordMessage = Regex("https://discord\\.com/channels/(?:[0-9]+|@me)/[0-9]+/[0-9]+")

@Composable
fun ChatResourceOrigin.External.displayName(): String? =
    when (kind) {
        "mcp" -> clientName?.takeIf { it.isNotBlank() } ?: "MCP"
        "slack" -> "Slack"
        "discord" -> "Discord"
        "wechat" -> stringResource(R.string.chat_resources_wechat)
        "feishu" ->
            if (href?.startsWith("https://applink.larksuite.com/") == true) "Lark"
            else stringResource(R.string.chat_resources_feishu)
        "lark" -> "Lark"
        "teams" -> "Microsoft Teams"
        "telegram" -> "Telegram"
        "github" -> "GitHub"
        "agentphone" ->
            if (isWhatsApp()) "WhatsApp" else stringResource(R.string.chat_resources_messages)
        else -> null
    }

fun ChatResourceOrigin.Forwarded.link() =
    ConversationLink.Chat(threadId, MessageLinkAnchor(eventId ?: runId, isRun = eventId == null))

internal fun ChatResourceOrigin.External.isWhatsApp(): Boolean =
    href?.matches(whatsappMessage) == true

fun ChatResourceOrigin.External.sourceLink(): ConversationLink.Web? {
    val target = href ?: return null
    if (!target.startsWith("https://", ignoreCase = true)) return null
    if (kind == "mcp" || kind == "discord" && !target.matches(discordMessage)) return null
    val link = conversationLink(target) as? ConversationLink.Web
    return link?.takeIf { it.url.isHttps }
}
