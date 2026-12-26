package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.UpdateWorkflowRequest
import ai.okou.android.api.generated.workflows.UpdateWorkflowRequestFilesItem
import ai.okou.android.api.generated.workflows.WorkflowDetail
import ai.okou.android.api.generated.workflows.WorkflowDetailFileContentsItem
import ai.okou.android.api.generated.workflows.WorkflowDetailFilesItem
import ai.okou.android.feature.workflows.R
import androidx.annotation.StringRes
import java.io.InputStream
import okio.utf8Size

internal const val MAX_WORKFLOW_FILES = 500
internal const val MAX_WORKFLOW_BYTES = 5 * 1024 * 1024

internal class WorkflowFileConflict(val latest: WorkflowDetail? = null) : Exception()

internal data class WorkflowFileBody(val text: String) {
    // Opening and refreshing a file also create drafts used only to reconcile the editor.
    val byteCount by lazy { text.takeIf { it.isWorkflowText() }?.utf8Size() }

    override fun toString() = "WorkflowFileBody"
}

internal sealed interface WorkflowFileTarget {
    val path: String

    data class New(override val path: String) : WorkflowFileTarget

    data class Existing(val file: WorkflowDetailFileContentsItem) : WorkflowFileTarget {
        override val path
            get() = file.path
    }

    // The original changed or disappeared. Keep its exact path and require review
    // of any file now at that path before replacing it.
    data class Conflict(override val path: String) : WorkflowFileTarget
}

// Compose displays pasted CR as zero width and LF as a space in a single-line field.
internal fun workflowInputPath(input: CharSequence): String =
    input.toString().replace("\r", "").replace('\n', ' ').trim()

private fun String.isChildOf(parent: String) = startsWith(parent) && getOrNull(parent.length) == '/'

// UTF-8 encoding replaces an unpaired surrogate with '?', which can alias another file.
internal fun String.isWorkflowText(): Boolean {
    var needsLowSurrogate = false
    for (char in this) {
        if (char == '\u0000' || char.isLowSurrogate() != needsLowSurrogate) return false
        needsLowSurrogate = char.isHighSurrogate()
    }
    return !needsLowSurrogate
}

@StringRes
internal fun workflowPathError(
    path: String,
    files: List<WorkflowDetailFilesItem> = emptyList(),
): Int? {
    if (
        path.length !in 1..256 ||
            path.isBlank() ||
            path == "SKILL.md" ||
            path.isChildOf("SKILL.md") ||
            ".." in path ||
            '\\' in path ||
            !path.isWorkflowText()
    )
        return R.string.workflow_invalid_path
    for (part in path.split('/')) {
        if (part.isEmpty() || part == ".") return R.string.workflow_invalid_path
        if (part.utf8Size() > 255) return R.string.workflow_file_segment_limit
    }
    if (files.any { it.path.isChildOf(path) || path.isChildOf(it.path) })
        return R.string.workflow_file_path_conflict
    return null
}

// Metadata records UTF-8 bytes. A replacement frees its previous slot and bytes.
internal fun WorkflowEdit.File.fitsFileLimits(files: List<WorkflowDetailFilesItem>): Boolean {
    val bytes = body.byteCount ?: return false
    var count = 1
    var remaining = MAX_WORKFLOW_BYTES.toLong()
    for (file in files) {
        if (file.path == path) continue
        count++
        remaining -= file.size.toLong()
    }
    return count <= MAX_WORKFLOW_FILES && bytes <= remaining
}

internal fun WorkflowDetail.completeFiles() = completeWorkflowFiles(files, fileContents)

// The API replaces all attachments. A metadata-only response must never empty a bundle.
internal fun completeWorkflowFiles(
    metadata: List<WorkflowDetailFilesItem>?,
    fileContents: List<WorkflowDetailFileContentsItem>?,
): List<WorkflowDetailFileContentsItem>? {
    if (metadata == null) return null
    val bodies = fileContents.orEmpty()
    if (bodies.size != metadata.size) return null
    val paths = bodies.mapTo(mutableSetOf()) { it.path }
    return bodies.takeIf { paths.size == metadata.size && metadata.all { paths.remove(it.path) } }
}

internal fun WorkflowDetail.fileUpdate(
    path: String,
    expected: String?,
    replacement: String?,
): UpdateWorkflowRequest {
    val current = completeFiles() ?: throw WorkflowFileConflict()
    val metadata = files.orEmpty().associateBy { it.path }
    if (
        fileContents == null ||
            current.any { it.content.utf8Size().toDouble() != metadata[it.path]?.size }
    )
        throw WorkflowFileConflict()
    // Only a complete, byte-checked response can replace the detail on conflict.
    if (current.find { it.path == path }?.content != expected) throw WorkflowFileConflict(this)
    val files =
        current
            .filterNot { it.path == path }
            .map { UpdateWorkflowRequestFilesItem(it.path, it.content) }
            .toMutableList()
    if (replacement != null) {
        if (workflowPathError(path, this.files.orEmpty()) != null || !replacement.isWorkflowText())
            throw WorkflowFileConflict(this)
        files.add(UpdateWorkflowRequestFilesItem(path, replacement))
    }
    if (
        files.size > MAX_WORKFLOW_FILES ||
            files.sumOf { it.content.utf8Size() } > MAX_WORKFLOW_BYTES
    )
        throw WorkflowFileConflict(this)
    return UpdateWorkflowRequest(files = files)
}

internal fun InputStream.readWorkflowText(): String {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    val bytes = java.io.ByteArrayOutputStream()
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        require(bytes.size() + count <= MAX_WORKFLOW_BYTES)
        bytes.write(buffer, 0, count)
    }
    return bytes.toByteArray().decodeToString(throwOnInvalidSequence = true).also {
        require('\u0000' !in it)
    }
}
