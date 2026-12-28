package ai.okou.android.artifacts

import ai.okou.android.toJsonResponse
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.*
import okhttp3.mockwebserver.*
import okio.Buffer

fun buildZipBytes(vararg entries: Pair<String, ByteArray>) = buildZipBytes(entries.asList())

fun buildZipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zos ->
        for ((name, bytes) in entries) {
            zos.putNextEntry(ZipEntry(name))
            if (!name.endsWith("/")) zos.write(bytes)
            zos.closeEntry()
        }
    }
    return out.toByteArray()
}

fun textZip(vararg entries: Pair<String, String>): ByteArray =
    buildZipBytes(entries.map { (name, text) -> name to text.toByteArray(Charsets.UTF_8) })

fun MockWebServer.fileDetailResponse(
    id: String,
    title: String = "File $id",
    sourceChatId: String? = null,
    bytePath: String = "/artifact-bytes/$id",
    filename: String = "$id.md",
    contentType: String = "text/markdown",
    fileUrl: String = url(bytePath).toString(),
    fileId: String = id,
    size: Long = 40,
    createdAt: String = "2026-04-01T12:00:00.000Z",
    updatedAt: String = createdAt,
    previewImageUrl: String? = null,
): MockResponse {
    val cover = previewImageUrl?.let { """"$it"""" } ?: "null"
    val source = sourceChatId?.let { """"$it"""" } ?: "null"
    return """{"id":"$id","title":"$title","kind":"file","createdAt":"$createdAt","updatedAt":"$updatedAt","thumbnail":null,"sourceChatThreadId":$source,"file":{"id":"$fileId","filename":"$filename","contentType":"$contentType","size":$size,"url":"$fileUrl","previewImageUrl":$cover}}"""
        .toJsonResponse()
}

fun bytesResponse(bytes: ByteArray): MockResponse = MockResponse().setBody(Buffer().write(bytes))

class ArtifactFileRoutes(private val server: MockWebServer, private val sourceChatId: String) {
    private val routes = ConcurrentHashMap<String, () -> MockResponse>()

    fun file(
        id: String,
        filename: String,
        bytes: ByteArray,
        ref: String? = null,
        fileId: String = "file-$id",
        size: Long = bytes.size.toLong(),
        contentType: String = "application/zip",
        refContentType: String = contentType,
        date: String = "2026-12-10T10:00:00.000Z",
        path: String = "/artifact-bytes/$filename",
        downloadAllowed: Boolean = true,
        downloadPath: String? = null,
        downloadBody: (() -> MockResponse)? = null,
        deny: () -> Boolean = { false },
        body: (() -> MockResponse)? = null,
    ) {
        val fileUrl = ref?.let { "/artifacts/$it" } ?: server.url(path).toString()
        routes["/api/artifacts/catalog/$id"] = {
            if (deny()) MockResponse().setResponseCode(403)
            else
                server.fileDetailResponse(
                    id,
                    filename,
                    sourceChatId,
                    filename = filename,
                    contentType = contentType,
                    fileUrl = fileUrl,
                    fileId = fileId,
                    size = size,
                    createdAt = date,
                )
        }
        if (ref != null) {
            val dl = server.url(path)
            val refJson =
                """{"artifactId":"$id","url":"$dl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$dl","downloadAllowed":$downloadAllowed,"filename":"$filename","contentType":"$refContentType","target":{"kind":"file","id":"$fileId"}}"""
            routes["/api/artifact-references/$ref"] = { refJson.toJsonResponse() }
            if (downloadPath != null) {
                val downloadUrl = server.url(downloadPath)
                routes["/api/artifact-references/$ref/download"] = {
                    """{"kind":"file","filename":"$filename","contentType":"$refContentType","url":"$downloadUrl"}"""
                        .toJsonResponse()
                }
                routes[downloadPath] = downloadBody ?: { bytesResponse(bytes) }
            }
        }
        routes[path] = body ?: { bytesResponse(bytes) }
    }

    fun resolve(request: RecordedRequest): MockResponse? =
        request.requestUrl?.encodedPath?.let(routes::get)?.invoke()
}
