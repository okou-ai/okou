package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

internal fun browserSessionWire(
    threadId: String = CHAT_PERSONAL,
    name: String = "Research browser",
    active: Boolean = true,
    screenshotUrl: String? = null,
): String {
    val window =
        if (active)
            """, "window":{"instanceId":"77777777-7777-4777-8777-777777777777","primaryWindowId":0}"""
        else ""
    return """{"browser":{"threadId":"$threadId","name":${JsonPrimitive(name)},"status":"${if (active) "active" else "suspended"}","viewerUrl":"https://app.okou.ai/browsers/$threadId","liveUrl":null,"screenshotUrl":${screenshotUrl?.let(::JsonPrimitive) ?: JsonNull},"timeoutMinutes":10,"idleExpiresAt":null,"suspendedAt":null,"suspensionReason":null,"createdAt":"2026-12-09T00:00:00Z","updatedAt":"2026-12-09T00:00:00Z"$window}}"""
}
