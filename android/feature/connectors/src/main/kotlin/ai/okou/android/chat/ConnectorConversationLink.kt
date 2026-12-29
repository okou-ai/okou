package ai.okou.android.chat

import ai.okou.android.connectors.PermissionDuration
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl

private val customConnectorSlugPattern = Regex("^_[a-z0-9][a-z0-9-]{0,60}[a-z0-9]$")
private val connectorActionPath =
    Regex("^/connectors/([^/]+)/(authorize|connect|reconnect/([^/]+))$")
private val connectorAccountActionPath =
    Regex("^/connectors/accounts/([^/]+)/(select|member-approval)$")
private val permissionExpiresInValues = setOf("1h", "24h", "7d", "always")
private val permissionBatchAllowedParams =
    setOf("items", "action", "expiresIn", "threadId", "callbackPrompt", "orgId", "userId")
private const val PermissionSinglePath = "/connectors/permissions"
private const val PermissionBatchPath = "/connectors/permissions/batch"
private const val MaxPermissionLength = 128
private const val MaxPermissionBatchUrlBytes = 8192
private const val MaxPermissionBatchItems = 20

/** Called after platform origin validation. Null leaves the link to ordinary navigation. */
fun classifyConnectorConversationLink(
    value: String,
    url: HttpUrl,
    webOrigin: String,
    threadId: String,
    orgId: String?,
    userId: String?,
): ConnectorConversationLink? {
    val path = url.encodedPath
    val searchUrl = url.withFormQuerySpaces()
    val invalid = ConnectorConversationLink.Unavailable
    fun connector(action: ConnectorConversationAction) =
        ConnectorConversationRequest(
            threadId.lowercase(Locale.ROOT),
            searchUrl.queryParameter("callbackPrompt"),
            action,
        )

    if (path == "/connectors/oauth/confirm") {
        if (!TrustedPlatformUrls.isTrustedAppOrigin(value, url, webOrigin)) return null
        if (
            url.fragment != null ||
                url.querySize != 1 ||
                !isStrictUuid(url.queryParameter("attemptId"))
        ) {
            return invalid
        }
        return ConnectorConversationLink.Confirmation
    }

    connectorAccountActionPath.matchEntire(path)?.let { match ->
        if (match.groupValues[2] != "member-approval") return invalid
        val connectionId = match.groupValues[1]
        val kind = searchUrl.queryParameter("kind")
        val connectorSlug = searchUrl.queryParameter("connectorSlug")
        val customConnectorId = searchUrl.queryParameter("customConnectorId")
        val validTarget =
            when (kind) {
                "builtin" -> isValidConnectorSlug(connectorSlug) && customConnectorId == null
                "custom" -> isStrictUuid(customConnectorId) && connectorSlug == null
                else -> false
            }
        val requestId = searchUrl.queryParameter("requestId")
        val valid =
            searchUrl.querySize == searchUrl.queryParameterNames.size &&
                isStrictUuid(connectionId) &&
                validTarget &&
                isStrictUuid(requestId) &&
                isValidRequiredCallback(searchUrl, threadId)
        if (!valid) return invalid
        return connector(
            ConnectorConversationAction.MemberApproval(
                checkNotNull(connectorSlug ?: customConnectorId).lowercase(Locale.ROOT),
                kind == "custom",
                connectionId.lowercase(Locale.ROOT),
                checkNotNull(requestId).lowercase(Locale.ROOT),
            ),
        )
    }

    connectorActionPath.matchEntire(path)?.let { match ->
        if (!TrustedPlatformUrls.isTrustedAppOrigin(value, url, webOrigin)) return null
        val slug = match.groupValues[1].lowercase(Locale.ROOT)
        val action = match.groupValues[2]
        val connectionId = match.groupValues[3].takeIf { it.isNotEmpty() }
        val claimedThread = searchUrl.queryParameter("threadId")
        val validCallback =
            searchUrl.querySize == searchUrl.queryParameterNames.size &&
                claimedThread != null &&
                chatActionIdMatches(claimedThread, threadId) &&
                (!searchUrl.queryParameterNames.contains("callbackPrompt") ||
                    isValidRequiredCallback(searchUrl, threadId))
        if (!validCallback) return invalid
        if (connectionId != null) {
            if (!isStrictUuid(connectionId)) return invalid
            val normalizedConnectionId = connectionId.lowercase(Locale.ROOT)
            val customId = slug.takeIf { it.startsWith("custom:") }?.removePrefix("custom:")
            return when {
                isStrictUuid(customId) ->
                    connector(
                        ConnectorConversationAction.CustomReconnect(
                            checkNotNull(customId),
                            normalizedConnectionId,
                        ),
                    )
                isValidConnectorSlug(slug) ->
                    connector(ConnectorConversationAction.Authorize(slug, normalizedConnectionId))
                else -> invalid
            }
        }
        return when {
            isValidConnectorSlug(slug) ->
                connector(ConnectorConversationAction.Authorize(slug, connectionId = null))
            action == "connect" && customConnectorSlugPattern.matches(slug) ->
                connector(ConnectorConversationAction.CustomConnect(slug))
            else -> invalid
        }
    }

    if (path == PermissionBatchPath) {
        if (!isValidPermissionBatchUrl(value, url, searchUrl, threadId, orgId, userId))
            return invalid
        val items = permissionBatchItems(searchUrl.queryParameter("items")) ?: return invalid
        return connector(
            ConnectorConversationAction.Permissions(
                items,
                allow = true,
                duration = permissionDuration(searchUrl.queryParameter("expiresIn")),
                batch = true,
            ),
        )
    }

    if (path == PermissionSinglePath) {
        // Historical persisted permission messages emitted before CLI 9.270.1 use `ref` instead
        // of `connectorSlug` (mirrors Web `permission-action-block.ts`). Surface: historical
        // messages -> new Android client. Remove together with Web once pre-9.270.1 transcripts
        // are migrated or retired.
        val connectorSlug =
            searchUrl.queryParameter("connectorSlug") ?: searchUrl.queryParameter("ref")
        val permission = searchUrl.queryParameter("permission")
        val action = searchUrl.queryParameter("action") ?: "allow"
        val expiresIn = searchUrl.queryParameter("expiresIn")
        val validExpiresIn =
            when (action) {
                "allow" -> expiresIn == null || expiresIn in permissionExpiresInValues
                "deny" -> expiresIn == null
                else -> false
            }
        val valid =
            searchUrl.querySize == searchUrl.queryParameterNames.size &&
                isValidMemberOwner(searchUrl, orgId, userId) &&
                isValidConnectorSlug(connectorSlug) &&
                permission != null &&
                permission.length in 1..MaxPermissionLength &&
                validExpiresIn &&
                isValidOptionalCallback(searchUrl, threadId)
        if (!valid) return invalid
        return connector(
            ConnectorConversationAction.Permissions(
                listOf(Permission(checkNotNull(connectorSlug), checkNotNull(permission))),
                allow = action == "allow",
                duration = permissionDuration(expiresIn),
                batch = false,
                method = searchUrl.queryParameter("method"),
                path = searchUrl.queryParameter("path"),
                reason = searchUrl.queryParameter("reason"),
            ),
        )
    }

    return null
}

private fun isValidMemberOwner(url: HttpUrl, expectedOrg: String?, expectedUser: String?): Boolean {
    val orgIds = url.queryParameterValues("orgId")
    val userIds = url.queryParameterValues("userId")
    if (orgIds.size != 1 || userIds.size != 1) return false
    val orgId = orgIds[0] ?: return false
    val userId = userIds[0] ?: return false
    if (orgId.isEmpty() || orgId != orgId.trim() || userId.isEmpty() || userId != userId.trim()) {
        return false
    }
    return orgId == expectedOrg && userId == expectedUser
}

private fun isValidPermissionBatchUrl(
    value: String,
    url: HttpUrl,
    searchUrl: HttpUrl,
    threadId: String,
    orgId: String?,
    userId: String?,
): Boolean {
    if (
        value.toByteArray(Charsets.UTF_8).size > MaxPermissionBatchUrlBytes ||
            url.toString().toByteArray(Charsets.UTF_8).size > MaxPermissionBatchUrlBytes ||
            value.trim() != value ||
            value.any { it.code < 0x20 || it.code == 0x7F } ||
            url.fragment != null ||
            url.username.isNotEmpty() ||
            url.password.isNotEmpty() ||
            !hasValidPercentEncoding(value)
    ) {
        return false
    }
    val seen = mutableSetOf<String>()
    for (index in 0 until searchUrl.querySize) {
        val key = searchUrl.queryParameterName(index)
        if (key !in permissionBatchAllowedParams || !seen.add(key)) return false
    }
    if (!isValidMemberOwner(searchUrl, orgId, userId)) return false
    if (searchUrl.queryParameter("action") != "allow") return false
    val expiresIn = searchUrl.queryParameter("expiresIn")
    if (expiresIn != null && expiresIn !in permissionExpiresInValues) return false
    if (!isValidOptionalCallback(searchUrl, threadId)) return false
    return true
}

private fun permissionDuration(raw: String?) =
    PermissionDuration.entries.find { it.wireValue == raw } ?: PermissionDuration.Hour

private fun permissionBatchItems(raw: String?): List<Permission>? {
    if (raw == null) return null
    val element =
        runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonArray ?: return null
    if (element.isEmpty() || element.size > MaxPermissionBatchItems) return null
    val items = element.map { row ->
        val obj = row as? JsonObject ?: return null
        if (obj.keys != setOf("connectorSlug", "permission")) return null
        val slug = (obj["connectorSlug"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val permission =
            (obj["permission"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        if (!isValidConnectorSlug(slug)) return null
        if (permission == null || permission.length !in 1..MaxPermissionLength) return null
        Permission(checkNotNull(slug), permission)
    }
    return items.distinct().sortedWith(compareBy(Permission::slug, Permission::name))
}
