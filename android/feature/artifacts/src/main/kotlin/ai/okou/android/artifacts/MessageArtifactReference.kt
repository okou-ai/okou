package ai.okou.android.artifacts

import ai.okou.android.api.FALLBACK_BINARY_MIME_TYPE
import ai.okou.android.api.generated.ApiHeaders
import ai.okou.android.chat.TrustedPlatformUrls
import ai.okou.android.chat.withFormQuerySpaces
import java.net.URLEncoder
import java.util.Locale
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

sealed interface MessageArtifact {
    val canonicalLink: String
    val previewLink: String
        get() = canonicalLink

    val identityKey: String
    val kind: ArtifactKind
    val defaultTitle: String

    data class Reference(
        val reference: String,
        val encodedFragment: String? = null,
        override val canonicalLink: String,
        override val identityKey: String,
        override val kind: ArtifactKind,
        override val defaultTitle: String,
    ) : MessageArtifact {
        override val previewLink: String =
            if (!encodedFragment.isNullOrEmpty()) "$canonicalLink#$encodedFragment"
            else canonicalLink
    }

    data class AuthenticatedFile(
        val fileId: String,
        val filename: String?,
        override val canonicalLink: String,
        override val identityKey: String,
        override val kind: ArtifactKind,
        override val defaultTitle: String,
    ) : MessageArtifact {
        val filenameWithExtension: String?
            get() = filename?.takeIf(String::hasFileExtension)
    }

    data class PublishedFile(
        val url: HttpUrl,
        val filename: String,
        val contentType: String?,
        override val canonicalLink: String,
        override val identityKey: String,
        override val kind: ArtifactKind,
        override val defaultTitle: String,
    ) : MessageArtifact

    data class PublishedSite(
        val url: HttpUrl,
        val coverUrl: String?,
        override val canonicalLink: String,
        override val identityKey: String,
        override val defaultTitle: String,
    ) : MessageArtifact {
        override val kind: ArtifactKind = ArtifactKind.Website
    }

    data class HostedSite(
        val url: HttpUrl,
        val rootUrl: HttpUrl,
        override val canonicalLink: String,
        override val defaultTitle: String,
    ) : MessageArtifact {
        override val previewLink: String = url.toString()

        override val identityKey: String = url.withoutFragmentString()

        override val kind: ArtifactKind = ArtifactKind.Website
    }

    val mayRenderInlineMedia: Boolean
        get() =
            when (this) {
                is Reference ->
                    kind == ArtifactKind.Image || kind == ArtifactKind.Video || '.' !in reference
                is AuthenticatedFile ->
                    kind == ArtifactKind.Image ||
                        kind == ArtifactKind.Video ||
                        filenameWithExtension == null
                is PublishedFile -> kind == ArtifactKind.Image || kind == ArtifactKind.Video
                is PublishedSite,
                is HostedSite -> false
            }
}

internal val MessageArtifact.coverSourceKey: String
    get() =
        when (this) {
            is MessageArtifact.Reference,
            is MessageArtifact.AuthenticatedFile,
            is MessageArtifact.PublishedFile,
            is MessageArtifact.PublishedSite -> identityKey
            is MessageArtifact.HostedSite -> canonicalLink
        }

private val fileExtensionPattern = Regex("^[A-Za-z0-9]{1,16}$")

fun String.hasFileExtension(): Boolean {
    val name = substringAfterLast('/')
    val dot = name.lastIndexOf('.')
    if (dot <= 0 || dot == name.lastIndex) return false
    val ext = name.substring(dot + 1)
    return fileExtensionPattern.matches(ext) && ext.any(Char::isLetter)
}

private val canonicalArtifactReferencePath =
    Regex("^/artifacts/([a-f0-9]{32}|[a-z0-9]{10})(\\.[a-z0-9]{1,12})?$")
private val legacyPlatformFilePath = Regex("^/(?:f|artifacts)/[^/]+/[^/]+/[^/]+$")
private val shortArtifactFilePath = Regex("^/artifacts/[0-9a-z]{10}\\.[^/]+$")
private val shortPublicationFilePath =
    Regex("^/(?:[0-9a-z]{10}\\.[^/]+|[a-f0-9]{24}\\.[a-z0-9]{1,12})$")
private val hostedSiteSlugPattern = Regex("^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$")
internal const val PreviewSiteDomain = "sites.vm7.io"
internal const val LegacySiteDomain = "sites.vm0.io"
private const val ProductionSiteDomain = "okou.app"
private const val PreviewFileHost = "files.$PreviewSiteDomain"
internal val artifactDeliveryHosts = setOf("a.okou.io", PreviewFileHost)
internal val platformFileCdnHosts = setOf("cdn.vm0.io", "cdn.okou.io", "cdn.vm7.io")
private val publishedSiteSlugPrefixes = listOf("pv-", "ps-", "sh-")
private val allZeroHash = "0".repeat(32)
private val allFHash = "f".repeat(32)

internal fun isEditableHostedSiteUrl(
    url: HttpUrl,
    webOrigin: String = TrustedPlatformUrls.defaultWebOrigin,
): Boolean {
    if (!url.isHttps || url.port != 443) return false
    val host = url.host.lowercase(Locale.ROOT)
    if (host == PreviewFileHost) return false
    val domain =
        if (TrustedPlatformUrls.isProductionOrigin(webOrigin)) ProductionSiteDomain
        else PreviewSiteDomain
    if (!host.endsWith(".$domain")) return false
    val slug = host.removeSuffix(".$domain")
    return hostedSiteSlugPattern.matches(slug) &&
        publishedSiteSlugPrefixes.none { slug.startsWith(it) }
}

fun messageArtifactLink(value: String): String? =
    parseMessageArtifact(
            value,
            TrustedPlatformUrls.defaultWebOrigin,
            TrustedPlatformUrls.defaultApiOrigin,
        )
        ?.canonicalLink

fun messageArtifactIdentity(value: String): String? =
    parseMessageArtifact(
            value,
            TrustedPlatformUrls.defaultWebOrigin,
            TrustedPlatformUrls.defaultApiOrigin,
        )
        ?.identityKey

fun messageArtifactLink(
    value: String,
    webOrigin: String,
    apiOrigin: String = TrustedPlatformUrls.defaultApiOrigin,
): String? = parseMessageArtifact(value, webOrigin, apiOrigin)?.canonicalLink

fun parseMessageArtifact(
    value: String,
    webOrigin: String = TrustedPlatformUrls.defaultWebOrigin,
    apiOrigin: String = TrustedPlatformUrls.defaultApiOrigin,
): MessageArtifact? {
    val webBase = webOrigin.toHttpUrlOrNull()
    val apiBase = apiOrigin.toHttpUrlOrNull()
    val parsed = TrustedPlatformUrls.parseHttpUrl(value, webBase) ?: return null
    if (parsed.hasParentTraversal) return null
    val url = parsed.url
    val explicitOrigin = !parsed.relative
    val path = url.encodedPath
    val sameAppOrApi =
        !explicitOrigin ||
            (webBase != null &&
                TrustedPlatformUrls.originKey(url) == TrustedPlatformUrls.originKey(webBase)) ||
            (apiBase != null &&
                TrustedPlatformUrls.originKey(url) == TrustedPlatformUrls.originKey(apiBase))

    // 1. Canonical artifact reference: /artifacts/<32-hex|10-alnum>[.<ext>]
    if (
        url.query == null &&
            (parsed.relative ||
                TrustedPlatformUrls.isTrustedPlatformOrigin(url, webOrigin, apiOrigin))
    ) {
        canonicalArtifactReferencePath.matchEntire(path)?.let { match ->
            val hash = match.groupValues[1]
            if (isValidCanonicalArtifactHash(hash)) {
                val reference = hash + match.groupValues[2]
                return MessageArtifact.Reference(
                    reference = reference,
                    encodedFragment = url.encodedFragment?.takeIf { it.isNotEmpty() },
                    canonicalLink = "/artifacts/$reference",
                    identityKey = "/artifacts/$hash",
                    kind = fileArtifactKind("", reference),
                    defaultTitle = reference,
                )
            }
            return null
        }
    }

    // 2. Authenticated Web file upload: /api/web/file-url?file_id=<id>[&filename=<name>]
    if (path == ApiHeaders.CHAT_UPLOADED_FILE_PATH && sameAppOrApi) {
        val searchUrl = url.withFormQuerySpaces()
        val fileId = searchUrl.queryParameter("file_id")?.takeIf { it.isNotBlank() } ?: return null
        val filename = searchUrl.queryParameter("filename")?.takeIf { it.isNotBlank() }
        val displayName = filename ?: "File"
        val identity = authenticatedFileIdentity(fileId)
        val canonical =
            if (filename != null) "$identity&filename=${urlEncode(filename)}" else identity
        return MessageArtifact.AuthenticatedFile(
            fileId = fileId,
            filename = filename,
            canonicalLink = canonical,
            identityKey = identity,
            kind = fileArtifactKind(FALLBACK_BINARY_MIME_TYPE, displayName),
            defaultTitle = displayName,
        )
    }

    // 3. Published direct files (short origins, CDN hosts, legacy /f/ and /artifacts/ paths)
    val host = url.host.lowercase(Locale.ROOT)
    val isLegacyPath = legacyPlatformFilePath.matches(path)
    val isShortArtifactPath = shortArtifactFilePath.matches(path)
    val isShortOrigin = url.isHttps && url.port == 443 && host in artifactDeliveryHosts
    val isShortPublication = shortPublicationFilePath.matches(path)
    val isTrustedFileHost =
        TrustedPlatformUrls.isTrustedPlatformOrigin(url, webOrigin, apiOrigin) ||
            (url.isHttps && url.port == 443 && host in platformFileCdnHosts)
    if (
        (isLegacyPath && (!explicitOrigin || (url.isHttps && isTrustedFileHost))) ||
            (isShortArtifactPath &&
                explicitOrigin &&
                url.isHttps &&
                url.query == null &&
                isTrustedFileHost) ||
            (isShortOrigin && isShortPublication)
    ) {
        val publishedUrl =
            if (isLegacyPath) normalizedLegacyArtifactUrl(url, webOrigin) ?: return null else url
        val filename = publishedUrl.pathSegments.lastOrNull()?.takeIf { it.isNotBlank() } ?: "file"
        val contentType =
            OfficialArtifactPreviews.explicitContentTypes[value]
                ?: OfficialArtifactPreviews.explicitContentTypes[publishedUrl.toString()]
        return MessageArtifact.PublishedFile(
            url = publishedUrl,
            filename = filename,
            contentType = contentType,
            canonicalLink = publishedUrl.toString(),
            identityKey = publishedUrl.withoutFragmentString(),
            kind = fileArtifactKind(contentType.orEmpty(), filename),
            defaultTitle = filename,
        )
    }

    val exact = if (explicitOrigin && url.isHttps) url.toString() else null
    val exactWithoutRootSlash =
        if (exact != null && path == "/" && url.query == null && url.fragment == null) {
            exact.removeSuffix("/")
        } else {
            exact
        }

    // 4. Exact official template & welcome-thread media allowlist (never prefix-matched)
    if (
        exact != null &&
            (exact in OfficialArtifactPreviews.mediaUrls ||
                exactWithoutRootSlash in OfficialArtifactPreviews.mediaUrls)
    ) {
        val filename = url.pathSegments.lastOrNull()?.takeIf { it.isNotBlank() } ?: "file"
        val contentType =
            OfficialArtifactPreviews.explicitContentTypes[exact]
                ?: OfficialArtifactPreviews.explicitContentTypes[exactWithoutRootSlash]
        return MessageArtifact.PublishedFile(
            url = url,
            filename = filename,
            contentType = contentType,
            canonicalLink = exact,
            identityKey = url.withoutFragmentString(),
            kind = fileArtifactKind(contentType.orEmpty(), filename),
            defaultTitle = filename,
        )
    }

    // 5. Hosted & published artifact sites (*.okou.app, *.sites.vm0.io on prod; *.sites.vm7.io on
    // preview)
    if (explicitOrigin && url.isHttps && url.port == 443 && host != PreviewFileHost) {
        val domains =
            if (TrustedPlatformUrls.isProductionOrigin(webOrigin)) {
                listOf(ProductionSiteDomain, LegacySiteDomain)
            } else {
                listOf(PreviewSiteDomain)
            }
        val domain = domains.firstOrNull { host.endsWith(".$it") }
        if (domain != null) {
            val slug = host.removeSuffix(".$domain")
            if (!hostedSiteSlugPattern.matches(slug)) return null
            if (!isEditableHostedSiteUrl(url, webOrigin)) {
                val identity = url.withoutFragmentString()
                return MessageArtifact.PublishedSite(
                    url = url,
                    coverUrl = null,
                    canonicalLink = url.toString(),
                    identityKey = identity,
                    defaultTitle = url.host,
                )
            }
            val rootUrl = url.newBuilder().encodedPath("/").query(null).fragment(null).build()
            return MessageArtifact.HostedSite(
                url = url,
                rootUrl = rootUrl,
                canonicalLink = rootUrl.toString(),
                defaultTitle = rootUrl.host,
            )
        }
    }

    // 6. Exact official template & welcome-thread website allowlist (static embeds and non-prod
    // okou.app welcome publications, never prefix-matched)
    if (
        exact != null &&
            (exact in OfficialArtifactPreviews.websiteUrls ||
                exactWithoutRootSlash in OfficialArtifactPreviews.websiteUrls)
    ) {
        val identity = url.withoutFragmentString()
        val coverUrl = OfficialArtifactPreviews.welcomeSiteCoverUrls[identity]
        val title = url.pathSegments.lastOrNull()?.takeIf { it.isNotBlank() } ?: url.host
        return MessageArtifact.PublishedSite(
            url = url,
            coverUrl = coverUrl,
            canonicalLink = exact,
            identityKey = identity,
            defaultTitle = title,
        )
    }

    return null
}

private fun isValidCanonicalArtifactHash(hash: String): Boolean {
    if (hash.length == 10) return true
    if (hash.length != 32 || hash == allZeroHash || hash == allFHash) return false
    return hash[12] in '1'..'8' && hash[16] in "89ab"
}

// Historical persisted messages may still reference legacy `/f/<user>/<dir>/<file>` or
// `/artifacts/<user>/<dir>/<file>` paths on platform hosts (mirrors Web `parse-body-blocks.ts`).
// Surface: historical messages -> new Android client. Remove together with Web once those
// historical URLs are migrated or retired.
private fun normalizedLegacyArtifactUrl(url: HttpUrl, webOrigin: String): HttpUrl? {
    val segments = url.encodedPath.trimStart('/').split('/')
    if (segments.size != 4) return null
    val prefix = segments[0]
    val user = segments[1]
    val storageUser =
        if (user == "user" || user.startsWith("user_") || user.startsWith("user-")) user
        else "user_$user"
    val pathUser = if (prefix == "f") storageUser else user
    val existingHost = url.host.lowercase(Locale.ROOT)
    val cdnHost =
        if (existingHost in platformFileCdnHosts) existingHost
        else if (TrustedPlatformUrls.isProductionOrigin(webOrigin)) "cdn.vm0.io" else "cdn.vm7.io"
    val encodedPath = "/artifacts/$pathUser/${segments[2]}/${segments[3]}"
    return HttpUrl.Builder()
        .scheme("https")
        .host(cdnHost)
        .encodedPath(encodedPath)
        .apply { url.fragment?.let(::fragment) }
        .build()
}

const val MAX_SAVED_ARTIFACT_LINK_CHARS = 512

fun String.isInMemoryOnlyArtifactLink(): Boolean {
    if (
        parsePreviewTarget(this) is PreviewTarget.ExternalMedia ||
            length > MAX_SAVED_ARTIFACT_LINK_CHARS
    ) {
        return true
    }
    val host = toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT) ?: return false
    return publishedSiteSlugPrefixes.any { prefix -> host.startsWith(prefix) }
}

private fun HttpUrl.withoutFragmentString(): String =
    if (fragment == null) toString() else newBuilder().fragment(null).build().toString()

internal fun authenticatedFileIdentity(fileId: String): String =
    "${ApiHeaders.CHAT_UPLOADED_FILE_PATH}?file_id=${urlEncode(fileId)}"

private fun urlEncode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
