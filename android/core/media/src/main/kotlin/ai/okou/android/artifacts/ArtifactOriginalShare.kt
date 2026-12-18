package ai.okou.android.artifacts

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class ArtifactShareFileProvider : FileProvider()

enum class ArtifactOpenResult {
    Opened,
    NoApp,
    Denied,
    Failed,
}

private val blockedExternalOpenMimeTypes = setOf("application/vnd.android.package-archive")

private val blockedExternalOpenExtensions = setOf("apk", "xapk", "apkm", "apks")

private val externalOpenExtensionMimeTypes =
    mapOf(
        "doc" to "application/msword",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.ms-excel",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" to "application/vnd.ms-powerpoint",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "odt" to "application/vnd.oasis.opendocument.text",
        "ods" to "application/vnd.oasis.opendocument.spreadsheet",
        "odp" to "application/vnd.oasis.opendocument.presentation",
        "rtf" to "application/rtf",
        "epub" to "application/epub+zip",
        "pdf" to "application/pdf",
        "zip" to "application/zip",
        "jar" to "application/java-archive",
        "war" to "application/java-archive",
        "ear" to "application/java-archive",
        "aar" to "application/zip",
        "whl" to "application/zip",
        "egg" to "application/zip",
        "cbz" to "application/vnd.comicbook+zip",
        "nupkg" to "application/zip",
        "vsix" to "application/zip",
        "xpi" to "application/x-xpinstall",
        "ipa" to "application/zip",
        "tar" to "application/x-tar",
        "tgz" to "application/gzip",
        "gz" to "application/gzip",
        "html" to "text/html",
        "htm" to "text/html",
        "ts" to "text/plain",
    )

private val concreteMimePattern = Regex("^[a-z0-9!#\$&^_.+-]+/[a-z0-9!#\$&^_.+-]+$")

private fun String.normalizedBaseMime(): String =
    substringBefore(';').filterNot { it.isISOControl() }.trim().lowercase(Locale.ROOT)

private fun String.sanitizedBasename(): String =
    substringAfterLast('/').substringAfterLast('\\').filterNot { it.isISOControl() }.trim()

private fun String.normalizedExtension(): String {
    val name = sanitizedBasename()
    val dot = name.lastIndexOf('.')
    return if (dot < 0 || dot == name.lastIndex) ""
    else name.substring(dot + 1).lowercase(Locale.ROOT)
}

/**
 * Blocks Android package installer payloads from arbitrary `ACTION_VIEW` handoff because the app
 * holds `REQUEST_INSTALL_PACKAGES` for its own signed self-updater.
 */
fun canOpenOriginalExternally(contentType: String, filename: String): Boolean {
    val rawMime = contentType.normalizedBaseMime()
    if (rawMime in blockedExternalOpenMimeTypes) return false
    val ext = filename.normalizedExtension()
    if (ext in blockedExternalOpenExtensions) return false
    val resolvedMime = resolveExternalOpenMimeType(contentType, filename)
    return resolvedMime !in blockedExternalOpenMimeTypes
}

/**
 * Resolves a concrete MIME type for `Intent.ACTION_VIEW` external-app handoff when stored metadata
 * is generic `application/octet-stream` or empty.
 */
fun resolveExternalOpenMimeType(contentType: String, filename: String): String {
    val normalized = contentType.normalizedBaseMime()
    if (concreteMimePattern.matches(normalized) && normalized != "application/octet-stream") {
        return normalized
    }
    val ext = filename.normalizedExtension()
    if (ext.isNotEmpty()) {
        externalOpenExtensionMimeTypes[ext]?.let {
            return it
        }
        val mapped = runCatching {
            MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(ext)
        }
            .getOrNull()
            ?.normalizedBaseMime()
            ?.takeIf { concreteMimePattern.matches(it) && it != "application/octet-stream" }
        if (mapped != null) return mapped
    }
    return "application/octet-stream"
}

private suspend fun <T> stageOriginalFile(
    context: Context,
    filename: String,
    canCommit: () -> Boolean = { true },
    prepare: suspend (File) -> ArtifactSaveResult,
    onPrepareFailure: (ArtifactSaveResult) -> T,
    handoff: (uri: Uri, displayName: String) -> Pair<Boolean, T>,
): T {
    if (!canCommit()) return onPrepareFailure(ArtifactSaveResult.Denied)
    var directory: File? = null
    var handedOff = false
    try {
        val name =
            filename.sanitizedBasename().takeUnless {
                it.isBlank() || it == "." || it == ".."
            } ?: "artifact"
        val extension =
            name.substringAfterLast('.', "").takeIf {
                it.length in 1..16 &&
                    it.all { char -> char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' }
            }
        val copy =
            withContext(Dispatchers.IO) {
                val cache = File(context.cacheDir, "artifact-shares")
                check(cache.mkdirs() || cache.isDirectory)
                val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)
                cache
                    .listFiles()
                    ?.filter { it.lastModified() < cutoff }
                    ?.forEach { it.deleteRecursively() }
                File(cache, UUID.randomUUID().toString()).let {
                    check(it.mkdir())
                    directory = it
                    File(it, if (extension == null) "original" else "original.$extension")
                }
            }
        val result = prepare(copy)
        if (result != ArtifactSaveResult.Saved) return onPrepareFailure(result)
        currentCoroutineContext().ensureActive()
        if (!canCommit()) return onPrepareFailure(ArtifactSaveResult.Denied)
        val uri =
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.artifact-shares",
                copy,
                name,
            )
        val (launched, outcome) = handoff(uri, name)
        handedOff = launched
        return outcome
    } finally {
        if (!handedOff) {
            withContext(NonCancellable + Dispatchers.IO) { directory?.deleteRecursively() }
        }
    }
}

/**
 * The chooser owns each successful grant. Cache cleanup leaves time for the receiver to read it.
 */
suspend fun shareOriginalFile(
    context: Context,
    filename: String,
    contentType: String,
    canCommit: () -> Boolean = { true },
    prepare: suspend (File) -> ArtifactSaveResult,
): ArtifactSaveResult =
    stageOriginalFile(
        context = context,
        filename = filename,
        canCommit = canCommit,
        prepare = prepare,
        onPrepareFailure = { it },
    ) { uri, name ->
        val mime =
            contentType.substringBefore(';').trim().takeIf { '/' in it }
                ?: "application/octet-stream"
        val send =
            Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData(name, arrayOf(mime), ClipData.Item(uri))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        context.startActivity(Intent.createChooser(send, null))
        true to ArtifactSaveResult.Saved
    }

/**
 * Stages an authorized original copy in `ArtifactShareFileProvider` and hands a read-only
 * `content://` URI to an external Android viewer via `Intent.ACTION_VIEW`.
 */
suspend fun openOriginalFile(
    context: Context,
    filename: String,
    contentType: String,
    canCommit: () -> Boolean = { true },
    prepare: suspend (File) -> ArtifactSaveResult,
): ArtifactOpenResult {
    if (!canOpenOriginalExternally(contentType, filename)) return ArtifactOpenResult.NoApp
    val mime = resolveExternalOpenMimeType(contentType, filename)
    return stageOriginalFile(
        context = context,
        filename = filename,
        canCommit = canCommit,
        prepare = prepare,
        onPrepareFailure = { result ->
            when (result) {
                ArtifactSaveResult.Denied -> ArtifactOpenResult.Denied
                ArtifactSaveResult.Saving,
                ArtifactSaveResult.Saved,
                ArtifactSaveResult.Failed -> ArtifactOpenResult.Failed
            }
        },
    ) { uri, name ->
        val view =
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                clipData = ClipData(name, arrayOf(mime), ClipData.Item(uri))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        try {
            context.startActivity(view)
            true to ArtifactOpenResult.Opened
        } catch (_: ActivityNotFoundException) {
            false to ArtifactOpenResult.NoApp
        } catch (_: SecurityException) {
            false to ArtifactOpenResult.Denied
        }
    }
}
