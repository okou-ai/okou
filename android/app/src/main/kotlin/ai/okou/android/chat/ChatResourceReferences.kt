package ai.okou.android.chat

import kotlinx.serialization.json.JsonObject

internal data class ChatResourceReferences(
    val origin: ChatResourceOrigin?,
    val workflowIds: Set<String>,
)

sealed interface ChatResourceOrigin {
    data class External(val kind: String, val href: String?, val clientName: String?) :
        ChatResourceOrigin

    data class Forwarded(val threadId: String, val runId: String, val eventId: String? = null) :
        ChatResourceOrigin {
        internal fun link() =
            ConversationLink.Chat(
                threadId,
                MessageLinkAnchor(eventId ?: runId, isRun = eventId == null),
            )
    }
}

private val resourceId = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

internal fun chatResourceReferences(events: List<HistoryEvent>): ChatResourceReferences {
    val firstRun = events.firstNotNullOfOrNull { it.runId }
    var origin: ChatResourceOrigin? = null
    val workflows = mutableSetOf<String>()
    for (event in events) {
        val run = event.runId ?: continue
        val type = event.type
        val automation = type == "input.automation"
        val launch = run == firstRun && event.id == run && (type == "input.prompt" || automation)
        if (!launch && !automation) continue
        val parts = event.userMessage.messageParts() ?: continue
        for (part in parts) {
            val annotation = part as? JsonObject ?: continue
            if (launch && origin == null) origin = annotation.chatResourceOrigin()
            if (automation && annotation.text("type") == "automation")
                annotation.resourceId("workflowId")?.let(workflows::add)
        }
    }
    return ChatResourceReferences(origin, workflows)
}

internal fun JsonObject.chatResourceOrigin(): ChatResourceOrigin? =
    when (text("type")) {
        "source" ->
            text("kind")?.let { ChatResourceOrigin.External(it, text("href"), text("clientName")) }
        "chat_thread",
        "chat_fork" -> {
            val thread = resourceId("threadId")
            val run = resourceId("runId")
            val fork = text("type") == "chat_fork"
            val event = if (fork) resourceId("eventId") else null
            if (thread == null || run == null || fork && event == null) null
            else ChatResourceOrigin.Forwarded(thread, run, event)
        }
        else -> null
    }

internal fun JsonObject.resourceId(field: String) = text(field)?.takeIf(resourceId::matches)
