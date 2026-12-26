package ai.okou.android.remotedevices

import ai.okou.android.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class WorkspaceFileSearchTest {
    @Test
    fun aDeniedConnectionOnlyRequestsFilesystemAccessToTheProjectHost() = runTest {
        assertDeniedTicket("11111111-1111-4111-8111-111111111111", "svc:fs") { host ->
            searchWorkspaceFiles(RuntimeEnvironment.getApplication(), host, "/private", "secret") {}
        }
    }

    @Test
    fun directoryRequestsStartAtHomeAndEncodeSelectedPaths() = runTest {
        assertDeniedTicket("11111111-1111-4111-8111-111111111111", "svc:fs") { host ->
            listDirectories(RuntimeEnvironment.getApplication(), host, null) {}
        }
        for ((path, expected) in
            listOf(null to "", "/My 工作/a+b " to "?path=%2FMy+%E5%B7%A5%E4%BD%9C%2Fa%2Bb+")) {
            val reply = WireFixture()
            reply.writeFrame(json("""{"type":"opened"}"""))
            val stream = WireFixture(reply.sent)
            stream.requestDirectories(path)
            val request = WireFixture(stream.sent)
            assertEquals(json("""{"target":"svc:control","operation":"fs"}"""), request.readFrame())
            assertEquals(
                "/v1/fs/list$expected",
                stream.sent.decodeToString().substringAfter("GET ").substringBefore(' '),
            )
        }
    }

    @Test
    fun directoryReadsKeepTheResolvedRootAndDistinguishAccessErrors() = runTest {
        suspend fun listing(status: Int, body: String = ""): ComputerFolderResult {
            val chunks = listOf("HTTP/1.1 $status Result\r\n", "\r\n$body", "").iterator()
            return readDirectories { chunks.next().encodeToByteArray() }
        }
        val root =
            listing(
                200,
                """{"path":"/","homePath":"/Users/you","parentPath":null,"directories":[{"name":"Users","path":"/Users"}],"truncated":true}""",
            )
        assertEquals(
            ComputerFolderResult.Listing(
                "/",
                "/Users/you",
                null,
                listOf(ComputerFolderResult.Directory("Users", "/Users")),
                true,
            ),
            root,
        )
        assertEquals(ComputerFolderResult.Failure.InvalidPath, listing(400))
        assertEquals(ComputerFolderResult.Failure.Denied, listing(403))
        assertEquals(ComputerFolderResult.Failure.Missing, listing(404))
        assertEquals(ComputerFolderResult.Failure.InvalidPath, listing(409))
    }

    @Test
    fun opensOnlyFsAndEncodesBothRootAndQuery() = runTest {
        val reply = WireFixture()
        reply.writeFrame(json("""{"type":"opened"}"""))
        val stream = WireFixture(reply.sent)
        stream.requestWorkspaceFiles("/My Project/a+b", "报&limit=9#")
        val request = WireFixture(stream.sent)
        assertEquals(json("""{"target":"svc:control","operation":"fs"}"""), request.readFrame())
        val header = stream.sent.decodeToString().substringAfter("GET ")
        val expected =
            "/v1/fs/search?workspace=%2FMy+Project%2Fa%2Bb&q=%E6%8A%A5%26limit%3D9%23&limit=8 HTTP/1.1\r\nHost: okou-node\r\nConnection: close\r\n\r\n"
        assertEquals(expected, header)
    }

    private suspend fun read(body: String, status: Int = 200): List<WorkspaceFileMatch> {
        val bytes = "HTTP/1.1 $status Result\r\nConnection: close\r\n\r\n$body".encodeToByteArray()
        var offset = 0
        return readWorkspaceFiles {
            val end = (offset + 29).coerceAtMost(bytes.size)
            bytes.copyOfRange(offset, end).also { offset = end }
        }
    }

    @Test
    fun preservesRankKindAndLongRelativePathsAcrossChunks() = runTest {
        val folder = "设计/a" + "🚀".repeat(2046)
        val body =
            """{"items":[{"path":"src/设计","kind":"file"},{"path":"$folder","kind":"directory"}],"truncated":true}"""
        val expected =
            listOf(WorkspaceFileMatch("src/设计", "file"), WorkspaceFileMatch(folder, "directory"))
        assertEquals(expected, read(body))
        assertTrue(read("""{"items":[],"truncated":false}""").isEmpty())
    }

    @Test
    fun rejectsRefusedMalformedAndNonRelativeResults() = runTest {
        val empty = """{"items":[],"truncated":false}"""
        assertTrue(runCatching { read(empty, 403) }.isFailure)
        assertTrue(runCatching { read(empty.dropLast(2)) }.isFailure)
        for ((path, kind) in
            listOf(
                "/other" to "file",
                "docs/../secret" to "file",
                "src" to "link",
                "a".repeat(4097) to "file",
                "🚀".repeat(2049) to "directory",
            )) {
            val body = """{"items":[{"path":"$path","kind":"$kind"}],"truncated":false}"""
            assertTrue(runCatching { read(body) }.isFailure)
        }
    }
}
