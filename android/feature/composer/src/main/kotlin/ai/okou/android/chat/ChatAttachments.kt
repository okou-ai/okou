package ai.okou.android.chat

import ai.okou.android.api.FALLBACK_BINARY_MIME_TYPE
import ai.okou.android.api.MaxChatAttachmentBytes
import ai.okou.android.artifacts.ArtifactDocumentFormat
import ai.okou.android.artifacts.archiveFormatForFilename
import ai.okou.android.artifacts.artifactDocumentFormat
import ai.okou.android.artifacts.artifactFileTypeForFilename
import ai.okou.android.artifacts.detectArchiveFormat
import ai.okou.android.artifacts.isPreviewableDocument
import ai.okou.android.artifacts.isSqliteCandidate
import ai.okou.android.artifacts.isSvgDocument
import ai.okou.android.artifacts.probeImageHeader
import ai.okou.android.artifacts.sqliteMimeTypeForFilename
import android.content.ContentResolver
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

internal const val AttachmentOnlyPrompt = "(see attached files)"

@Serializable
data class DraftChatAttachment(
    val key: String,
    val filename: String,
    val contentType: String,
    val size: Long? = null,
    val staged: Boolean = false,
    val reference: ChatAttachmentReference? = null,
    val failure: AttachmentFailure? = null,
    val voice: Boolean = false,
) {
    val canRetryUpload: Boolean
        get() = staged && failure == AttachmentFailure.UploadFailed
}

fun ChatAttachmentReference.restoredAttachment() =
    DraftChatAttachment(
        UUID.randomUUID().toString(),
        filename,
        contentType,
        size,
        reference = this,
        voice = voice,
    )

@Serializable
enum class AttachmentFailure {
    TooLarge,
    SourceUnavailable,
    UploadFailed,
}

interface ChatAttachmentService {
    suspend fun uploadChatAttachment(
        file: File,
        attachment: DraftChatAttachment,
        progress: (Int) -> Unit,
    ): ChatAttachmentReference

    suspend fun saveAttachmentDraft(
        target: ServerDraftTarget,
        text: String,
        attachments: List<ChatAttachmentReference>,
    )
}

fun DraftChatAttachment.resolvedContentType(): String =
    resolveAttachmentContentType(contentType, filename)

val DraftChatAttachment.isAttachmentPdf: Boolean
    get() = resolvedContentType().isAttachmentPdf

internal class AttachmentSourceUnavailable(cause: Exception? = null) :
    IOException("The selected attachment is no longer readable", cause)

internal class AttachmentTooLarge : IOException("The selected attachment exceeds 512 MiB")

private const val MaxAttachmentFilenameLength = 255
private const val MaxAttachmentMimeLength = 200

private val SupplementalMimeExtensions =
    mapOf(
        "image/avif" to "avif",
        "image/heic" to "heic",
        "image/heic-sequence" to "heics",
        "image/heif" to "heif",
        "image/heif-sequence" to "heifs",
        "image/svg+xml" to "svg",
        "image/webp" to "webp",
        "image/x-adobe-dng" to "dng",
        "video/ogg" to "ogv",
        "video/x-flv" to "flv",
        "video/x-matroska" to "mkv",
        "audio/opus" to "opus",
        "audio/x-matroska" to "mka",
        "text/markdown" to "md",
        "application/vnd.sqlite3" to "sqlite",
        "application/x-sqlite3" to "sqlite",
        "application/sqlite3" to "sqlite",
    )

internal fun String?.isCursorMimeType(): Boolean {
    val normalized = this?.substringBefore(';')?.trim()?.lowercase(Locale.US) ?: return false
    return normalized.startsWith("vnd.android.cursor.item/") ||
        normalized.startsWith("vnd.android.cursor.dir/")
}

internal fun String?.toConcreteMimeType(): String? {
    val normalized =
        this?.substringBefore(';')?.trim()?.lowercase(Locale.US)?.takeIf {
            it.isNotEmpty() && it.length <= MaxAttachmentMimeLength
        } ?: return null
    val slash = normalized.indexOf('/')
    if (slash <= 0 || slash == normalized.lastIndex || normalized.indexOf('/', slash + 1) >= 0) {
        return null
    }
    val type = normalized.substring(0, slash)
    val subtype = normalized.substring(slash + 1)
    if (type == "*" || subtype == "*" || subtype.contains('*')) return null
    if (normalized.isCursorMimeType()) return null
    return normalized
}

internal fun String?.toSpecificMimeType(): String? =
    toConcreteMimeType()?.takeUnless { it == FALLBACK_BINARY_MIME_TYPE }

internal fun mimeTypeFromFilename(filename: String?): String? {
    val name = filename?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val known = artifactFileTypeForFilename(FALLBACK_BINARY_MIME_TYPE, name).toSpecificMimeType()
    if (known != null) return known
    val dot = name.lastIndexOf('.')
    if (dot < 0 || dot == name.lastIndex) return null
    val ext = name.substring(dot + 1).lowercase(Locale.US)
    if (ext.isEmpty() || ext.any { !it.isLetterOrDigit() }) return null
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext).toSpecificMimeType()
}

private fun isMpegTransportStreamMime(mimeType: String?): Boolean =
    mimeType.equals("video/mp2t", ignoreCase = true) ||
        mimeType.equals("video/mp2ts", ignoreCase = true)

internal fun extensionForMimeType(mimeType: String): String? {
    val specific = mimeType.toSpecificMimeType() ?: return null
    if (isMpegTransportStreamMime(specific)) return "m2ts"
    return MimeTypeMap.getSingleton()
        .getExtensionFromMimeType(specific)
        ?.lowercase(Locale.US)
        ?.takeIf { it.isNotBlank() } ?: SupplementalMimeExtensions[specific]
}

fun normalizeAttachmentFilename(rawName: String?, resolvedMime: String): String {
    val base =
        rawName?.trim()?.takeIf { it.isNotEmpty() }?.take(MaxAttachmentFilenameLength)
            ?: "attachment"
    val derivedExt = extensionForMimeType(resolvedMime) ?: return base
    val resolvedDocumentFormat = artifactDocumentFormat(resolvedMime, base)
    if (
        resolvedDocumentFormat != ArtifactDocumentFormat.PlainText &&
            resolvedDocumentFormat == artifactDocumentFormat(FALLBACK_BINARY_MIME_TYPE, base)
    ) {
        return base
    }
    val resolvedArchiveFormat = detectArchiveFormat(resolvedMime, base)
    if (resolvedArchiveFormat != null && resolvedArchiveFormat == archiveFormatForFilename(base)) {
        return base
    }
    if (isSqliteCandidate(resolvedMime, base) && sqliteMimeTypeForFilename(base) != null) {
        return base
    }
    val dot = base.lastIndexOf('.')
    val currentExt =
        if (dot > 0 && dot < base.lastIndex) base.substring(dot + 1).lowercase(Locale.US) else null
    if (currentExt != null) {
        if (currentExt == derivedExt) return base
        val currentMime = mimeTypeFromFilename(base)
        if (currentMime.equals(resolvedMime, ignoreCase = true)) return base
        if (
            isMpegTransportStreamMime(resolvedMime) &&
                (currentExt == "ts" || isMpegTransportStreamMime(currentMime))
        ) {
            return base
        }
        if (
            resolvedMime.equals("text/plain", ignoreCase = true) &&
                currentExt.length <= 8 &&
                currentExt.all { it.isLetterOrDigit() }
        ) {
            return base
        }
    } else if (
        resolvedMime.equals("text/plain", ignoreCase = true) &&
            isPreviewableDocument(FALLBACK_BINARY_MIME_TYPE, base)
    ) {
        return base
    }
    val suffix = ".$derivedExt"
    val stemMax = (MaxAttachmentFilenameLength - suffix.length).coerceAtLeast(1)
    return base.take(stemMax) + suffix
}

internal fun sniffStagedImageMimeType(file: File): String? {
    val fromBitmapFactory =
        try {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, options)
            options.outMimeType.toSpecificMimeType()
        } catch (_: Throwable) {
            null
        }
    if (fromBitmapFactory != null) return fromBitmapFactory
    probeImageHeader(file)?.mimeType.toSpecificMimeType()?.let {
        return it
    }
    return if (isSvgDocument(file)) "image/svg+xml" else null
}

internal data class ResolvedAttachmentMetadata(
    val source: IncomingAttachmentSource,
    val attachment: DraftChatAttachment,
    val sniffStagedImage: Boolean = false,
)

internal fun finalizeStagedAttachment(
    attachment: DraftChatAttachment,
    file: File,
    size: Long,
    sniffStagedImage: Boolean = false,
): DraftChatAttachment {
    val currentMime = attachment.contentType.toSpecificMimeType()
    val sniffedMime =
        if (currentMime == null || sniffStagedImage) sniffStagedImageMimeType(file) else null
    val resolvedMime = sniffedMime ?: currentMime ?: FALLBACK_BINARY_MIME_TYPE
    val resolvedFilename =
        if (resolvedMime == attachment.contentType) attachment.filename
        else normalizeAttachmentFilename(attachment.filename, resolvedMime)
    return attachment.copy(
        staged = true,
        size = size,
        contentType = resolvedMime,
        filename = resolvedFilename,
    )
}

// A clipboard database row is only a file if the provider offers a concrete stream.
private fun ContentResolver.clipCursorStreams(uri: Uri): Array<out String>? =
    try {
        getStreamTypes(uri, "*/*")?.takeIf { types ->
            types.any { it.toConcreteMimeType() != null }
        }
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

internal suspend fun ContentResolver.resolveAttachmentMetadata(
    source: IncomingAttachmentSource,
): ResolvedAttachmentMetadata? {
    // A blocking provider call can return after Clear draft. Stop before the next one.
    val context = currentCoroutineContext()
    val uri = source.uri
    var filename = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    var size: Long? = null
    var rawType: String? = null
    var resolvedType: String? = null
    var failure: AttachmentFailure? = null
    try {
        context.ensureActive()
        rawType =
            try {
                source.clip?.previousType ?: IntakeProbe.type(this, uri)
            } catch (error: IllegalArgumentException) {
                if (source.clip != null) return null
                throw error
            }
        resolvedType = rawType.toSpecificMimeType()
        if (resolvedType == null) {
            context.ensureActive()
            val streams =
                if (source.clip != null && rawType.isCursorMimeType())
                    clipCursorStreams(uri) ?: return null
                else getStreamTypes(uri, "*/*")
            resolvedType = streams?.firstNotNullOfOrNull { it.toSpecificMimeType() }
        }
        context.ensureActive()
        IntakeProbe.span("query") {
                IntakeProbe.queries.incrementAndGet()
                if (IntakeProbe.mode == "fail") throw SecurityException("fixture permission loss")
                query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                    null,
                    null,
                    null,
                )
            }
            ?.use { cursor ->
                context.ensureActive()
                if (cursor.moveToFirst()) {
                    val name = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val bytes = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (name >= 0 && !cursor.isNull(name)) {
                        cursor
                            .getString(name)
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                            ?.let {
                                filename = it
                            }
                    }
                    if (bytes >= 0 && !cursor.isNull(bytes))
                        size = cursor.getLong(bytes).takeIf { it >= 0 }
                }
            }
    } catch (_: SecurityException) {
        failure = AttachmentFailure.SourceUnavailable
    } catch (_: IllegalArgumentException) {
        failure = AttachmentFailure.SourceUnavailable
    }
    val wildcardFamily =
        rawType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase(Locale.US)
            ?.takeIf { it.endsWith("/*") && it != "*/*" }
            ?.substringBefore('/')
    fun String.matchesWildcardFamily(): Boolean =
        wildcardFamily == null || startsWith("$wildcardFamily/", ignoreCase = true)

    val specificClipHint =
        source.clip?.mimeHint.toSpecificMimeType()?.takeIf { it.matchesWildcardFamily() }
    val authoritativeMime = resolvedType ?: specificClipHint
    val extensionMime = mimeTypeFromFilename(filename)?.takeIf { it.matchesWildcardFamily() }
    val contentType = authoritativeMime ?: extensionMime ?: FALLBACK_BINARY_MIME_TYPE
    val normalizedName = normalizeAttachmentFilename(filename, contentType)
    return ResolvedAttachmentMetadata(
        source = source,
        attachment =
            DraftChatAttachment(
                UUID.randomUUID().toString(),
                normalizedName,
                contentType,
                size,
                failure =
                    if ((size ?: 0) > MaxChatAttachmentBytes) AttachmentFailure.TooLarge
                    else failure,
            ),
        sniffStagedImage =
            authoritativeMime == null && (wildcardFamily == null || wildcardFamily == "image"),
    )
}

/** The file becomes recoverable only after the entire bounded copy is committed. */
internal suspend fun ContentResolver.stageChatAttachment(
    metadata: ResolvedAttachmentMetadata,
    file: File,
): DraftChatAttachment {
    if (IntakeProbe.separateStages) {
        val size =
            withContext(Dispatchers.IO) {
                IntakeProbe.span("copy") { copyChatAttachment(metadata.source.uri, file) }
            }
        return withContext(Dispatchers.IO) {
            finalizeStagedAttachment(metadata.attachment, file, size, metadata.sniffStagedImage)
        }
    }
    return withContext(Dispatchers.IO) {
        val size = IntakeProbe.span("copy") { copyChatAttachment(metadata.source.uri, file) }
        finalizeStagedAttachment(metadata.attachment, file, size, metadata.sniffStagedImage)
    }
}

private suspend fun ContentResolver.copyChatAttachment(uri: Uri, file: File): Long {
    val directory = checkNotNull(file.parentFile)
    val copying = directory.resolve("${file.name}.copy")
    if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory)
        throw IOException("Cannot create attachment cache")
    return try {
        val source =
            try {
                openInputStream(uri) ?: throw AttachmentSourceUnavailable()
            } catch (error: FileNotFoundException) {
                throw AttachmentSourceUnavailable(error)
            } catch (error: SecurityException) {
                throw AttachmentSourceUnavailable(error)
            } catch (error: IllegalArgumentException) {
                throw AttachmentSourceUnavailable(error)
            }
        val size = source.use { input ->
            copying.outputStream().buffered().use { output ->
                var written = 0L
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read =
                        try {
                            input.read(buffer)
                        } catch (error: IOException) {
                            throw AttachmentSourceUnavailable(error)
                        }
                    if (read < 0) break
                    written += read
                    if (written > MaxChatAttachmentBytes) throw AttachmentTooLarge()
                    output.write(buffer, 0, read)
                }
                written
            }
        }
        currentCoroutineContext().ensureActive()
        if (!copying.renameTo(file)) throw IOException("Cannot commit attachment staging")
        size
    } finally {
        copying.delete()
    }
}

internal fun cameraCaptureFilename(epochMillis: Long = System.currentTimeMillis()): String {
    val stamp = SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.ROOT).format(Date(epochMillis))
    return "Photo $stamp.jpg"
}

/**
 * Moves a captured temporary photo into the workspace attachment cache, falling back to a bounded
 * copy when same-filesystem rename is unavailable.
 */
internal suspend fun moveCapturedAttachment(
    source: File,
    destination: File,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
): Long =
    withContext(dispatcher) {
        val directory = checkNotNull(destination.parentFile)
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory)
            throw IOException("Cannot create attachment cache")
        if (!source.isFile) throw AttachmentSourceUnavailable()
        val size = source.length()
        if (size <= 0L) throw AttachmentSourceUnavailable()
        if (size > MaxChatAttachmentBytes) throw AttachmentTooLarge()
        if (source.renameTo(destination)) return@withContext size
        val copying = directory.resolve("${destination.name}.copy")
        try {
            val copied =
                source.inputStream().use { input ->
                    copying.outputStream().buffered().use { output ->
                        var written = 0L
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            written += read
                            if (written > MaxChatAttachmentBytes) throw AttachmentTooLarge()
                            output.write(buffer, 0, read)
                        }
                        written
                    }
                }
            currentCoroutineContext().ensureActive()
            if (copied <= 0L) throw AttachmentSourceUnavailable()
            if (!copying.renameTo(destination))
                throw IOException("Cannot commit attachment staging")
            source.delete()
            copied
        } finally {
            copying.delete()
        }
    }
