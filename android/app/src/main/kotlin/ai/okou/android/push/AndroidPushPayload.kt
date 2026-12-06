package ai.okou.android.push

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

enum class AndroidPushRunStatus(val wireValue: String) {
    Completed("completed"),
    Failed("failed"),
}

data class AndroidPushPayload(
    val version: Int,
    val userId: String,
    val workspaceId: String,
    val threadId: String,
    val runId: String,
    val status: AndroidPushRunStatus,
    val notificationId: String,
    val title: String,
    val body: String,
)

@Serializable
private data class WireAndroidPushPayload(
    val version: Int? = null,
    val userId: String? = null,
    val workspaceId: String? = null,
    val threadId: String? = null,
    val runId: String? = null,
    val status: String? = null,
    val notificationId: String? = null,
    val title: String? = null,
    val body: String? = null,
)

object AndroidPushPayloadParser {
    const val DATA_KEY = "okou"
    const val SUPPORTED_VERSION = 1

    private val json = Json { ignoreUnknownKeys = true }

    fun parse(raw: String?): AndroidPushPayload? {
        if (raw.isNullOrBlank()) return null
        val wire =
            try {
                json.decodeFromString<WireAndroidPushPayload>(raw)
            } catch (_: SerializationException) {
                return null
            } catch (_: IllegalArgumentException) {
                return null
            }
        if (wire.version != SUPPORTED_VERSION) return null
        val userId = wire.userId?.takeIf { it.isNotBlank() } ?: return null
        val workspaceId = wire.workspaceId?.takeIf { it.isNotBlank() } ?: return null
        val threadId = wire.threadId?.takeIf { it.isNotBlank() } ?: return null
        val runId = wire.runId?.takeIf { it.isNotBlank() } ?: return null
        val status =
            when (wire.status) {
                AndroidPushRunStatus.Completed.wireValue -> AndroidPushRunStatus.Completed
                AndroidPushRunStatus.Failed.wireValue -> AndroidPushRunStatus.Failed
                else -> return null
            }
        val notificationId = wire.notificationId?.takeIf { it.isNotBlank() } ?: return null
        val title = wire.title?.takeIf { it.isNotBlank() } ?: return null
        val body = wire.body?.takeIf { it.isNotBlank() } ?: return null
        return AndroidPushPayload(
            version = SUPPORTED_VERSION,
            userId = userId,
            workspaceId = workspaceId,
            threadId = threadId,
            runId = runId,
            status = status,
            notificationId = notificationId,
            title = title,
            body = body,
        )
    }
}
