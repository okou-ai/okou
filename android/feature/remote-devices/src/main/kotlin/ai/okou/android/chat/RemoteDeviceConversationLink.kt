package ai.okou.android.chat

import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl

private const val MaxRemoteBatchUrlBytes = 8192
private const val MaxRemoteBatchItems = 20
private const val MaxBatchPromptLength = 200
private const val MaxReasonLength = 500

sealed interface RemoteDeviceConversationLink {
    data object Unavailable : RemoteDeviceConversationLink
}

/** Called after origin validation. Keep [value] for the byte limit on the original link. */
fun classifyRemoteDeviceConversationLink(
    value: String,
    url: HttpUrl,
    threadId: String,
): RemoteDeviceConversationLink? {
    if (!isRemoteDeviceApprovalUrl(url)) return null
    val searchUrl = url.withFormQuerySpaces()
    val request =
        if (url.encodedPath == RemoteBatchPath) parseBatchApproval(value, searchUrl, threadId)
        else parseSingleApproval(searchUrl, threadId)
    return request ?: RemoteDeviceConversationLink.Unavailable
}

private fun parseSingleApproval(url: HttpUrl, threadId: String): RemoteDeviceRequest? {
    if ("remoteDeviceApproval" in url.queryParameterNames) return null
    val claimedThread = chatThreadPath.matchEntire(url.encodedPath)?.groupValues?.get(1)
    val deviceId = url.queryParameter("remoteConnectionApproval") ?: return null
    val actionId = url.queryParameter("actionId") ?: return null
    val reason = url.queryParameter("reason")?.trim().orEmpty()
    val service =
        if ("remoteService" in url.queryParameterNames) {
            parseRemoteService(url.queryParameter("remoteService")) ?: return null
        } else null
    if (
        url.querySize != url.queryParameterNames.size ||
            !chatActionIdMatches(claimedThread, threadId) ||
            !isStrictUuid(deviceId) ||
            !isStrictUuid(actionId) ||
            !isValidRemoteReason(reason) ||
            !isValidOptionalCallback(url, threadId)
    )
        return null
    return RemoteDeviceRequest(
        threadId.lowercase(Locale.ROOT),
        deviceId.lowercase(Locale.ROOT),
        actionId.lowercase(Locale.ROOT),
        reason,
        url.queryParameter("callbackPrompt"),
        service,
    )
}

private fun parseBatchApproval(
    value: String,
    url: HttpUrl,
    threadId: String,
): RemoteDeviceRequest? {
    val claimedThread = url.queryParameter("threadId") ?: return null
    val actionId = url.queryParameter("actionId") ?: return null
    val prompt = url.queryParameter("callbackPrompt") ?: return null
    val encoded = url.queryParameter("items") ?: return null
    if (
        url.querySize != 4 ||
            !chatActionIdMatches(claimedThread, threadId) ||
            !isStrictUuid(actionId) ||
            prompt.isBlank() ||
            prompt.codePointCount(0, prompt.length) > MaxBatchPromptLength ||
            url.fragment != null ||
            value.toByteArray().size > MaxRemoteBatchUrlBytes
    )
        return null
    val items = remoteItems(encoded) ?: return null
    val first = items.first()
    return RemoteDeviceRequest(
        threadId.lowercase(Locale.ROOT),
        first.deviceId,
        actionId.lowercase(Locale.ROOT),
        first.reason,
        prompt,
        first.service,
        RemoteBatch(encoded, items),
    )
}

private fun isValidRemoteReason(reason: String): Boolean =
    reason.isNotBlank() && reason.codePointCount(0, reason.length) <= MaxReasonLength

private fun parseRemoteService(value: String?): RemoteDeviceService? =
    when (value) {
        "control" -> RemoteDeviceService.CONTROL
        "network" -> RemoteDeviceService.NETWORK
        "exec" -> RemoteDeviceService.EXEC
        "fs" -> RemoteDeviceService.FS
        "forward" -> RemoteDeviceService.FORWARD
        "desktop" -> RemoteDeviceService.DESKTOP
        "resources" -> RemoteDeviceService.RESOURCES
        else -> null
    }

private val controlOperations =
    setOf(
        RemoteDeviceService.EXEC,
        RemoteDeviceService.FS,
        RemoteDeviceService.DESKTOP,
        RemoteDeviceService.RESOURCES,
    )

private fun remoteItems(raw: String): List<RemoteBatchItem>? {
    val rows =
        try {
            Json.parseToJsonElement(raw) as? JsonArray ?: return null
        } catch (_: IllegalArgumentException) {
            return null
        }
    if (rows.size !in 1..MaxRemoteBatchItems) return null
    val seen = mutableSetOf<Pair<String, RemoteDeviceService>>()
    return rows.map { row ->
        val obj = row as? JsonObject ?: return null
        fun field(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val id = field("deviceId")?.lowercase(Locale.ROOT) ?: return null
        val reason = field("reason") ?: return null
        val service = parseRemoteService(field("service")) ?: return null
        val operations =
            (obj["operations"] as? JsonArray)?.map { op ->
                parseRemoteService((op as? JsonPrimitive)?.contentOrNull) ?: return null
            } ?: return null
        if (
            obj.size != 4 ||
                !isStrictUuid(id) ||
                !isValidRemoteReason(reason) ||
                !seen.add(id to service) ||
                operations.isEmpty() ||
                operations.distinct().size != operations.size
        )
            return null
        when (service) {
            RemoteDeviceService.NETWORK ->
                if (operations != listOf(RemoteDeviceService.FORWARD)) return null
            RemoteDeviceService.CONTROL ->
                if (operations.any { it !in controlOperations }) return null
            else -> return null
        }
        RemoteBatchItem(id, service, reason, operations)
    }
}
