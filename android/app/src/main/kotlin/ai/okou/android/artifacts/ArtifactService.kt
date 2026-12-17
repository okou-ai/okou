package ai.okou.android.artifacts

import ai.okou.android.BuildConfig
import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.SignedTransferHttpException
import ai.okou.android.api.generated.ArtifactCatalogArtifactsItemVariant1
import ai.okou.android.api.generated.ArtifactCatalogArtifactsItemVariant2
import ai.okou.android.api.generated.ArtifactCatalogArtifactsItemVariant2Kind
import ai.okou.android.api.generated.ArtifactCatalogQuery
import ai.okou.android.api.generated.ArtifactCatalogQueryKind
import ai.okou.android.api.generated.ArtifactDetail
import ai.okou.android.api.generated.ArtifactDetailVariant1
import ai.okou.android.api.generated.ArtifactDetailVariant2
import ai.okou.android.api.generated.ArtifactDetailVariant3
import ai.okou.android.api.generated.ArtifactDetailVariant4
import ai.okou.android.api.generated.ArtifactDetailVariant5
import ai.okou.android.api.generated.ArtifactDetailVariant6
import ai.okou.android.api.generated.ArtifactDownloadVariant1
import ai.okou.android.api.generated.ArtifactReferenceTargetKind
import ai.okou.android.api.generated.RelatedCommunicatingChatsItemsItemStatus
import ai.okou.android.api.generated.RelatedCreatedChatsItemsItemStatus
import ai.okou.android.api.imageVersion
import ai.okou.android.api.isTransientApiFailure
import ai.okou.android.api.withoutImageSignature
import ai.okou.android.chat.ArtifactMarkdownDocument
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ConversationLink
import ai.okou.android.chat.TrustedPlatformUrls
import ai.okou.android.chat.chatTime
import ai.okou.android.chat.markdownTimeFormat
import ai.okou.android.workflows.workflowDisplayTitle
import android.content.Context
import android.graphics.Bitmap
import android.webkit.MimeTypeMap
import coil3.memory.MemoryCache
import java.io.File
import java.io.OutputStream
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal enum class ArtifactFilter(val kind: ArtifactCatalogQueryKind?) {
    All(null),
    Files(kind = ArtifactCatalogQueryKind.FILE),
    Websites(kind = ArtifactCatalogQueryKind.HOSTED_SITE),
    Images(kind = ArtifactCatalogQueryKind.IMAGE),
    Presentations(kind = ArtifactCatalogQueryKind.PRESENTATION),
}

internal data class ArtifactQuery(
    val filter: ArtifactFilter = ArtifactFilter.All,
    val keyword: String = "",
    val chatThreadId: String? = null,
)

internal data class ArtifactItem(
    val id: String,
    val title: String,
    val kind: ArtifactKind,
    val createdAt: Long?,
    val thumbnail: String? = null,
    val updatedAt: String? = null,
) {
    val catalogImageIdentity: String?
        get() = updatedAt?.let { "$id@$it" }
}

internal data class ArtifactPage(val items: List<ArtifactItem>, val nextCursor: String?)

internal class ArtifactThumbnailRead(
    val originalVersion: String?,
    val image: ArtifactContent.Image? = null,
)

internal val Exception.artifactHttpStatus: Int?
    get() =
        when (this) {
            is ApiFailure.Http -> status
            is SignedTransferHttpException -> status
            else -> null
        }

private val Exception.forbiddenOrMissing: Boolean
    get() = artifactHttpStatus.let { it == 403 || it == 404 }

internal data class HostedArtifactPreviewDetails(
    val url: HttpUrl,
    val coverUrl: String?,
    val expiresAt: String? = null,
)

internal data class ArtifactSave(
    val reference: String,
    val filename: String,
    val contentType: String,
)

internal class ChatAttachmentAccessLost(val rejection: ApiFailure.Http) : Exception(rejection)

internal class InlineCoverTemporarilyUnavailable(
    val originalGrant: InlineImageGrant,
    cause: ApiFailure,
) : Exception(cause)

internal data class ArtifactInfo(
    val item: ArtifactItem,
    val sourceChatId: String?,
    val resource: ArtifactResource,
    val browserUrl: HttpUrl? = null,
    val resolvedAccess: ArtifactAccess? = null,
    val linkSource: ArtifactLinkSource? = null,
) {
    val thumbnailUrl: String?
        get() = item.thumbnail ?: (resource as? ArtifactResource.File)?.cover

    val mediaFileId: String?
        get() =
            if (
                item.kind == ArtifactKind.Image ||
                    item.kind == ArtifactKind.Pdf ||
                    item.kind == ArtifactKind.Zip
            )
                resolvedAccess?.fileId ?: (resource as? ArtifactResource.File)?.fileId
            else null
}

internal sealed interface ArtifactResource {
    data class File(
        val url: String,
        val name: String,
        val type: String,
        val cover: String?,
        val fileId: String? = null,
        val sizeBytes: Long? = null,
    ) : ArtifactResource

    data class Site(val url: HttpUrl) : ArtifactResource

    data class ResolvedHtml(val url: HttpUrl) : ArtifactResource

    data object Unsupported : ArtifactResource
}

internal sealed interface ArtifactContent {
    data class Text(
        val text: String,
        val markdown: ArtifactMarkdownDocument? = null,
        val structured: ArtifactStructuredText? = null,
    ) : ArtifactContent

    data class Image(val bitmap: Bitmap, val memoryKey: MemoryCache.Key? = null) : ArtifactContent

    data class PreparedImage(val bitmap: Bitmap?) : ArtifactContent

    data class OriginalImage(
        val source: ArtifactImageFile,
        val fallback: Bitmap? = null,
        val prepared: Boolean = false,
    ) : ArtifactContent

    data object PreparedPdf : ArtifactContent

    data object LocalPdf : ArtifactContent

    data class Pdf(val source: ArtifactPdfFile, val prepared: Boolean = false) : ArtifactContent

    data object PreparedZip : ArtifactContent

    data class LocalZip(val file: java.io.File, val index: ZipArchiveIndex) : ArtifactContent

    data class Zip(
        val source: ArtifactZipFile,
        val index: ZipArchiveIndex,
        val prepared: Boolean = false,
    ) : ArtifactContent

    data object ZipEmpty : ArtifactContent

    data object ZipOversized : ArtifactContent

    data object ZipTooManyEntries : ArtifactContent

    data object ZipInvalid : ArtifactContent

    data class WebsiteCover(val image: Image?) : ArtifactContent {
        val bitmap: Bitmap?
            get() = image?.bitmap
    }

    // A successful authorization can return the same URL as the previous read.
    class HostedPresentation(val url: HttpUrl, val remainingRetries: Int) : ArtifactContent {
        val presentation: ai.okou.android.artifacts.HostedPresentation =
            ai.okou.android.artifacts.HostedPresentation(url, remainingRetries)
    }

    // A fresh authorization can reuse a cached media URL.
    class Media(
        val url: HttpUrl,
        val video: Boolean,
        val cacheKey: String = imageVersion("url", url),
        val posterUrl: String? = null,
    ) : ArtifactContent {
        val stream: MediaStream = MediaStream(url, video, cacheKey, posterUrl)
    }

    data object Unsupported : ArtifactContent
}

internal val ArtifactContent.previewBitmap: Bitmap?
    get() =
        when (this) {
            is ArtifactContent.Image -> bitmap
            is ArtifactContent.PreparedImage -> bitmap
            is ArtifactContent.OriginalImage -> fallback
            else -> null
        }

internal data class ArtifactAccess(
    val url: HttpUrl?,
    val type: String,
    val name: String,
    val save: ArtifactSave? = null,
    val previewOnly: Boolean = false,
    val linkSource: ArtifactLinkSource.File? = null,
    val fileId: String? = null,
    val version: String? = if (fileId != null && url != null) imageVersion(fileId, url) else null,
    // Set only for immutable /api/web/file-url uploads; live /artifacts references follow edits
    // while keeping the original target.id.
    val uploadedImageCacheKey: String? = null,
    val sizeBytes: Long? = null,
) {
    fun pointsToSameImage(previous: ArtifactAccess?): Boolean {
        if (url == null || previous?.url == null) return false
        return if (version != null || previous.version != null) version == previous.version
        else url == previous.url
    }

    val isRasterImage: Boolean
        get() {
            val mime = artifactFileType(type, name.fileExtension())
            return url != null && mime.startsWith("image/") && mime != "image/svg+xml"
        }

    val isPdf: Boolean
        get() = url != null && artifactFileType(type, name.fileExtension()) == "application/pdf"

    val isZip: Boolean
        get() = url != null && isZipFile(type, name)
}

class ArtifactService
internal constructor(
    private val api: ApiClient,
    private val transfers: SignedTransferClient,
    private val apiOrigin: String,
    private val context: () -> Context,
) {
    internal val links = ArtifactLinkAccess(api)
    internal val images = ArtifactImageFiles(context, transfers)
    internal val pdfs = ArtifactPdfFiles(context, transfers)
    internal val zips = ArtifactZipFiles(context, transfers)

    internal fun createZipExtractDir(layerId: Long): File =
        (context().applicationContext as ArtifactMediaHost).createZipExtractDir(layerId)

    // Only visuals uploaded in this session may render before server authorization confirms access.
    private val sessionUploadedVisuals = linkedMapOf<String, String>()

    private val usesProductionImageTransforms =
        listOf(apiOrigin, BuildConfig.WEB_ORIGIN).any {
            it.toHttpUrlOrNull()?.host == "app.okou.ai"
        }

    internal suspend fun relatedChats(
        threadId: String,
        communicating: Boolean,
    ): List<RelatedChatResource> =
        if (communicating) {
            api.relatedCommunicatingChats(threadId).items.map {
                RelatedChatResource(
                    it.threadId,
                    it.title,
                    it.lastMessageAt,
                    it.status != RelatedCommunicatingChatsItemsItemStatus.UNAVAILABLE,
                )
            }
        } else {
            api.relatedCreatedChats(threadId).items.map {
                RelatedChatResource(
                    it.threadId,
                    it.title,
                    it.createdAt,
                    it.status != RelatedCreatedChatsItemsItemStatus.UNAVAILABLE,
                )
            }
        }

    internal suspend fun relatedWorkflows(ids: Set<String>): List<WorkflowResource> =
        api.workflows().mapNotNull {
            if (it.id in ids && it.official == null)
                WorkflowResource(it.id, workflowDisplayTitle(it.name, it.displayName))
            else null
        }

    internal suspend fun page(
        query: ArtifactQuery,
        cursor: String?,
        limit: Int = 40,
    ): ArtifactPage {
        val page =
            api.artifactCatalog(
                ArtifactCatalogQuery(
                    limit = limit.toLong(),
                    chatThreadId = query.chatThreadId,
                    kind = query.filter.kind,
                    keyword = query.keyword.ifBlank { null },
                    cursor = cursor,
                ),
            )
        if (page.nextCursor != null && (page.nextCursor == cursor || page.artifacts.isEmpty())) {
            throw ApiFailure.IncompatibleResponse()
        }
        return withContext(Dispatchers.Default) {
            ArtifactPage(
                page.artifacts.map { item ->
                    when (item) {
                        is ArtifactCatalogArtifactsItemVariant1 ->
                            ArtifactItem(
                                item.id,
                                item.title,
                                ArtifactKind.SharedConversation,
                                parseArtifactTimestamp(item.createdAt),
                                item.thumbnail?.url,
                                item.updatedAt,
                            )
                        is ArtifactCatalogArtifactsItemVariant2 ->
                            ArtifactItem(
                                item.id,
                                item.title,
                                when (item.kind) {
                                    ArtifactCatalogArtifactsItemVariant2Kind.FILE ->
                                        ArtifactKind.File
                                    ArtifactCatalogArtifactsItemVariant2Kind.HOSTED_SITE ->
                                        ArtifactKind.Website
                                    ArtifactCatalogArtifactsItemVariant2Kind.IMAGE ->
                                        ArtifactKind.Image
                                    ArtifactCatalogArtifactsItemVariant2Kind.PRESENTATION ->
                                        ArtifactKind.Presentation
                                    ArtifactCatalogArtifactsItemVariant2Kind.AVATAR ->
                                        ArtifactKind.Avatar
                                },
                                parseArtifactTimestamp(item.createdAt),
                                item.thumbnail?.url,
                                item.updatedAt,
                            )
                    }
                },
                page.nextCursor,
            )
        }
    }

    internal fun parseArtifact(id: String): MessageArtifact? =
        parseMessageArtifact(id, BuildConfig.WEB_ORIGIN, apiOrigin)

    internal fun parseArtifact(link: ConversationLink.Web): MessageArtifact? =
        if (link.hasParentTraversal) null else parseArtifact(link.url.toString())

    internal suspend fun info(id: String): ArtifactInfo =
        when (val target = parsePreviewTarget(id, ::parseArtifact)) {
            is PreviewTarget.ExternalMedia -> externalImageInfo(target)
            is PreviewTarget.ChatAttachment -> {
                val file = target.attachment
                val grant = resolveChatUpload(file)
                val kind = target.kind
                val saveType = artifactFileType(file.contentType, file.filename.fileExtension())
                val access =
                    ArtifactAccess(
                        artifactHttpsUrl(grant.url),
                        file.contentType,
                        file.filename,
                        save = ArtifactSave(id, file.filename, saveType),
                        fileId = file.id,
                        uploadedImageCacheKey = uploadedAttachmentImageKey(file.id),
                        sizeBytes = file.size,
                    )
                ArtifactInfo(
                    ArtifactItem(id, file.filename, kind, null),
                    null,
                    ArtifactResource.File(
                        id,
                        file.filename,
                        file.contentType,
                        grant.previewImageUrl,
                        sizeBytes = file.size,
                    ),
                    resolvedAccess = access,
                )
            }
            is PreviewTarget.MessageLink ->
                when (val artifact = target.artifact) {
                    is MessageArtifact.Reference -> {
                        val resolved = api.resolveArtifactReference(artifact.reference)
                        if (resolved.target.kind == ArtifactReferenceTargetKind.HTML) {
                            val baseUrl =
                                artifactHttpsUrl(resolved.url)
                                    ?: throw ApiFailure.IncompatibleResponse()
                            val url =
                                if (artifact.encodedFragment != null) {
                                    baseUrl
                                        .newBuilder()
                                        .encodedFragment(artifact.encodedFragment)
                                        .build()
                                } else baseUrl
                            ArtifactInfo(
                                ArtifactItem(
                                    id,
                                    resolved.filename,
                                    ArtifactKind.Website,
                                    null,
                                    resolved.previewImageUrl,
                                ),
                                null,
                                ArtifactResource.ResolvedHtml(url),
                                browserUrl = url,
                                linkSource =
                                    if (resolved.sharedThreadSnapshot == null)
                                        ArtifactLinkSource.LegacyDeployment(resolved.target.id)
                                    else null,
                            )
                        } else {
                            val file =
                                ArtifactResource.File(
                                    artifact.canonicalLink,
                                    resolved.filename,
                                    resolved.contentType,
                                    resolved.previewImageUrl,
                                )
                            val access = resolvedFileAccess(artifact.reference, file, resolved)
                            ArtifactInfo(
                                ArtifactItem(
                                    id,
                                    resolved.filename,
                                    fileArtifactKind(resolved.contentType, resolved.filename),
                                    null,
                                ),
                                null,
                                file,
                                resolvedAccess = access,
                            )
                        }
                    }
                    is MessageArtifact.AuthenticatedFile -> {
                        val grant =
                            resolveChatUpload(
                                ChatAttachmentReference(
                                    artifact.fileId,
                                    artifact.defaultTitle,
                                    "application/octet-stream",
                                ),
                            )
                        val previewUrl = artifactHttpsUrl(grant.url)
                        val filename =
                            artifact.filenameWithExtension
                                ?: grant.publicUrl?.let(::artifactHttpsUrl)?.filenameWithExtension()
                                ?: previewUrl?.filenameWithExtension()
                                ?: artifact.defaultTitle
                        val displayName = artifact.filename ?: filename
                        val contentType =
                            artifactFileType("application/octet-stream", filename.fileExtension())
                        val kind = fileArtifactKind(contentType, filename)
                        val access =
                            ArtifactAccess(
                                previewUrl,
                                contentType,
                                filename,
                                save =
                                    ArtifactSave(
                                        artifact.canonicalLink,
                                        displayName,
                                        contentType,
                                    ),
                                fileId = artifact.fileId,
                                uploadedImageCacheKey = uploadedAttachmentImageKey(artifact.fileId),
                            )
                        ArtifactInfo(
                            ArtifactItem(id, displayName, kind, null),
                            null,
                            ArtifactResource.File(
                                artifact.canonicalLink,
                                filename,
                                contentType,
                                grant.previewImageUrl,
                                artifact.fileId,
                            ),
                            resolvedAccess = access,
                        )
                    }
                    is MessageArtifact.PublishedFile -> publishedFileInfo(id, artifact)
                    is MessageArtifact.PublishedSite -> publishedSiteInfo(id, artifact)
                    is MessageArtifact.HostedSite -> messageSiteInfo(id, artifact)
                }
            is PreviewTarget.Artifact ->
                api.artifactDetail(id).toInfo().also {
                    if (it.item.id != id) throw ApiFailure.IncompatibleResponse()
                }
        }

    internal suspend fun fileAccess(
        file: ArtifactResource.File,
        item: ArtifactItem,
    ): ArtifactAccess {
        val reference = artifactReference(file.url)
        if (reference == null) {
            val url = artifactHttpsUrl(file.url)
            return ArtifactAccess(
                url,
                file.type,
                file.name,
                fileId = file.fileId,
                version =
                    (item.catalogImageIdentity ?: file.fileId)?.let { identity ->
                        url?.let { imageVersion(identity, it) }
                    },
                sizeBytes = file.sizeBytes,
            )
        }
        val resolved = api.resolveArtifactReference(reference)
        return resolvedFileAccess(reference, file, resolved)
    }

    private fun resolvedFileAccess(
        reference: String,
        file: ArtifactResource.File,
        resolved: ai.okou.android.api.generated.ArtifactReference,
    ): ArtifactAccess {
        if (resolved.target.kind != ArtifactReferenceTargetKind.FILE) {
            return ArtifactAccess(null, file.type, file.name)
        }
        val saveType = artifactFileType(resolved.contentType, resolved.filename.fileExtension())
        return ArtifactAccess(
            artifactHttpsUrl(resolved.url),
            resolved.contentType,
            resolved.filename,
            save =
                if (resolved.downloadAllowed == false) null
                else ArtifactSave(reference, resolved.filename, saveType),
            previewOnly = resolved.downloadAllowed == false,
            linkSource =
                if (resolved.sharedThreadSnapshot == null)
                    resolved.artifactId?.let(ArtifactLinkSource::File)
                else null,
            fileId = resolved.target.id,
            sizeBytes = file.sizeBytes,
        )
    }

    private fun rememberSessionUploadedVisual(fileId: String, cacheKey: String) {
        val evicted =
            synchronized(sessionUploadedVisuals) {
                sessionUploadedVisuals.remove(fileId)
                sessionUploadedVisuals[fileId] = cacheKey
                if (sessionUploadedVisuals.size > MAX_SESSION_UPLOADED_VISUALS) {
                    sessionUploadedVisuals.remove(sessionUploadedVisuals.keys.first())
                } else null
            }
        if (evicted != null) images.removeMemoryPreview(evicted)
    }

    internal suspend fun cacheUploadedVisual(reference: ChatAttachmentReference, file: File) {
        val cacheKey =
            when (fileArtifactKind(reference.contentType, reference.filename)) {
                ArtifactKind.Image -> {
                    val key = uploadedAttachmentImageKey(reference.id)
                    val retained = images.retainLocalFile(key, file)
                    key.takeIf {
                        retained || images.cachedBitmap(images.uploadedPreviewKey(it)) != null
                    }
                }
                ArtifactKind.Video -> {
                    val key = uploadedAttachmentVideoPosterKey(reference.id)
                    val retained = images.retainLocalVideoPoster(key, file)
                    key.takeIf {
                        retained || images.cachedBitmap(images.uploadedPreviewKey(it)) != null
                    }
                }
                else -> null
            } ?: return
        rememberSessionUploadedVisual(reference.id, cacheKey)
    }

    private fun sessionUploadedVisualKey(source: String): String? {
        val file =
            (parsePreviewTarget(source, ::parseArtifact) as? PreviewTarget.ChatAttachment)
                ?.attachment ?: return null
        return synchronized(sessionUploadedVisuals) { sessionUploadedVisuals[file.id] }
    }

    internal fun uploadedPreviewMemoryKey(source: String): MemoryCache.Key? =
        sessionUploadedVisualKey(source)?.let(images::uploadedPreviewKey)

    internal fun forgetUploadedVisual(source: String): String? {
        val fileId =
            when (val target = parsePreviewTarget(source, ::parseArtifact)) {
                is PreviewTarget.ChatAttachment -> target.attachment.id
                is PreviewTarget.MessageLink ->
                    (target.artifact as? MessageArtifact.AuthenticatedFile)?.fileId
                is PreviewTarget.ExternalMedia,
                is PreviewTarget.Artifact -> null
            } ?: return null
        val removed =
            synchronized(sessionUploadedVisuals) { sessionUploadedVisuals.remove(fileId) }
                ?: return null
        images.removeMemoryPreview(removed)
        return removed
    }

    internal fun clearUploadedVisuals(): Set<String> {
        val keys =
            synchronized(sessionUploadedVisuals) {
                if (sessionUploadedVisuals.isEmpty()) return emptySet()
                val values = sessionUploadedVisuals.values.toSet()
                sessionUploadedVisuals.clear()
                values
            }
        keys.forEach(images::removeMemoryPreview)
        return keys
    }

    internal suspend fun readCachedUploadedVisual(
        source: String,
        width: Int,
        onCached: (MemoryCache.Key) -> Unit,
    ): Bitmap? {
        val cacheKey = sessionUploadedVisualKey(source) ?: return null
        return images.cachedBitmapFromDisk(cacheKey, cacheKey, width, onCached)
    }

    internal suspend fun fileContent(
        file: ArtifactResource.File,
        access: ArtifactAccess,
    ): ArtifactContent {
        val url = access.url ?: return ArtifactContent.Unsupported
        val extension = access.name.fileExtension()
        val type = artifactFileType(access.type, extension)
        val mediaKey = access.version ?: imageVersion("url", url)
        val poster = file.cover?.takeUnless { isOriginal(it, file.url, url) }
        val uploadedImageKey = access.uploadedImageCacheKey
        return when {
            type == "image/svg+xml" -> {
                val coverImage = poster?.let {
                    try {
                        resolveCover(it, url, access.version)?.let { cover ->
                            readImage(cover, 1440)
                        }
                    } catch (error: Exception) {
                        if (!error.forbiddenOrMissing) throw error
                        null
                    }
                }
                coverImage
                    ?: readImage(ImageDelivery(url, access.version, uploadedImageKey), 1440)
                    ?: ArtifactContent.Unsupported
            }
            type.startsWith("image/") ->
                readImage(ImageDelivery(url, access.version, uploadedImageKey), 1440)
                    ?: ArtifactContent.Unsupported
            type.startsWith("video/") ->
                ArtifactContent.Media(url, video = true, cacheKey = mediaKey, posterUrl = poster)
            type.startsWith("audio/") ->
                ArtifactContent.Media(url, video = false, cacheKey = mediaKey)
            isPreviewableDocument(type, access.name) -> {
                val text =
                    transfers
                        .download(url, MAX_TEXT_BYTES)
                        .toString(Charsets.UTF_8)
                        .removePrefix("\uFEFF")
                val format = artifactDocumentFormat(type, access.name)
                val document =
                    if (format == ArtifactDocumentFormat.Markdown) {
                        withContext(Dispatchers.Default) {
                            ArtifactMarkdownDocument(text) { markdownTimeFormat(context()) }
                        }
                    } else null
                val structured =
                    if (document == null && format != ArtifactDocumentFormat.PlainText) {
                        withContext(Dispatchers.Default) {
                            parseArtifactStructuredText(format, text)
                        }
                    } else null
                ArtifactContent.Text(text, document, structured)
            }
            else -> thumbnail(file.cover, 1440)?.image ?: ArtifactContent.Unsupported
        }
    }

    internal suspend fun sitePreview(site: ArtifactResource.Site): HostedArtifactPreviewDetails {
        val url = site.url
        val preview = api.artifactSitePreview(url.host.substringBefore('.'), url.host)
        val previewUrl = artifactHttpsUrl(preview.url) ?: throw ApiFailure.IncompatibleResponse()
        return HostedArtifactPreviewDetails(previewUrl, preview.previewImageUrl, preview.expiresAt)
    }

    internal suspend fun thumbnail(
        value: String?,
        edge: Int = 120,
        item: ArtifactItem? = null,
        onOriginalVersion: (String?) -> Unit = {},
    ): ArtifactThumbnailRead? {
        if (value == null) return null
        val reference = artifactReference(value)?.let { api.resolveArtifactReference(it) }
        val url = artifactHttpsUrl(reference?.url ?: value) ?: return null
        val version =
            (reference?.target?.id ?: item?.catalogImageIdentity)?.let { imageVersion(it, url) }
        onOriginalVersion(version)
        // A catalog row can already point to a separate file. Use that file's granted bytes.
        val poster =
            reference
                ?.takeIf {
                    it.target.kind == ArtifactReferenceTargetKind.HTML ||
                        (item != null && it.artifactId == item.id)
                }
                ?.previewImageUrl
                ?.takeUnless { isOriginal(it, value, url) }
        if (poster != null) {
            try {
                resolveCover(poster, url, version)?.let {
                    return ArtifactThumbnailRead(version, readImage(it, edge))
                }
            } catch (error: Exception) {
                if (error.forbiddenOrMissing) return ArtifactThumbnailRead(version)
                throw error
            }
        }
        val resolvedType = reference?.let {
            artifactFileType(it.contentType, it.filename.fileExtension())
        }
        if (
            resolvedType?.startsWith("video/") == true ||
                resolvedType?.startsWith("audio/") == true ||
                resolvedType == "application/pdf" ||
                (resolvedType != null && isZipMimeType(resolvedType)) ||
                externalVideoMimeType(url) != null ||
                url.pathSegments.lastOrNull()?.fileExtension() == "pdf" ||
                url.pathSegments.lastOrNull()?.fileExtension() == "zip"
        ) {
            return ArtifactThumbnailRead(version)
        }
        return ArtifactThumbnailRead(version, readImage(ImageDelivery(url, version), edge))
    }

    private suspend fun readImage(
        delivery: ImageDelivery,
        edge: Int,
    ): ArtifactContent.Image? {
        var key: MemoryCache.Key? = null
        return images
            .bitmap(
                delivery.url,
                delivery.version,
                edge,
                fallbackCacheKey = delivery.fallbackCacheKey,
            ) {
                key = it
            }
            ?.let { ArtifactContent.Image(it, key) }
    }

    internal fun independentThumbnailUrl(info: ArtifactInfo?, original: HttpUrl?): String? {
        val file = info?.resource as? ArtifactResource.File ?: return null
        return listOfNotNull(info.item.thumbnail, file.cover).firstOrNull {
            !isOriginal(it, file.url, original)
        }
    }

    private fun isOriginal(candidate: String, source: String, original: HttpUrl?): Boolean {
        if (candidate == source) return true
        val reference = artifactReference(candidate)
        if (reference != null) return reference == artifactReference(source)
        val url = original ?: artifactHttpsUrl(source) ?: return false
        return artifactHttpsUrl(candidate)?.withoutImageSignature() == url.withoutImageSignature()
    }

    private data class ImageDelivery(
        val url: HttpUrl,
        val version: String?,
        val fallbackCacheKey: String? = null,
    )

    /** A dedicated cover can itself be a private artifact. Read the bytes granted for that file. */
    private suspend fun resolveCover(
        value: String,
        original: HttpUrl,
        owner: String?,
    ): ImageDelivery? {
        val grant = artifactReference(value)?.let { api.resolveArtifactReference(it) }
        if (grant != null && grant.target.kind != ArtifactReferenceTargetKind.FILE) return null
        val url = artifactHttpsUrl(grant?.url ?: value) ?: return null
        if (url.withoutImageSignature() == original.withoutImageSignature()) return null
        val version =
            grant?.let { imageVersion(it.target.id, url) }
                ?: owner?.let { thumbnailVersion(it, url) }
        return ImageDelivery(url, version)
    }

    private fun thumbnailVersion(original: String, poster: HttpUrl) =
        "$original/${imageVersion("thumbnail", poster)}"

    internal suspend fun readInlineImage(
        source: String,
        width: Int,
        onAuthorized: (InlineImageGrant) -> Unit,
        onCached: (MemoryCache.Key) -> Unit,
    ): Bitmap? {
        val target = parsePreviewTarget(source, ::parseArtifact)
        if (target is PreviewTarget.ExternalMedia) {
            val info = externalImageInfo(target)
            val url = checkNotNull(info.resolvedAccess?.url)
            if (info.item.kind.isVideoKind) {
                onAuthorized(
                    InlineImageGrant(
                        source,
                        info.item.title,
                        info.resolvedAccess.version,
                        isVideo = true,
                    ),
                )
                return null
            }
            val resized = url.inlineThumbnail(width, info.resolvedAccess.type)
            val deliveryVersion =
                info.resolvedAccess.version?.let {
                    if (resized != null) "$it/thumb/$width" else it
                }
            val bitmap =
                images.bitmap(resized ?: url, deliveryVersion, width, onCached = onCached)
                    ?: throw ApiFailure.IncompatibleResponse()
            onAuthorized(InlineImageGrant(source, info.item.title, info.resolvedAccess.version))
            return bitmap
        }
        val image = authorizeInlineImage(target)
        onAuthorized(image.grant)
        return image.loadThumbnail(width, onCached)
    }

    private class AuthorizedInlineImage(
        val grant: InlineImageGrant,
        val loadThumbnail: suspend (Int, (MemoryCache.Key) -> Unit) -> Bitmap?,
    )

    private suspend fun authorizeInlineImage(target: PreviewTarget): AuthorizedInlineImage {
        val source = target.rawId
        val attachment = (target as? PreviewTarget.ChatAttachment)?.attachment
        val authenticatedFile =
            (target as? PreviewTarget.MessageLink)?.artifact as? MessageArtifact.AuthenticatedFile
        val id =
            when (target) {
                is PreviewTarget.ChatAttachment -> {
                    if (!target.isVisualChatAttachment) throw ApiFailure.IncompatibleResponse()
                    source
                }
                is PreviewTarget.MessageLink ->
                    when (val artifact = target.artifact) {
                        is MessageArtifact.AuthenticatedFile -> {
                            if (!artifact.mayRenderInlineMedia)
                                throw ApiFailure.IncompatibleResponse()
                            artifact.canonicalLink
                        }
                        is MessageArtifact.Reference -> "/artifacts/${artifact.reference}"
                        else -> throw ApiFailure.IncompatibleResponse()
                    }
                is PreviewTarget.ExternalMedia,
                is PreviewTarget.Artifact -> throw ApiFailure.IncompatibleResponse()
            }
        val info = info(id)
        val access = info.resolvedAccess ?: throw ApiFailure.IncompatibleResponse()
        val resolvedType = artifactFileType(access.type, access.name.fileExtension())
        val isImage = resolvedType.startsWith("image/")
        val isVideo = resolvedType.startsWith("video/")
        if (!isImage && !isVideo) throw ApiFailure.IncompatibleResponse()
        val original = access.url ?: throw ApiFailure.IncompatibleResponse()
        val version = checkNotNull(access.version)
        val displayName = authenticatedFile?.filename ?: access.name
        val originalGrant = InlineImageGrant(source, displayName, version, isVideo = isVideo)
        val cover =
            try {
                independentThumbnailUrl(info, original)?.let { resolveCover(it, original, version) }
            } catch (error: ApiFailure) {
                if (error is ApiFailure.Http && error.forbiddenOrMissing)
                    return AuthorizedInlineImage(originalGrant) { _, _ -> null }
                if (error.isTransientApiFailure())
                    throw InlineCoverTemporarilyUnavailable(originalGrant, error)
                throw error
            }
        val posterVersion = cover?.version?.substringAfterLast('/')
        val grant =
            posterVersion?.let { originalGrant.copy(version = "$version/$it") } ?: originalGrant
        val uploadedFileId = attachment?.id ?: authenticatedFile?.fileId
        val uploadedImageKey = uploadedFileId?.let(::uploadedAttachmentImageKey)
        val uploadedVideoPosterKey = uploadedFileId?.let(::uploadedAttachmentVideoPosterKey)
        return AuthorizedInlineImage(grant) { width, onCached ->
            if (cover != null) {
                val bitmap =
                    try {
                        images.bitmap(cover.url, cover.version, width, onCached = onCached)
                    } catch (error: SignedTransferHttpException) {
                        if (!error.forbiddenOrMissing) throw error
                        return@AuthorizedInlineImage null
                    }
                if (bitmap != null || (attachment == null && authenticatedFile == null) || isVideo)
                    return@AuthorizedInlineImage bitmap
            }
            if (isVideo) {
                return@AuthorizedInlineImage uploadedVideoPosterKey?.let { posterKey ->
                    images.cachedBitmapFromDisk(posterKey, version, width, onCached)
                }
            }
            val resized = original.inlineThumbnail(width, access.type)
            when {
                resized != null ->
                    images.bitmap(
                        resized,
                        "$version/thumb/$width",
                        width,
                        fallbackCacheKey = uploadedImageKey,
                        onCached = onCached,
                    )
                attachment != null || authenticatedFile != null ->
                    images.bitmap(
                        original,
                        version,
                        width,
                        fallbackCacheKey = uploadedImageKey,
                        onCached = onCached,
                    )
                else -> null
            }
        }
    }

    private fun publishedFileInfo(
        id: String,
        artifact: MessageArtifact.PublishedFile,
    ): ArtifactInfo {
        val resolvedType =
            artifactFileType(
                    artifact.contentType ?: "application/octet-stream",
                    artifact.filename.fileExtension(),
                )
                .ifEmpty { "application/octet-stream" }
        val access =
            ArtifactAccess(
                artifact.url,
                resolvedType,
                artifact.filename,
                save =
                    ArtifactSave(
                        artifact.canonicalLink,
                        artifact.filename,
                        resolvedType,
                    ),
                version = imageVersion("url", artifact.url),
            )
        return ArtifactInfo(
            ArtifactItem(id, artifact.filename, artifact.kind, null),
            null,
            ArtifactResource.File(
                artifact.url.toString(),
                artifact.filename,
                resolvedType,
                null,
            ),
            resolvedAccess = access,
        )
    }

    private fun externalImageInfo(target: PreviewTarget.ExternalMedia): ArtifactInfo {
        val id = target.rawId
        (parseArtifact(target.rawUrl) as? MessageArtifact.PublishedFile)?.let {
            return publishedFileInfo(id, it)
        }
        val url = target.url ?: throw ApiFailure.IncompatibleResponse()
        val filename = url.pathSegments.last().ifBlank { url.host }
        val videoType = target.videoMimeType
        val kind = target.kind
        val type = videoType ?: "image/*"
        return ArtifactInfo(
            ArtifactItem(id, filename, kind, null),
            null,
            ArtifactResource.File(url.toString(), filename, type, null),
            resolvedAccess =
                ArtifactAccess(
                    url,
                    type,
                    filename,
                    previewOnly = true,
                    version = if (videoType != null) imageVersion("url", url) else null,
                ),
        )
    }

    // These are the policy-checked delivery and signed R2 transform paths used by Web.
    internal fun HttpUrl.inlineThumbnail(width: Int, contentType: String): HttpUrl? {
        if (
            port != 443 ||
                contentType.substringBefore(';').trim().lowercase(Locale.ROOT) !in
                    thumbnailImageTypes
        )
            return null
        if (host in artifactDeliveryHosts && artifactDeliveryPath.matches(encodedPath)) {
            if (queryParameter("thumbnail") != null) return this
            val clampedWidth = width.coerceIn(1, 2048)
            val clampedHeight = (width * 9 / 10).coerceIn(1, 2048)
            return newBuilder()
                .setQueryParameter("thumbnail", "1")
                .setQueryParameter("width", clampedWidth.toString())
                .setQueryParameter("height", clampedHeight.toString())
                .setQueryParameter("fit", "scale-down")
                .setQueryParameter("quality", "85")
                .build()
        }
        val height = (width * 9 / 10).coerceAtLeast(1)
        val transform =
            "/cdn-cgi/image/width=$width,height=$height,fit=scale-down,format=auto,quality=85,metadata=none"
        if (
            host.endsWith(".r2.cloudflarestorage.com") && queryParameter("X-Amz-Signature") != null
        ) {
            val origin =
                if (usesProductionImageTransforms) "https://a.okou.io" else "https://cdn.vm7.io"
            return artifactHttpsUrl("$origin$transform/$this")
        }
        if (host !in artifactResizeHosts || encodedPath.startsWith("/cdn-cgi/image/")) return null
        return newBuilder().encodedPath("$transform$encodedPath").build()
    }

    internal suspend fun save(file: ArtifactSave, destination: () -> OutputStream) {
        val reference =
            when (val target = parsePreviewTarget(file.reference, ::parseArtifact)) {
                is PreviewTarget.ChatAttachment -> resolveChatUpload(target.attachment).downloadUrl
                is PreviewTarget.MessageLink ->
                    when (val artifact = target.artifact) {
                        is MessageArtifact.AuthenticatedFile ->
                            resolveChatUpload(
                                    ChatAttachmentReference(
                                        artifact.fileId,
                                        file.filename,
                                        file.contentType,
                                    ),
                                )
                                .downloadUrl
                        is MessageArtifact.PublishedFile -> artifact.url.toString()
                        else -> {
                            val grant =
                                api.artifactDownload(file.reference) as? ArtifactDownloadVariant1
                                    ?: throw ApiFailure.IncompatibleResponse()
                            grant.url
                        }
                    }
                is PreviewTarget.ExternalMedia,
                is PreviewTarget.Artifact -> {
                    val grant =
                        api.artifactDownload(file.reference) as? ArtifactDownloadVariant1
                            ?: throw ApiFailure.IncompatibleResponse()
                    grant.url
                }
            }
        val url = artifactHttpsUrl(reference) ?: throw ApiFailure.IncompatibleResponse()
        transfers.download(url) { source -> destination().use { output -> source.copyTo(output) } }
    }

    private suspend fun resolveChatUpload(file: ChatAttachmentReference) =
        try {
            api.resolveChatUpload(file.id)
        } catch (error: ApiFailure.Http) {
            val fullViewportMedia =
                fileArtifactKind(file.contentType, file.filename).let {
                    it == ArtifactKind.Image ||
                        it == ArtifactKind.Video ||
                        it == ArtifactKind.Pdf ||
                        it == ArtifactKind.Zip
                }
            if (fullViewportMedia && error.forbiddenOrMissing) throw ChatAttachmentAccessLost(error)
            throw error
        }

    private fun artifactReference(value: String): String? =
        (parseArtifact(value) as? MessageArtifact.Reference)?.reference
}

internal fun knownMessageSiteInfo(id: String): ArtifactInfo? =
    when (val artifact = parseMessageArtifact(id)) {
        is MessageArtifact.HostedSite -> messageSiteInfo(id, artifact)
        is MessageArtifact.PublishedSite -> publishedSiteInfo(id, artifact)
        else -> null
    }

private fun messageSiteInfo(id: String, site: MessageArtifact.HostedSite): ArtifactInfo =
    ArtifactInfo(
        ArtifactItem(id, site.defaultTitle, ArtifactKind.Website, null),
        null,
        ArtifactResource.Site(site.url),
        linkSource = ArtifactLinkSource.Website(site.rootUrl),
    )

private fun publishedSiteInfo(id: String, site: MessageArtifact.PublishedSite): ArtifactInfo =
    ArtifactInfo(
        ArtifactItem(id, site.defaultTitle, ArtifactKind.Website, null, site.coverUrl),
        null,
        ArtifactResource.ResolvedHtml(site.url),
        browserUrl = site.url,
    )

private const val MAX_SESSION_UPLOADED_VISUALS = 256
private val artifactDeliveryHosts = setOf("a.okou.io", "files.sites.vm7.io")
private val artifactResizeHosts =
    artifactDeliveryHosts +
        setOf("cdn.vm0.io", "cdn.okou.io", "cdn.vm7.io", "static.vm0.io", "static.okou.io")
private val artifactDeliveryPath = Regex("/(?:[a-z0-9]{10}|[a-f0-9]{24})\\.[a-z0-9]{1,12}")
private val thumbnailImageTypes =
    setOf(
        "image/avif",
        "image/gif",
        "image/heic",
        "image/jpeg",
        "image/png",
        "image/svg+xml",
        "image/webp",
    )
internal const val MAX_TEXT_BYTES = 256L * 1024
private val documentTypes =
    setOf(
        "text/plain",
        "text/markdown",
        "text/csv",
        "text/comma-separated-values",
        "text/tab-separated-values",
        "application/json",
        "text/json",
    )
private val documentExtensionTypes =
    mapOf(
        "txt" to "text/plain",
        "log" to "text/plain",
        "md" to "text/markdown",
        "markdown" to "text/markdown",
        "csv" to "text/csv",
        "tsv" to "text/tab-separated-values",
        "json" to "application/json",
    )
private val markdownExtensions = setOf("md", "markdown")

internal enum class ArtifactDocumentFormat {
    PlainText,
    Markdown,
    Csv,
    Tsv,
    Json,
}

internal fun isPreviewableDocument(contentType: String, filename: String): Boolean =
    artifactFileType(contentType, filename.fileExtension()) in documentTypes

internal fun artifactDocumentFormat(contentType: String, filename: String): ArtifactDocumentFormat {
    val extension = filename.fileExtension()
    val type = artifactFileType(contentType, extension)
    return when (type) {
        "text/markdown" -> ArtifactDocumentFormat.Markdown
        "text/csv",
        "text/comma-separated-values" -> ArtifactDocumentFormat.Csv
        "text/tab-separated-values" -> ArtifactDocumentFormat.Tsv
        "application/json",
        "text/json" -> ArtifactDocumentFormat.Json
        "text/plain",
        "application/octet-stream",
        "" ->
            when (extension) {
                in markdownExtensions -> ArtifactDocumentFormat.Markdown
                "csv" -> ArtifactDocumentFormat.Csv
                "tsv" -> ArtifactDocumentFormat.Tsv
                "json" -> ArtifactDocumentFormat.Json
                else -> ArtifactDocumentFormat.PlainText
            }
        else -> ArtifactDocumentFormat.PlainText
    }
}

internal fun isMarkdownDocument(contentType: String, filename: String): Boolean =
    artifactDocumentFormat(contentType, filename) == ArtifactDocumentFormat.Markdown

internal fun artifactHttpsUrl(value: String): HttpUrl? =
    TrustedPlatformUrls.parseHttpUrl(value)?.url?.takeIf { it.isHttps }

internal fun parseArtifactTimestamp(value: String): Long = chatTime(value)

private val mediaExtensionTypes =
    mapOf(
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "webp" to "image/webp",
        "gif" to "image/gif",
        "avif" to "image/avif",
        "bmp" to "image/bmp",
        "heic" to "image/heic",
        "heif" to "image/heif",
        "svg" to "image/svg+xml",
        "mp4" to "video/mp4",
        "m4v" to "video/mp4",
        "webm" to "video/webm",
        "mov" to "video/quicktime",
        "mkv" to "video/x-matroska",
        "3gp" to "video/3gpp",
        "mp3" to "audio/mpeg",
        "m4a" to "audio/mp4",
        "wav" to "audio/wav",
        "ogg" to "audio/ogg",
        "aac" to "audio/aac",
        "flac" to "audio/flac",
        "opus" to "audio/opus",
        "pdf" to "application/pdf",
        "zip" to "application/zip",
    )

private val zipMimeTypes =
    setOf("application/zip", "application/x-zip-compressed", "application/x-zip")

internal fun isZipMimeType(type: String): Boolean =
    type.substringBefore(';').trim().lowercase(Locale.ROOT) in zipMimeTypes

internal fun isZipFile(contentType: String, filename: String): Boolean =
    isZipMimeType(artifactFileType(contentType, filename.fileExtension()))

internal fun externalVideoMimeType(url: HttpUrl): String? {
    val ext = url.pathSegments.lastOrNull()?.fileExtension().orEmpty()
    return mediaExtensionTypes[ext]?.takeIf { it.startsWith("video/") }
}

private fun String.fileExtension(): String = substringAfterLast('.', "").lowercase(Locale.ROOT)

private fun HttpUrl.filenameWithExtension(): String? =
    pathSegments.lastOrNull()?.takeIf(String::hasFileExtension)

internal fun artifactFileType(contentType: String, extension: String): String {
    val type = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
    if (type != "application/octet-stream" && type.isNotEmpty()) return type
    return mediaExtensionTypes[extension]
        ?: documentExtensionTypes[extension]
        ?: runCatching { MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(extension) }
            .getOrNull()
            ?.takeIf {
                it.startsWith("image/") || it.startsWith("video/") || it.startsWith("audio/")
            }
        ?: type
}

internal fun fileArtifactKind(contentType: String, filename: String): ArtifactKind {
    val extension = filename.fileExtension()
    val type = artifactFileType(contentType, extension)
    return when {
        type.startsWith("image/") -> ArtifactKind.Image
        type.startsWith("video/") -> ArtifactKind.Video
        type.startsWith("audio/") -> ArtifactKind.Audio
        type == "application/pdf" -> ArtifactKind.Pdf
        isZipMimeType(type) -> ArtifactKind.Zip
        extension == "pptx" -> ArtifactKind.PresentationFile
        else -> ArtifactKind.File
    }
}

private fun ArtifactDetail.toInfo(): ArtifactInfo {
    fun entry(
        id: String,
        title: String,
        kind: ArtifactKind,
        created: String,
        source: String?,
        resource: ArtifactResource,
        browser: HttpUrl? = null,
        linkSource: ArtifactLinkSource? = null,
        thumbnail: String? = null,
        updated: String? = null,
    ) =
        ArtifactInfo(
            ArtifactItem(
                id,
                title,
                kind,
                parseArtifactTimestamp(created),
                thumbnail,
                updated,
            ),
            source,
            resource,
            browser,
            linkSource = linkSource,
        )

    fun site(
        id: String,
        title: String,
        kind: ArtifactKind,
        created: String,
        source: String?,
        url: String,
        siteId: String,
        version: Double?,
        thumbnail: String? = null,
    ): ArtifactInfo {
        val browser = artifactHttpsUrl(url)
        return entry(
            id,
            title,
            kind,
            created,
            source,
            browser?.let { ArtifactResource.Site(it) } ?: ArtifactResource.Unsupported,
            browser,
            browser?.let {
                ArtifactLinkSource.Website(it, siteId, version?.toInt(), artifactId = id)
            },
            thumbnail,
        )
    }

    return when (this) {
        is ArtifactDetailVariant1 ->
            entry(
                id,
                title,
                fileArtifactKind(file.contentType, file.filename),
                createdAt,
                sourceChatThreadId,
                ArtifactResource.File(
                    file.url,
                    file.filename,
                    file.contentType,
                    file.previewImageUrl,
                    file.id,
                    sizeBytes = file.size.takeIf { it.isFinite() && it >= 0.0 }?.toLong(),
                ),
                thumbnail = thumbnail?.url,
                updated = updatedAt,
            )
        is ArtifactDetailVariant2 ->
            entry(
                id,
                title,
                ArtifactKind.Image,
                createdAt,
                sourceChatThreadId,
                ArtifactResource.File(
                    file.url,
                    file.filename,
                    file.contentType,
                    file.previewImageUrl,
                    file.id,
                    sizeBytes = file.size.takeIf { it.isFinite() && it >= 0.0 }?.toLong(),
                ),
                thumbnail = thumbnail?.url,
                updated = updatedAt,
            )
        is ArtifactDetailVariant3 ->
            entry(
                id,
                title,
                ArtifactKind.Avatar,
                createdAt,
                sourceChatThreadId,
                ArtifactResource.File(
                    file.url,
                    file.filename,
                    file.contentType,
                    file.previewImageUrl,
                    file.id,
                    sizeBytes = file.size.takeIf { it.isFinite() && it >= 0.0 }?.toLong(),
                ),
                thumbnail = thumbnail?.url,
                updated = updatedAt,
            )
        is ArtifactDetailVariant4 ->
            site(
                id,
                title,
                ArtifactKind.Website,
                createdAt,
                sourceChatThreadId,
                site.url,
                site.id,
                site.deploymentVersion,
                thumbnail?.url,
            )
        is ArtifactDetailVariant5 ->
            site(
                id,
                title,
                ArtifactKind.Presentation,
                createdAt,
                sourceChatThreadId,
                site.url,
                site.id,
                site.deploymentVersion,
            )
        is ArtifactDetailVariant6 ->
            entry(
                id,
                title,
                ArtifactKind.SharedConversation,
                createdAt,
                sourceChatThreadId,
                ArtifactResource.Unsupported,
                BuildConfig.WEB_ORIGIN.toHttpUrlOrNull()
                    ?.newBuilder()
                    ?.addPathSegments("share/threads")
                    ?.addPathSegment(sharedThreadId)
                    ?.build(),
            )
    }
}
