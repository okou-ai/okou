package ai.okou.android.artifacts

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.FALLBACK_BINARY_MIME_TYPE
import ai.okou.android.api.OkouJson
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.SignedTransferHttpException
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItem
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant1
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant2
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant2Kind
import ai.okou.android.api.generated.artifacts.ArtifactDetail
import ai.okou.android.api.generated.artifacts.ArtifactDetailQuery
import ai.okou.android.api.generated.artifacts.ArtifactDetailVariant1
import ai.okou.android.api.generated.artifacts.ArtifactDetailVariant2
import ai.okou.android.api.generated.artifacts.ArtifactDetailVariant3
import ai.okou.android.api.generated.artifacts.ArtifactDetailVariant4
import ai.okou.android.api.generated.artifacts.ArtifactDetailVariant5
import ai.okou.android.api.generated.artifacts.ArtifactDetailVariant6
import ai.okou.android.api.generated.artifacts.ArtifactDownloadVariant1
import ai.okou.android.api.generated.artifacts.ArtifactFavoriteRequestVariant1
import ai.okou.android.api.generated.artifacts.ArtifactReference
import ai.okou.android.api.generated.artifacts.ArtifactReferenceTargetKind
import ai.okou.android.api.generated.artifacts.ArtifactSyncPage
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageUpsertsItem
import ai.okou.android.api.generated.artifacts.ArtifactsApi
import ai.okou.android.api.generated.artifacts.FavoriteArtifactDetail
import ai.okou.android.api.generated.artifacts.FavoriteArtifactDetailVariant1
import ai.okou.android.api.generated.artifacts.FavoriteArtifactDetailVariant1Kind
import ai.okou.android.api.generated.artifacts.FavoriteArtifactDetailVariant2
import ai.okou.android.api.generated.artifacts.FavoriteArtifactDetailVariant2Kind
import ai.okou.android.api.generated.artifacts.FavoriteArtifactDetailVariant3
import ai.okou.android.api.generated.artifacts.ResolveArtifactReferenceQuery
import ai.okou.android.api.generated.artifacts.artifactDetail
import ai.okou.android.api.generated.artifacts.resolveArtifactReference
import ai.okou.android.api.imageVersion
import ai.okou.android.api.isTransientApiFailure
import ai.okou.android.api.parseApiTimestampMillis
import ai.okou.android.api.parseHttpsUrl
import ai.okou.android.api.withoutImageSignature
import ai.okou.android.cache.WorkspaceSnapshot
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.TrustedPlatformUrls
import ai.okou.android.chat.threadShareUrl
import android.content.Context
import android.graphics.Bitmap
import coil3.memory.MemoryCache
import java.io.File
import java.io.OutputStream
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromStream
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

enum class ArtifactFilter {
    All,
    Favorites,
    Files,
    Websites,
    Images,
    Presentations,
}

data class ArtifactQuery(
    val filter: ArtifactFilter = ArtifactFilter.All,
    val keyword: String = "",
    val chatThreadId: String? = null,
)

data class ArtifactItem(
    val id: String,
    val title: String,
    val kind: ArtifactKind,
    val createdAt: Long?,
    val thumbnail: String? = null,
    val updatedAt: String? = null,
    val isOwner: Boolean? = null,
    val favoritedAt: Long? = null,
) {
    val listedAt: Long
        get() = checkNotNull(favoritedAt ?: createdAt)

    val catalogImageIdentity: String?
        get() = updatedAt?.let { "$id@$it" }
}

data class ArtifactPage(val items: List<ArtifactItem>, val nextCursor: String?)

data class ArtifactMentionItem(
    val id: String,
    val title: String,
    val sourceThreadId: String,
    internal val revision: Any,
)

data class ArtifactMentionContext(
    val visibleThreads: Set<String>,
    val ranked: Boolean = false,
    val threadId: String? = null,
    val projectThreads: Set<String> = emptySet(),
)

class ArtifactThumbnailRead(
    val originalVersion: String?,
    val image: ArtifactContent.Image? = null,
)

val Exception.artifactHttpStatus: Int?
    get() =
        when (this) {
            is ApiFailure.Http -> status
            is SignedTransferHttpException -> status
            else -> null
        }

private val Exception.forbiddenOrMissing: Boolean
    get() = artifactHttpStatus.let { it == 403 || it == 404 }

data class HostedArtifactPreviewDetails(
    val url: HttpUrl,
    val coverUrl: String?,
    val expiresAt: String? = null,
)

data class ArtifactSave(
    val reference: String,
    val filename: String,
    val contentType: String,
)

class ChatAttachmentAccessLost(val rejection: ApiFailure.Http) : Exception(rejection)

class InlineCoverTemporarilyUnavailable(
    val originalGrant: InlineImageGrant,
    cause: ApiFailure,
) : Exception(cause)

data class ArtifactInfo(
    val item: ArtifactItem,
    val sourceChatId: String?,
    val resource: ArtifactResource,
    val browserUrl: HttpUrl? = null,
    val resolvedAccess: ArtifactAccess? = null,
    val linkSource: ArtifactLinkSource? = null,
    // Unlike item.id, which can be a chat URL, this only comes from an artifact response.
    val artifactId: String? = resolvedAccess?.artifactId,
) {
    val thumbnailUrl: String?
        get() = item.thumbnail ?: (resource as? ArtifactResource.File)?.cover

    val mediaFileId: String?
        get() =
            if (
                item.kind == ArtifactKind.Image ||
                    item.kind == ArtifactKind.Pdf ||
                    item.kind == ArtifactKind.Zip ||
                    item.kind == ArtifactKind.Database
            )
                resolvedAccess?.fileId ?: (resource as? ArtifactResource.File)?.fileId
            else null
}

sealed interface ArtifactResource {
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

sealed interface ArtifactContent {
    data class Text(
        val text: String,
        val markdown: ArtifactMarkdownContent? = null,
        val structured: ArtifactStructuredText? = null,
        val truncation: ArtifactTextTruncation? = null,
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

    data object PreparedFile : ArtifactContent

    sealed interface FilePreview : ArtifactContent

    sealed interface ReadyFile : FilePreview {
        val file: File
        val source: PinnedDiskFile?
        val prepared: Boolean
    }

    data class Zip(
        override val file: File,
        val index: ZipArchiveIndex,
        override val source: PinnedDiskFile? = null,
        override val prepared: Boolean = false,
    ) : ReadyFile

    data object ZipEmpty : FilePreview

    data object ZipOversized : FilePreview

    data object ZipTooManyEntries : FilePreview

    data object ZipUnsafe : FilePreview

    data object ZipInvalid : FilePreview

    data class Sqlite(
        override val file: File,
        val index: SqliteDatabaseIndex,
        override val source: PinnedDiskFile? = null,
        override val prepared: Boolean = false,
    ) : ReadyFile

    data object SqliteEmpty : FilePreview

    data object SqliteOversized : FilePreview

    data object SqliteInvalid : FilePreview

    // A successful authorization can return the same URL as the previous read.
    class HostedWeb(
        val url: HttpUrl,
        val remainingRetries: Int,
        val browserUrl: HttpUrl = url,
        val coverUrl: String? = null,
    ) : ArtifactContent {
        val document: HostedWebDocument = HostedWebDocument(url, remainingRetries)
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

    data object Unsupported : FilePreview
}

val ArtifactContent.previewBitmap: Bitmap?
    get() =
        when (this) {
            is ArtifactContent.Image -> bitmap
            is ArtifactContent.PreparedImage -> bitmap
            is ArtifactContent.OriginalImage -> fallback
            else -> null
        }

data class ArtifactAccess(
    val url: HttpUrl?,
    val type: String,
    val name: String,
    val save: ArtifactSave? = null,
    val previewOnly: Boolean = false,
    val linkSource: ArtifactLinkSource.File? = null,
    val fileId: String? = null,
    val artifactId: String? = null,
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
            val mime = artifactFileTypeForFilename(type, name)
            return url != null && mime.startsWith("image/") && mime != "image/svg+xml"
        }

    val isPdf: Boolean
        get() = url != null && artifactFileTypeForFilename(type, name) == "application/pdf"

    val archiveFormat: ArchiveFormat?
        get() = if (url != null) detectArchiveFormat(type, name) else null

    val isZip: Boolean
        get() = archiveFormat != null

    val isSqlite: Boolean
        get() = url != null && isSqliteCandidate(type, name)
}

data class ChatUploadGrant(
    val url: String,
    val downloadUrl: String,
    val publicUrl: String?,
    val previewImageUrl: String? = null,
)

class ArtifactSyncDecision(
    val artifactsCurrent: Boolean,
    val favoritesCurrent: Boolean,
    val snapshotUrl: String? = null,
    val snapshotHasTail: Boolean? = null,
)

interface ArtifactWorkspaceResources {
    suspend fun takeSyncDecision(): ArtifactSyncDecision?

    suspend fun relatedChats(threadId: String, communicating: Boolean): List<RelatedChatResource>

    suspend fun visibleWorkflows(): List<WorkflowResource>

    suspend fun resolveChatUpload(fileId: String): ChatUploadGrant
}

@Serializable
private data class ArtifactSnapshotArchive(
    val userId: String,
    val orgId: String,
    val throughSeq: Long,
    val rows: List<ArtifactSyncPageUpsertsItem>,
)

class ArtifactService(
    private val transport: ApiTransport,
    private val workspaceResources: ArtifactWorkspaceResources,
    private val transfers: SignedTransferClient,
    private val apiOrigin: String,
    private val context: () -> Context,
    private val webOrigin: String = TrustedPlatformUrls.defaultWebOrigin,
    private val parseMarkdown: (String) -> ArtifactMarkdownContent? = { null },
) {
    private val service = transport.createService<ArtifactsApi>()
    val links = ArtifactLinkAccess(transport, service)
    val images = ArtifactImageFiles(context, transfers)
    val pdfs = ArtifactPdfFiles(context, transfers)
    val zips = ArtifactZipFiles(context, transfers)

    fun createZipExtractDir(layerId: Long): File =
        (context().applicationContext as ArtifactMediaHost).createZipExtractDir(layerId)

    fun deleteZipExtractDirs(dirs: List<File>) =
        (context().applicationContext as ArtifactMediaHost).deleteZipExtractDirs(dirs)

    // Only visuals uploaded in this session may render before server authorization confirms access.
    private val sessionUploadedVisuals = linkedMapOf<String, String>()

    private val usesProductionImageTransforms = TrustedPlatformUrls.isProductionOrigin(webOrigin)

    suspend fun relatedChats(
        threadId: String,
        communicating: Boolean,
    ): List<RelatedChatResource> = workspaceResources.relatedChats(threadId, communicating)

    suspend fun visibleWorkflows(): List<WorkflowResource> = workspaceResources.visibleWorkflows()

    suspend fun mentionCandidates(
        keyword: String,
        localOnly: Boolean = false,
        context: () -> ArtifactMentionContext,
    ): List<ArtifactMentionItem> {
        if (localOnly && directorySource.current == null) return emptyList()
        return directorySource.read { it.mentions(keyword, context()) }
    }

    private val directorySource = ArtifactDirectorySource()

    val directoryAvailable = directorySource.available
    internal val directoryDenied
        get() = directorySource.denied

    val mentionInvalidations = directorySource.mentionInvalidations

    fun isCurrentMention(item: ArtifactMentionItem) =
        directorySource.current?.mentionRevision === item.revision

    private val directoryWrites = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    internal val localFavorites
        get() = directorySource.current?.favoriteTimes

    fun closeDirectory() = directorySource.close()

    suspend fun cachedDirectoryCursors(
        userId: String,
        workspaceId: String,
        cache: WorkspaceSnapshot,
    ): Pair<Long, Long?>? =
        cache
            .read(ArtifactSyncPage.serializer())
            ?.takeIf { it.canRestore(userId, workspaceId) }
            ?.let { it.throughSeq to it.favorites?.throughSeq }

    /** Run once in the workspace scope. All catalogs and search read this service's directory. */
    suspend fun observeDirectory(
        userId: String,
        workspaceId: String,
        cache: WorkspaceSnapshot,
        invalidations: Flow<Unit>,
        foreground: StateFlow<Boolean>,
        authorized: () -> Boolean,
        onFailure: (Exception) -> Unit,
        invalidate: () -> Unit,
    ) {
        val serializer = ArtifactSyncPage.serializer()
        suspend fun publish(snapshot: ArtifactSyncPage?) {
            invalidate()
            try {
                if (snapshot == null) cache.withdraw() else cache.write(serializer, snapshot)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (storage: Exception) {
                // The in-memory permission decision stands even if storage fails.
                onFailure(storage)
            }
        }

        val saved = cache.read(serializer)?.takeIf { it.canRestore(userId, workspaceId) }
        if (saved != null && installDirectory(saved, authorized)) invalidate()
        merge(foreground.filter { it }.map { Unit }, directoryWrites, invalidations)
            .conflate()
            .collect {
                if (!foreground.value || !authorized()) return@collect
                try {
                    if (!refreshDirectory(userId, workspaceId, authorized)) return@collect
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (!authorized()) return@collect
                    if (error is ApiFailure.Http && error.status == 403) {
                        if (!directorySource.deny(error)) return@collect
                        publish(null)
                    } else {
                        // Signed storage expiry is not a catalog permission decision.
                        directorySource.failed(
                            if (error is SignedTransferHttpException) ApiFailure.Network(error)
                            else error,
                        )
                    }
                    onFailure(error)
                    return@collect
                }
                publish(directorySource.current?.snapshot ?: return@collect)
            }
    }

    internal suspend fun installDirectory(
        snapshot: ArtifactSyncPage,
        authorized: () -> Boolean,
    ): Boolean {
        val previous = directorySource.current
        val directory =
            withContext(Dispatchers.Default) { OwnedArtifactDirectory(snapshot, previous) }
        return authorized() && directorySource.install(directory)
    }

    @OptIn(ExperimentalSerializationApi::class)
    suspend fun refreshDirectory(
        owner: String,
        workspace: String,
        authorized: () -> Boolean,
    ): Boolean {
        val decision = workspaceResources.takeSyncDecision()
        val previous = directorySource.current?.snapshot
        val favoritesCurrent = decision?.favoritesCurrent == true && previous?.favorites != null
        if (decision?.artifactsCurrent == true && favoritesCurrent) return false

        var next = previous
        if (decision?.snapshotUrl != null) {
            val archive =
                transfers.downloadArchive(decision.snapshotUrl) {
                    OkouJson.decodeFromStream<ArtifactSnapshotArchive>(it)
                }
            if (archive.userId != owner || archive.orgId != workspace || archive.throughSeq < 0L) {
                throw ApiFailure.IncompatibleResponse()
            }
            next =
                ArtifactSyncPage(
                    userId = archive.userId,
                    orgId = archive.orgId,
                    reset = true,
                    throughSeq = archive.throughSeq,
                    more = false,
                    upserts = archive.rows,
                    deletes = emptyList(),
                    favorites = previous?.favorites,
                )
            if (decision.snapshotHasTail == false && favoritesCurrent) {
                return installDirectory(next, authorized)
            }
        }
        do {
            val page =
                transport.read(service) {
                    syncArtifacts(it, next?.throughSeq, next?.favorites?.throughSeq ?: -1L)
                }
            next = withContext(Dispatchers.Default) { page.applyTo(next, owner, workspace) }
        } while (page.more || page.favorites?.more == true)
        return next !== previous && installDirectory(next, authorized)
    }

    suspend fun page(
        query: ArtifactQuery,
        cursor: String?,
        limit: Int = 40,
    ): ArtifactPage = directorySource.read { it.page(query, cursor, limit) }

    internal suspend fun resolveFavorite(url: String) =
        transport.read(service) { resolveArtifactFavorite(it, url) }

    internal suspend fun setFavorite(id: String, favorite: Boolean) {
        val confirmed =
            if (favorite) {
                transport
                    .write(service) { favoriteArtifact(it, ArtifactFavoriteRequestVariant1(id)) }
                    .artifactId
            } else {
                transport.write(service) { unfavoriteArtifact(it, id) }.artifactId
            }
        if (confirmed != id) throw ApiFailure.IncompatibleResponse()
        directoryWrites.tryEmit(Unit)
    }

    internal suspend fun delete(id: String) {
        transport.write(service) { deleteArtifact(it, id) }
        directoryWrites.tryEmit(Unit)
    }

    internal suspend fun favoriteInfo(id: String): ArtifactInfo =
        transport
            .read(service) { favoriteArtifactDetail(it, id) }
            .also { if (it.id != id) throw ApiFailure.IncompatibleResponse() }
            .toInfo(webOrigin, ::parseArtifact)

    fun parseArtifact(id: String): MessageArtifact? = parseMessageArtifact(id, webOrigin, apiOrigin)

    suspend fun info(id: String): ArtifactInfo =
        when (val target = parsePreviewTarget(id, ::parseArtifact)) {
            is PreviewTarget.ExternalMedia -> externalImageInfo(target)
            is PreviewTarget.ChatAttachment -> {
                val file = target.attachment
                val grant = resolveChatUpload(file)
                val kind = target.kind
                val saveType = artifactFileTypeForFilename(file.contentType, file.filename)
                val access =
                    ArtifactAccess(
                        parseHttpsUrl(grant.url),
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
                        val resolved = resolveReference(artifact.reference)
                        if (resolved.target.kind == ArtifactReferenceTargetKind.HTML) {
                            val baseUrl =
                                parseHttpsUrl(resolved.url)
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
                                artifactId = resolved.artifactId?.takeIf { it.isNotBlank() },
                            )
                        } else {
                            val file =
                                ArtifactResource.File(
                                    artifact.canonicalLink,
                                    resolved.filename,
                                    resolved.contentType,
                                    resolved.previewImageUrl,
                                    sizeBytes = resolved.sizeBytes,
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
                                    FALLBACK_BINARY_MIME_TYPE,
                                ),
                            )
                        val previewUrl = parseHttpsUrl(grant.url)
                        val filename =
                            artifact.filenameWithExtension
                                ?: grant.publicUrl?.let(::parseHttpsUrl)?.filenameWithExtension()
                                ?: previewUrl?.filenameWithExtension()
                                ?: artifact.defaultTitle
                        val displayName = artifact.filename ?: filename
                        val contentType =
                            artifactFileTypeForFilename(FALLBACK_BINARY_MIME_TYPE, filename)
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
                transport
                    .read(service) { artifactDetail(it, id, ArtifactDetailQuery()) }
                    .toInfo(webOrigin)
                    .also { if (it.item.id != id) throw ApiFailure.IncompatibleResponse() }
        }

    suspend fun fileAccess(
        file: ArtifactResource.File,
        item: ArtifactItem,
    ): ArtifactAccess {
        val reference = artifactReference(file.url)
        if (reference == null) {
            val url = parseHttpsUrl(file.url)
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
        val resolved = resolveReference(reference)
        return resolvedFileAccess(reference, file, resolved)
    }

    private fun resolvedFileAccess(
        reference: String,
        file: ArtifactResource.File,
        resolved: ArtifactReference,
    ): ArtifactAccess {
        if (resolved.target.kind != ArtifactReferenceTargetKind.FILE) {
            return ArtifactAccess(null, file.type, file.name)
        }
        val saveType = artifactFileTypeForFilename(resolved.contentType, resolved.filename)
        return ArtifactAccess(
            parseHttpsUrl(resolved.url),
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
            artifactId = resolved.artifactId?.takeIf { it.isNotBlank() },
            sizeBytes = resolved.sizeBytes ?: file.sizeBytes,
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

    suspend fun cacheUploadedVisual(reference: ChatAttachmentReference, file: File) {
        val cacheKey =
            when (fileArtifactKind(reference.contentType, reference.filename)) {
                // A successful upload also authorizes the staged image if cache warming fails.
                ArtifactKind.Image ->
                    uploadedAttachmentImageKey(reference.id).also {
                        images.retainLocalFile(it, file)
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

    fun uploadedPreviewMemoryKey(source: String): MemoryCache.Key? =
        sessionUploadedVisualKey(source)?.let(images::uploadedPreviewKey)

    fun forgetUploadedVisual(source: String): String? {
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

    fun clearUploadedVisuals(): Set<String> {
        val keys =
            synchronized(sessionUploadedVisuals) {
                if (sessionUploadedVisuals.isEmpty()) return emptySet()
                val values = sessionUploadedVisuals.values.toSet()
                sessionUploadedVisuals.clear()
                values
            }
        images.removeMemoryPreviews(keys)
        return keys
    }

    suspend fun readCachedUploadedVisual(
        source: String,
        width: Int,
        onCached: (MemoryCache.Key) -> Unit,
    ): Bitmap? {
        val cacheKey = sessionUploadedVisualKey(source) ?: return null
        return images.cachedBitmapFromDisk(cacheKey, cacheKey, width, onCached)
    }

    suspend fun fileContent(
        file: ArtifactResource.File,
        access: ArtifactAccess,
    ): ArtifactContent {
        val url = access.url ?: return ArtifactContent.Unsupported
        val type = artifactFileTypeForFilename(access.type, access.name)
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
                val downloaded = transfers.downloadPrefix(url, MAX_TEXT_BYTES)
                val rawText =
                    decodeBoundedUtf8Text(downloaded.bytes, downloaded.truncated)
                        ?: return ArtifactContent.Unsupported
                val prepared =
                    prepareArtifactDocumentPreview(
                        contentType = type,
                        filename = access.name,
                        rawText = rawText,
                        byteTruncated = downloaded.truncated,
                        previewBytes = downloaded.bytes.size.toLong(),
                        totalBytes = downloaded.totalBytes ?: access.sizeBytes,
                        parseMarkdown = parseMarkdown,
                    )
                ArtifactContent.Text(
                    text = prepared.text,
                    markdown = prepared.markdown,
                    structured = prepared.structured,
                    truncation = prepared.truncation,
                )
            }
            else -> thumbnail(file.cover, 1440)?.image ?: ArtifactContent.Unsupported
        }
    }

    suspend fun sitePreview(site: ArtifactResource.Site): HostedArtifactPreviewDetails {
        val url = site.url
        val preview =
            transport.read(service) {
                artifactSitePreview(it, url.host.substringBefore('.'), url.host)
            }
        val previewUrl = parseHttpsUrl(preview.url) ?: throw ApiFailure.IncompatibleResponse()
        return HostedArtifactPreviewDetails(previewUrl, preview.previewImageUrl, preview.expiresAt)
    }

    suspend fun thumbnail(
        value: String?,
        edge: Int = 120,
        height: Int? = null,
        widthOnlyResize: Boolean = false,
        item: ArtifactItem? = null,
        onOriginalVersion: (String?) -> Unit = {},
    ): ArtifactThumbnailRead? {
        if (value == null) return null
        val localVersion = item?.let { directorySource.current?.coverKey(it, value) }
        val resizeHeight = if (widthOnlyResize) InlineImageRequest.PAGE_HEIGHT else height ?: edge
        if (localVersion != null) {
            for (key in
                listOf(thumbnailVersionKey(localVersion, edge, resizeHeight), localVersion)) {
                var memoryKey: MemoryCache.Key? = null
                images
                    .cachedBitmapFromDisk(key, key, edge) { memoryKey = it }
                    ?.let {
                        onOriginalVersion(localVersion)
                        return ArtifactThumbnailRead(
                            localVersion,
                            ArtifactContent.Image(it, memoryKey),
                        )
                    }
            }
        }
        val reference = artifactReference(value)?.let { resolveReference(it) }
        val url = parseHttpsUrl(reference?.url ?: value) ?: return null
        val version =
            localVersion
                ?: (reference?.target?.id ?: item?.catalogImageIdentity)?.let {
                    imageVersion(it, url)
                }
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
                    return ArtifactThumbnailRead(
                        version,
                        readThumbnailImage(it, edge, height, resizeHeight),
                    )
                }
            } catch (error: Exception) {
                if (error.forbiddenOrMissing) return ArtifactThumbnailRead(version)
                throw error
            }
        }
        val resolvedType = reference?.let {
            artifactFileTypeForFilename(it.contentType, it.filename)
        }
        if (
            resolvedType?.startsWith("video/") == true ||
                resolvedType?.startsWith("audio/") == true ||
                resolvedType == "application/pdf" ||
                (resolvedType != null &&
                    detectArchiveFormat(resolvedType, reference.filename) != null) ||
                (resolvedType != null && isSqliteCandidate(resolvedType, reference.filename)) ||
                externalVideoMimeType(url) != null ||
                url.pathSegments.lastOrNull()?.fileExtension() == "pdf" ||
                url.pathSegments.lastOrNull()?.let(::archiveFormatForFilename) != null ||
                url.pathSegments.lastOrNull()?.let(::sqliteMimeTypeForFilename) != null
        ) {
            return ArtifactThumbnailRead(version)
        }
        return ArtifactThumbnailRead(
            version,
            readThumbnailImage(
                ImageDelivery(url, version, contentType = resolvedType ?: "image/*"),
                edge,
                height,
                resizeHeight,
            ),
        )
    }

    private suspend fun readThumbnailImage(
        delivery: ImageDelivery,
        edge: Int,
        height: Int?,
        resizeHeight: Int,
    ): ArtifactContent.Image? {
        val resized = delivery.url.inlineThumbnail(edge, delivery.contentType, resizeHeight)
        val version =
            if (resized != null) {
                delivery.version?.let { thumbnailVersionKey(it, edge, resizeHeight) }
            } else delivery.version
        return readImage(
            delivery.copy(url = resized ?: delivery.url, version = version),
            edge,
            height,
        )
    }

    private suspend fun readImage(
        delivery: ImageDelivery,
        edge: Int,
        height: Int? = null,
    ): ArtifactContent.Image? {
        var key: MemoryCache.Key? = null
        return images
            .bitmap(
                delivery.url,
                delivery.version,
                edge,
                fallbackCacheKey = delivery.fallbackCacheKey,
                height = height,
            ) {
                key = it
            }
            ?.let { ArtifactContent.Image(it, key) }
    }

    fun independentThumbnailUrl(info: ArtifactInfo?, original: HttpUrl?): String? {
        val file = info?.resource as? ArtifactResource.File ?: return null
        return listOfNotNull(info.item.thumbnail, file.cover).firstOrNull {
            !isOriginal(it, file.url, original)
        }
    }

    private fun isOriginal(candidate: String, source: String, original: HttpUrl?): Boolean {
        if (candidate == source) return true
        val reference = artifactReference(candidate)
        if (reference != null) return reference == artifactReference(source)
        val url = original ?: parseHttpsUrl(source) ?: return false
        return parseHttpsUrl(candidate)?.withoutImageSignature() == url.withoutImageSignature()
    }

    private data class ImageDelivery(
        val url: HttpUrl,
        val version: String?,
        val fallbackCacheKey: String? = null,
        val contentType: String = "image/*",
    )

    /** A dedicated cover can itself be a private artifact. Read the bytes granted for that file. */
    private suspend fun resolveCover(
        value: String,
        original: HttpUrl,
        owner: String?,
    ): ImageDelivery? {
        val grant = artifactReference(value)?.let { resolveReference(it) }
        if (grant != null && grant.target.kind != ArtifactReferenceTargetKind.FILE) return null
        val url = parseHttpsUrl(grant?.url ?: value) ?: return null
        if (url.withoutImageSignature() == original.withoutImageSignature()) return null
        val version =
            grant?.let { imageVersion(it.target.id, url) }
                ?: owner?.let { thumbnailVersion(it, url) }
        val contentType =
            grant?.let { artifactFileTypeForFilename(it.contentType, it.filename) } ?: "image/*"
        return ImageDelivery(url, version, contentType = contentType)
    }

    private fun thumbnailVersion(original: String, poster: HttpUrl) =
        "$original/${imageVersion("thumbnail", poster)}"

    suspend fun readInlineImage(
        source: String,
        width: Int,
        height: Int? = null,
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
            val resized = url.inlineThumbnail(width, info.resolvedAccess.type, height)
            val deliveryVersion =
                info.resolvedAccess.version?.let {
                    if (resized != null) thumbnailVersionKey(it, width, height) else it
                }
            val bitmap =
                images.bitmap(
                    resized ?: url,
                    deliveryVersion,
                    width,
                    height = height,
                    onCached = onCached,
                ) ?: throw ApiFailure.IncompatibleResponse()
            onAuthorized(
                InlineImageGrant(
                    source,
                    info.item.title,
                    info.resolvedAccess.version,
                ),
            )
            return bitmap
        }
        val image = authorizeInlineImage(target, height)
        onAuthorized(image.grant)
        return image.loadThumbnail(width, onCached)
    }

    private class AuthorizedInlineImage(
        val grant: InlineImageGrant,
        val loadThumbnail: suspend (Int, (MemoryCache.Key) -> Unit) -> Bitmap?,
    )

    private suspend fun authorizeInlineImage(
        target: PreviewTarget,
        height: Int?,
    ): AuthorizedInlineImage {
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
        val resolvedType = artifactFileTypeForFilename(access.type, access.name)
        val isImage = resolvedType.startsWith("image/")
        val isVideo = resolvedType.startsWith("video/")
        if (!isImage && !isVideo) throw ApiFailure.IncompatibleResponse()
        val original = access.url ?: throw ApiFailure.IncompatibleResponse()
        val version = checkNotNull(access.version)
        val displayName = authenticatedFile?.filename ?: access.name
        val originalGrant =
            InlineImageGrant(
                source,
                displayName,
                version,
                isVideo = isVideo,
            )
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
                        val resized = height?.let {
                            cover.url.inlineThumbnail(width, "image/*", it)
                        }
                        val key =
                            if (resized != null)
                                cover.version?.let {
                                    thumbnailVersionKey(it, width, height)
                                }
                            else cover.version
                        images.bitmap(
                            resized ?: cover.url,
                            key,
                            width,
                            height = height,
                            onCached = onCached,
                        )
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
            val resized = original.inlineThumbnail(width, access.type, height)
            when {
                resized != null ->
                    images.bitmap(
                        resized,
                        thumbnailVersionKey(version, width, height),
                        width,
                        height = height,
                        fallbackCacheKey = uploadedImageKey,
                        onCached = onCached,
                    )
                attachment != null || authenticatedFile != null ->
                    images.bitmap(
                        original,
                        version,
                        width,
                        height = height,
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
            artifactFileTypeForFilename(
                    artifact.contentType ?: FALLBACK_BINARY_MIME_TYPE,
                    artifact.filename,
                )
                .ifEmpty { FALLBACK_BINARY_MIME_TYPE }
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

    private fun thumbnailVersionKey(version: String, width: Int, height: Int?) =
        if (height == null) "$version/thumb/$width" else "$version/thumb/${width}x$height"

    // These are the policy-checked delivery and signed R2 transform paths used by Web.
    fun HttpUrl.inlineThumbnail(width: Int, contentType: String, maxHeight: Int? = null): HttpUrl? {
        val type =
            if (maxHeight != null && contentType == "image/*")
                artifactFileTypeForFilename("", pathSegments.last())
            else contentType
        // The delivery route caps explicit dimensions at 2048. Let the width
        // determine the height of a long page and bound its decode locally.
        val height =
            if (maxHeight == InlineImageRequest.PAGE_HEIGHT) null
            else maxHeight ?: (width * 9 / 10).coerceAtLeast(1)
        if (
            !isHttps ||
                port != 443 ||
                type.substringBefore(';').trim().lowercase(Locale.ROOT) !in thumbnailImageTypes
        )
            return null
        if (host in artifactDeliveryHosts && artifactDeliveryPath.matches(encodedPath)) {
            if (queryParameter("thumbnail") != null) return this
            val clampedWidth = width.coerceIn(1, 2048)
            return newBuilder()
                .setQueryParameter("thumbnail", "1")
                .setQueryParameter("width", clampedWidth.toString())
                .apply {
                    if (height != null)
                        setQueryParameter("height", height.coerceIn(1, 2048).toString())
                }
                .setQueryParameter("fit", "scale-down")
                .setQueryParameter("quality", "85")
                .build()
        }
        val dimensions = if (height == null) "width=$width" else "width=$width,height=$height"
        val transform =
            "/cdn-cgi/image/$dimensions,fit=scale-down,format=auto,quality=85,metadata=none"
        if (
            host.endsWith(".r2.cloudflarestorage.com") && queryParameter("X-Amz-Signature") != null
        ) {
            val origin =
                if (usesProductionImageTransforms) "https://a.okou.io" else "https://cdn.vm7.io"
            return parseHttpsUrl("$origin$transform/$this")
        }
        if (host !in artifactResizeHosts || encodedPath.startsWith("/cdn-cgi/image/")) return null
        return newBuilder().encodedPath("$transform$encodedPath").build()
    }

    suspend fun save(file: ArtifactSave, destination: () -> OutputStream) {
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
                                transport.read(service) { artifactDownload(it, file.reference) }
                                    as? ArtifactDownloadVariant1
                                    ?: throw ApiFailure.IncompatibleResponse()
                            grant.url
                        }
                    }
                is PreviewTarget.ExternalMedia,
                is PreviewTarget.Artifact -> {
                    val grant =
                        transport.read(service) { artifactDownload(it, file.reference) }
                            as? ArtifactDownloadVariant1 ?: throw ApiFailure.IncompatibleResponse()
                    grant.url
                }
            }
        val url = parseHttpsUrl(reference) ?: throw ApiFailure.IncompatibleResponse()
        transfers.download(url) { source -> destination().use { output -> source.copyTo(output) } }
    }

    private suspend fun resolveReference(reference: String): ArtifactReference =
        transport.read(service) {
            resolveArtifactReference(it, reference, ResolveArtifactReferenceQuery())
        }

    private suspend fun resolveChatUpload(file: ChatAttachmentReference): ChatUploadGrant =
        try {
            workspaceResources.resolveChatUpload(file.id)
        } catch (error: ApiFailure.Http) {
            val fullViewportMedia =
                fileArtifactKind(file.contentType, file.filename).let {
                    it == ArtifactKind.Image ||
                        it == ArtifactKind.Video ||
                        it == ArtifactKind.Pdf ||
                        it == ArtifactKind.Zip ||
                        it == ArtifactKind.Database
                }
            if (fullViewportMedia && error.forbiddenOrMissing) throw ChatAttachmentAccessLost(error)
            throw error
        }

    private fun artifactReference(value: String): String? =
        (parseArtifact(value) as? MessageArtifact.Reference)?.reference
}

fun knownMessageSiteInfo(id: String): ArtifactInfo? =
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
private val artifactResizeHosts =
    artifactDeliveryHosts + platformFileCdnHosts + setOf("static.vm0.io", "static.okou.io")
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
const val MAX_TEXT_BYTES = MAX_ARTIFACT_TEXT_BYTES

fun parseArtifactTimestamp(value: String): Long = parseApiTimestampMillis(value)

fun externalVideoMimeType(url: HttpUrl): String? {
    val ext = url.pathSegments.lastOrNull()?.fileExtension().orEmpty()
    if (ext.isEmpty()) return null
    return artifactFileType("", ext).takeIf { it.startsWith("video/") }
}

private fun String.basename(): String = substringAfterLast('/').substringAfterLast('\\')

private fun String.fileExtension(): String {
    val name = basename()
    val dot = name.lastIndexOf('.')
    return if (dot < 0 || dot == name.lastIndex) ""
    else name.substring(dot + 1).lowercase(Locale.ROOT)
}

private fun HttpUrl.filenameWithExtension(): String? =
    pathSegments.lastOrNull()?.takeIf(String::hasFileExtension)

fun fileArtifactKind(contentType: String, filename: String): ArtifactKind {
    val extension = filename.fileExtension()
    val type = artifactFileTypeForFilename(contentType, filename)
    return when {
        type.startsWith("image/") -> ArtifactKind.Image
        type.startsWith("video/") -> ArtifactKind.Video
        type.startsWith("audio/") -> ArtifactKind.Audio
        type == "application/pdf" -> ArtifactKind.Pdf
        detectArchiveFormat(type, filename) != null -> ArtifactKind.Zip
        isSqliteCandidate(type, filename) -> ArtifactKind.Database
        extension == "pptx" -> ArtifactKind.PresentationFile
        else -> ArtifactKind.File
    }
}

internal fun ArtifactCatalogArtifactsItem.toItem(): ArtifactItem =
    when (this) {
        is ArtifactCatalogArtifactsItemVariant1 ->
            ArtifactItem(
                id,
                title,
                ArtifactKind.SharedConversation,
                parseArtifactTimestamp(createdAt),
                thumbnail?.url,
                updatedAt,
                isOwner = accessRole == null,
            )
        is ArtifactCatalogArtifactsItemVariant2 ->
            ArtifactItem(
                id,
                title,
                when (kind) {
                    ArtifactCatalogArtifactsItemVariant2Kind.FILE -> ArtifactKind.File
                    ArtifactCatalogArtifactsItemVariant2Kind.HOSTED_SITE -> ArtifactKind.Website
                    ArtifactCatalogArtifactsItemVariant2Kind.IMAGE -> ArtifactKind.Image
                    ArtifactCatalogArtifactsItemVariant2Kind.PRESENTATION ->
                        ArtifactKind.Presentation
                    ArtifactCatalogArtifactsItemVariant2Kind.AVATAR -> ArtifactKind.Avatar
                },
                parseArtifactTimestamp(createdAt),
                thumbnail?.url,
                updatedAt,
                isOwner = accessRole == null,
            )
    }

private fun FavoriteArtifactDetail.toInfo(
    webOrigin: String,
    parseArtifact: (String) -> MessageArtifact?,
): ArtifactInfo {
    fun item(kind: ArtifactKind, thumbnail: String?) =
        ArtifactItem(
            id,
            title,
            kind,
            parseArtifactTimestamp(createdAt),
            thumbnail,
            updatedAt,
            isOwner,
        )
    return when (this) {
        is FavoriteArtifactDetailVariant1 -> {
            val kind =
                when (kind) {
                    FavoriteArtifactDetailVariant1Kind.FILE ->
                        fileArtifactKind(file.contentType, file.filename)
                    FavoriteArtifactDetailVariant1Kind.IMAGE -> ArtifactKind.Image
                    FavoriteArtifactDetailVariant1Kind.AVATAR -> ArtifactKind.Avatar
                }
            // Only a canonical owner reference can grant export and link access.
            val ownerReference = sourceUrl?.takeIf {
                isOwner && parseArtifact(it) is MessageArtifact.Reference
            }
            ArtifactInfo(
                item(kind, thumbnail?.url),
                sourceChatThreadId,
                ArtifactResource.File(
                    ownerReference ?: file.url,
                    file.filename,
                    file.contentType,
                    file.previewImageUrl,
                    file.id,
                    file.size.takeIf { it.isFinite() && it >= 0.0 }?.toLong(),
                ),
                artifactId = id,
            )
        }
        is FavoriteArtifactDetailVariant2 -> {
            val kind =
                when (kind) {
                    FavoriteArtifactDetailVariant2Kind.HOSTED_SITE -> ArtifactKind.Website
                    FavoriteArtifactDetailVariant2Kind.PRESENTATION -> ArtifactKind.Presentation
                }
            // The authorized preview URL is temporary. Sharing uses the publication alias.
            val preview = parseHttpsUrl(site.url) ?: throw ApiFailure.IncompatibleResponse()
            ArtifactInfo(
                item(kind, thumbnail?.url),
                sourceChatThreadId,
                ArtifactResource.ResolvedHtml(preview),
                browserUrl = preview,
                linkSource =
                    if (isOwner) ArtifactLinkSource.SiteAlias(site.publicSlug, site.id, id)
                    else null,
                artifactId = id,
            )
        }
        is FavoriteArtifactDetailVariant3 ->
            ArtifactInfo(
                item(ArtifactKind.SharedConversation, thumbnail?.url),
                sourceChatThreadId,
                ArtifactResource.Unsupported,
                webOrigin.toHttpUrlOrNull()?.threadShareUrl(sharedThreadId),
                artifactId = id,
            )
    }
}

private fun siteInfo(
    item: ArtifactItem,
    source: String?,
    url: String,
    siteId: String,
    version: Double?,
    webOrigin: String,
): ArtifactInfo {
    val canonical = parseHttpsUrl(url)
    val editable = canonical != null && isEditableHostedSiteUrl(canonical, webOrigin)
    val resource =
        when {
            canonical == null -> ArtifactResource.Unsupported
            editable -> ArtifactResource.Site(canonical)
            else -> ArtifactResource.ResolvedHtml(canonical)
        }
    return ArtifactInfo(
        item,
        source,
        resource,
        canonical.takeUnless { editable },
        linkSource =
            canonical?.let {
                ArtifactLinkSource.Website(it, siteId, version?.toInt(), artifactId = item.id)
            },
        artifactId = item.id,
    )
}

private fun ArtifactDetail.toInfo(webOrigin: String): ArtifactInfo {
    val owner =
        when (this) {
            is ArtifactDetailVariant1 -> accessRole == null
            is ArtifactDetailVariant2 -> accessRole == null
            is ArtifactDetailVariant3 -> accessRole == null
            is ArtifactDetailVariant4 -> accessRole == null
            is ArtifactDetailVariant5 -> accessRole == null
            is ArtifactDetailVariant6 -> accessRole == null
        }
    fun entry(
        id: String,
        title: String,
        kind: ArtifactKind,
        created: String,
        source: String?,
        resource: ArtifactResource,
        browser: HttpUrl? = null,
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
                isOwner = owner,
            ),
            source,
            resource,
            browser,
            artifactId = id,
        )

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
            siteInfo(
                ArtifactItem(
                    id,
                    title,
                    ArtifactKind.Website,
                    parseArtifactTimestamp(createdAt),
                    thumbnail?.url,
                    isOwner = owner,
                ),
                sourceChatThreadId,
                site.url,
                site.id,
                site.deploymentVersion,
                webOrigin,
            )
        is ArtifactDetailVariant5 ->
            siteInfo(
                ArtifactItem(
                    id,
                    title,
                    ArtifactKind.Presentation,
                    parseArtifactTimestamp(createdAt),
                    isOwner = owner,
                ),
                sourceChatThreadId,
                site.url,
                site.id,
                site.deploymentVersion,
                webOrigin,
            )
        is ArtifactDetailVariant6 ->
            entry(
                id,
                title,
                ArtifactKind.SharedConversation,
                createdAt,
                sourceChatThreadId,
                ArtifactResource.Unsupported,
                webOrigin.toHttpUrlOrNull()?.threadShareUrl(sharedThreadId),
            )
    }
}
