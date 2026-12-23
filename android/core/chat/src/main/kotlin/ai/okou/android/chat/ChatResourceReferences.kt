package ai.okou.android.chat

import kotlinx.serialization.json.JsonObject

data class ChatResourceReferences(
    val origin: ChatResourceOrigin?,
    val workflowIds: Set<String>,
)

sealed interface ChatResourceOrigin {
    data class External(val kind: String, val href: String?, val clientName: String?) :
        ChatResourceOrigin

    data class Forwarded(val threadId: String, val runId: String, val eventId: String? = null) :
        ChatResourceOrigin
}

// The first run and workflow order follow server sequence, before display filtering and grouping.
internal fun HistoryCheckpoint.resourceReferences(): ChatResourceReferences {
    val firstRun = rows.firstNotNullOfOrNull { it.runId }
    var origin: ChatResourceOrigin? = null
    val workflows = mutableSetOf<String>()
    for (event in rows) {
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
                annotation.workflowId()?.let(workflows::add)
        }
    }
    return ChatResourceReferences(origin, workflows)
}

fun JsonObject.chatResourceOrigin(): ChatResourceOrigin? =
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

fun JsonObject.workflowId() = resourceId("workflowId")

private fun JsonObject.resourceId(field: String) = text(field)?.takeIf(::isUuidHex)
