package ai.okou.android.remotedevices

import java.net.URLEncoder
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

val RemoteDeviceItem.folderHost: RemoteDeviceConnectionInfo?
    get() = if (isAndroidHost) null else connections.firstOrNull()

sealed interface ComputerFolderResult {
    @Serializable
    data class Listing(
        val path: String,
        val homePath: String,
        val parentPath: String?,
        val directories: List<Directory>,
        val truncated: Boolean,
    ) : ComputerFolderResult

    @Serializable data class Directory(val name: String, val path: String)

    enum class Failure : ComputerFolderResult {
        Access,
        Offline,
        Unsupported,
        Disconnected,
        InvalidPath,
        Denied,
        Missing,
    }
}

internal suspend fun ComputerStream.requestDirectories(path: String?) {
    val query = path?.let { "?path=" + URLEncoder.encode(it, Charsets.UTF_8.name()) }.orEmpty()
    openService("fs")
    write(
        "GET /v1/fs/list$query HTTP/1.1\r\nHost: okou-node\r\nConnection: close\r\n\r\n"
            .encodeToByteArray(),
    )
}

internal suspend fun readDirectories(readChunk: suspend () -> ByteArray): ComputerFolderResult {
    // One level of up to 200 paths with headers and escaped names.
    val response = requireNotNull(readNodeResponse(readChunk, 2 * 1024 * 1024))
    return when (response.status) {
        200 ->
            Json.decodeFromString<ComputerFolderResult.Listing>(response.body).also {
                require(it.path.startsWith('/') && it.directories.size <= 200)
            }
        400,
        409 -> ComputerFolderResult.Failure.InvalidPath
        403 -> ComputerFolderResult.Failure.Denied
        404 -> ComputerFolderResult.Failure.Missing
        else -> ComputerFolderResult.Failure.Disconnected
    }
}
