package ai.okou.android.remotedevices

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.remotedevices.RemoteDevicesApi
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class WorkspaceFileSearchTest {
    @Test
    fun aDeniedConnectionOnlyRequestsFilesystemAccessToTheProjectHost() = runTest {
        val host = "11111111-1111-4111-8111-111111111111"
        MockWebServer().use { server ->
            ApiTransport(
                    server.url("/"),
                    WorkspaceTokenProvider { "test" },
                    "1.0.0",
                    allowLoopbackCleartext = true,
                )
                .use { api ->
                    val access = ComputerSessionAccess(api, api.createService<RemoteDevicesApi>())
                    server.enqueue(
                        jsonResponse(
                                """{"error":{"code":"REMOTE_DEVICE_ACCESS_REQUIRED","message":"Denied"}}""",
                            )
                            .setResponseCode(403),
                    )
                    val failure = runCatching {
                        access.searchWorkspaceFiles(
                            RuntimeEnvironment.getApplication(),
                            host,
                            "/private",
                            "secret",
                        ) {}
                    }
                        .exceptionOrNull()
                    assertTrue(failure is ApiFailure.Http && failure.status == 403)
                    val request = server.requireRequest()
                    assertEquals("/api/node-tunnel/v3/connect?service=control", request.path)
                    assertEquals(
                        json("""{"connectionId":"$host","services":["svc:fs"]}"""),
                        json(request.body.readUtf8()),
                    )
                    assertEquals(1, server.requestCount)
                }
        }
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
        assertEquals(
            "/v1/fs/search?workspace=%2FMy+Project%2Fa%2Bb&q=%E6%8A%A5%26limit%3D9%23&limit=8 HTTP/1.1\r\nHost: okou-node\r\nConnection: close\r\n\r\n",
            header,
        )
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
        assertEquals(
            listOf(WorkspaceFileMatch("src/设计", "file"), WorkspaceFileMatch(folder, "directory")),
            read(body),
        )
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
