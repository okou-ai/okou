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

const val FALLBACK_BINARY_MIME_TYPE = "application/octet-stream"

val packageInstallerMimeTypes = setOf("application/vnd.android.package-archive")

val packageInstallerExtensions = setOf("apk", "xapk", "apkm", "apks")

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
        "html" to "text/html",
        "htm" to "text/html",
        "apk" to "application/vnd.android.package-archive",
    )

private val concreteMimePattern = Regex("^[a-z0-9!#\$&^_.+-]+/[a-z0-9!#\$&^_.+-]+$")

private fun String.normalizedBaseMime(): String =
    substringBefore(';').filterNot { it.isISOControl() }.trim().lowercase(Locale.ROOT)

/** Normalizes [contentType] to a concrete lowercase `type/subtype`, or returns `null`. */
fun normalizeConcreteMimeType(contentType: String): String? =
    contentType.normalizedBaseMime().takeIf { concreteMimePattern.matches(it) }

private fun String.sanitizedBasename(): String =
    substringAfterLast('/').substringAfterLast('\\').filterNot { it.isISOControl() }.trim()

private fun String.normalizedExtension(): String {
    val name = sanitizedBasename()
    val dot = name.lastIndexOf('.')
    return if (dot < 0 || dot == name.lastIndex) ""
    else name.substring(dot + 1).lowercase(Locale.ROOT)
}

/** Returns a safe basename for external handoff labels, prompts, and exported files. */
fun sanitizeExternalFilename(filename: String, fallback: String = "artifact"): String =
    filename.sanitizedBasename().takeUnless { it.isBlank() || it == "." || it == ".." } ?: fallback

/** Returns a safe basename for external handoff labels and confirmation prompts. */
fun sanitizeExternalOpenDisplayName(filename: String): String = sanitizeExternalFilename(filename)

/**
 * Returns true when opening [contentType] / [filename] via `Intent.ACTION_VIEW` can invoke
 * Android's package installer or a split-APK installer. Because the app declares
 * `REQUEST_INSTALL_PACKAGES` for its own signed self-updater, callers must obtain explicit user
 * confirmation before staging or launching external handoff for these payloads.
 */
fun requiresPackageInstallConfirmation(contentType: String, filename: String): Boolean {
    val rawMime = contentType.normalizedBaseMime()
    if (rawMime in packageInstallerMimeTypes) return true
    val ext = filename.normalizedExtension()
    if (ext in packageInstallerExtensions) return true
    val resolvedMime = resolveExternalOpenMimeType(contentType, filename)
    return resolvedMime in packageInstallerMimeTypes
}

/**
 * Resolves a concrete MIME type for `Intent.ACTION_VIEW` external-app handoff when stored metadata
 * is generic `application/octet-stream` or empty.
 */
fun resolveExternalOpenMimeType(contentType: String, filename: String): String {
    val normalized = normalizeConcreteMimeType(contentType)
    if (normalized != null && normalized != FALLBACK_BINARY_MIME_TYPE) {
        return normalized
    }
    archiveMimeTypeForFilename(filename.sanitizedBasename())?.let {
        return it
    }
    val ext = filename.normalizedExtension()
    if (ext.isNotEmpty()) {
        externalOpenExtensionMimeTypes[ext]?.let {
            return it
        }
        documentExtensionMimeTypes[ext]?.let {
            return it
        }
        val osMapped = runCatching {
            MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(ext)
        }
            .getOrNull()
            ?.let(::normalizeConcreteMimeType)
            ?.takeIf { it != FALLBACK_BINARY_MIME_TYPE }
        val mapped = osMapped ?: supplementalMediaMimeTypeForExtension(ext)
        if (mapped != null) return mapped
    }
    return FALLBACK_BINARY_MIME_TYPE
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
        val name = sanitizeExternalOpenDisplayName(filename)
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
        val mime = normalizeConcreteMimeType(contentType) ?: FALLBACK_BINARY_MIME_TYPE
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
 * Hands a read-only `content://` [uri] to an external Android viewer via `Intent.ACTION_VIEW` with
 * a concrete resolved MIME type and matching `ClipData`. Package installer payloads fail closed
 * with [ArtifactOpenResult.Denied] unless [allowPackageInstall] is explicitly `true`.
 */
fun launchExternalOpenIntent(
    context: Context,
    uri: Uri,
    filename: String,
    contentType: String,
    allowPackageInstall: Boolean = false,
): ArtifactOpenResult {
    if (!allowPackageInstall && requiresPackageInstallConfirmation(contentType, filename)) {
        return ArtifactOpenResult.Denied
    }
    val mime = resolveExternalOpenMimeType(contentType, filename)
    val label = sanitizeExternalOpenDisplayName(filename)
    val view =
        Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            clipData = ClipData(label, arrayOf(mime), ClipData.Item(uri))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    return try {
        context.startActivity(view)
        ArtifactOpenResult.Opened
    } catch (_: ActivityNotFoundException) {
        ArtifactOpenResult.NoApp
    } catch (_: SecurityException) {
        ArtifactOpenResult.Denied
    }
}

/**
 * Stages an authorized original copy in `ArtifactShareFileProvider` and hands a read-only
 * `content://` URI to an external Android viewer via `Intent.ACTION_VIEW`. Package installer
 * payloads fail closed with [ArtifactOpenResult.Denied] before staging unless [allowPackageInstall]
 * is explicitly `true`.
 */
suspend fun openOriginalFile(
    context: Context,
    filename: String,
    contentType: String,
    canCommit: () -> Boolean = { true },
    allowPackageInstall: Boolean = false,
    prepare: suspend (File) -> ArtifactSaveResult,
): ArtifactOpenResult {
    if (!allowPackageInstall && requiresPackageInstallConfirmation(contentType, filename)) {
        return ArtifactOpenResult.Denied
    }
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
        val outcome =
            launchExternalOpenIntent(
                context = context,
                uri = uri,
                filename = name,
                contentType = contentType,
                allowPackageInstall = allowPackageInstall,
            )
        (outcome == ArtifactOpenResult.Opened) to outcome
    }
}
