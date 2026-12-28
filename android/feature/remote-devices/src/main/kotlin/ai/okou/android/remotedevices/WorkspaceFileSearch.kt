package ai.okou.android.remotedevices

import java.net.URLEncoder
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val SearchLimit = 8
internal const val MaxWorkspaceFilePathLength = 4096

@Serializable data class WorkspaceFileMatch(val path: String, val kind: String)

@Serializable
private data class SearchResponse(val items: List<WorkspaceFileMatch>, val truncated: Boolean)

internal suspend fun ComputerStream.requestWorkspaceFiles(root: String, query: String) {
    fun encode(value: String) = URLEncoder.encode(value, Charsets.UTF_8.name())
    val path = "/v1/fs/search?workspace=${encode(root)}&q=${encode(query)}&limit=$SearchLimit"
    openService("fs")
    write("GET $path HTTP/1.1\r\nHost: okou-node\r\nConnection: close\r\n\r\n".encodeToByteArray())
}

internal suspend fun readWorkspaceFiles(
    readChunk: suspend () -> ByteArray,
): List<WorkspaceFileMatch> {
    // Eight 4096-character paths even if escaped as six-byte JSON sequences, plus headers.
    val body = requireNotNull(readNodeJson(readChunk, 256 * 1024))
    val items = Json.decodeFromString<SearchResponse>(body).items
    require(items.size <= SearchLimit)
    for ((path, kind) in items) {
        require(kind == "file" || kind == "directory")
        require(path.length in 1..MaxWorkspaceFilePathLength && '\u0000' !in path)
        require(path.split('/').none { it.isEmpty() || it == "." || it == ".." })
    }
    return items.distinct()
}
