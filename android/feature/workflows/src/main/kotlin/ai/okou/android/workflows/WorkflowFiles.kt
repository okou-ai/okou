package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.UpdateWorkflowRequest
import ai.okou.android.api.generated.workflows.UpdateWorkflowRequestFilesItem
import ai.okou.android.api.generated.workflows.WorkflowDetail
import ai.okou.android.api.generated.workflows.WorkflowDetailFileContentsItem
import java.io.InputStream

internal const val MAX_WORKFLOW_FILES = 500
internal const val MAX_WORKFLOW_BYTES = 5 * 1024 * 1024

internal class WorkflowFileConflict : Exception()

internal fun validWorkflowPath(path: String): Boolean =
    path.length in 1..256 &&
        path.isNotBlank() &&
        path != "SKILL.md" &&
        ".." !in path &&
        '\\' !in path &&
        '\u0000' !in path &&
        path.split('/').none { it.isEmpty() || it == "." }

// The API replaces all attachments. A metadata-only response must never empty a bundle.
internal fun WorkflowDetail.completeFiles(): List<WorkflowDetailFileContentsItem>? {
    val metadata = files ?: return null
    val bodies = fileContents.orEmpty()
    if (bodies.size != metadata.size) return null
    val paths = bodies.mapTo(mutableSetOf()) { it.path }
    return bodies.takeIf { paths.size == metadata.size && metadata.all { it.path in paths } }
}

internal fun WorkflowDetail.fileUpdate(
    path: String,
    expected: String?,
    replacement: String?,
): UpdateWorkflowRequest {
    val current = completeFiles() ?: throw WorkflowFileConflict()
    if (current.find { it.path == path }?.content != expected) throw WorkflowFileConflict()
    val files =
        current
            .filterNot { it.path == path }
            .map { UpdateWorkflowRequestFilesItem(it.path, it.content) }
            .toMutableList()
    if (replacement != null) {
        require(validWorkflowPath(path) && '\u0000' !in replacement)
        require(files.none { it.path.startsWith("$path/") || path.startsWith(it.path + "/") })
        files.add(UpdateWorkflowRequestFilesItem(path, replacement))
    }
    require(
        files.size <= MAX_WORKFLOW_FILES &&
            files.sumOf { it.content.encodeToByteArray().size.toLong() } <= MAX_WORKFLOW_BYTES,
    )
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
