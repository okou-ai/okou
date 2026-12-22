package ai.okou.android.remotedevices

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.remotedevices.ComputerConnectionTarget
import ai.okou.android.api.generated.remotedevices.RemoteDevicesApi
import ai.okou.android.jsonResponse
import ai.okou.android.requireRequest
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class WireFixture(bytes: ByteArray = byteArrayOf()) : ComputerStream {
    private val input = ByteArrayInputStream(bytes)
    private val output = ByteArrayOutputStream()
    val sent
        get() = output.toByteArray()

    override suspend fun read(size: Int) = input.readNBytes(size).also { require(it.size == size) }

    override suspend fun write(bytes: ByteArray) = output.write(bytes)
}

internal fun json(body: String) = Json.parseToJsonElement(body).jsonObject

internal class ComputerWireTest : RemoteDeviceDirectoryFixture() {
    private fun MockWebServer.transport() =
        ApiTransport(
            url("/"),
            WorkspaceTokenProvider { "test-token" },
            "1.0.0",
            allowLoopbackCleartext = true,
        )

    @Test
    fun nodeOfferContainsOnlyTransportHintsAndOmitsAnAbsentToken() {
        val target =
            ComputerConnectionTarget(
                nodeId = "host",
                endpointId = "peer",
                relayUrls = listOf("https://relay.example/"),
                relayRegions = mapOf("region" to "example"),
                directAddrs = listOf("127.0.0.1:1234", "[::1]:5678"),
            )
        val expected =
            json(
                """{"endpointId":"peer","directAddrs":["127.0.0.1:1234","[::1]:5678"],"relayUrls":["https://relay.example/"]}""",
            )
        assertEquals(expected, json(target.nodeOffer().decodeToString()))
        val token = "token\"quoted"
        assertEquals(
            expected + ("relayToken" to JsonPrimitive(token)),
            json(target.copy(relayToken = token).nodeOffer().decodeToString()),
        )
    }

    @Test
    fun requiresMatchingOnlineCapabilityAndAllowsSharedWithoutOwnerProbe() {
        val terminal = RemoteDeviceConnectionInfo("t", "Shell", null, supportsTerminal = true)
        val desktop = RemoteDeviceConnectionInfo("d", "Screen", null, supportsRemoteDesktop = true)
        val device =
            RemoteDeviceItem(
                "id",
                "Mac",
                accessAllowed = false,
                connections = listOf(terminal, desktop),
                supportsTunnelV3 = true,
                serviceSessions = true,
            )
        val state =
            RemoteDeviceDirectoryUiState(
                presenceByHostId =
                    mapOf(
                        "t" to RemoteDeviceHostPresence(RemoteDeviceHostLiveState.Online),
                        "d" to RemoteDeviceHostPresence(RemoteDeviceHostLiveState.Offline),
                    ),
            )
        assertEquals("t", state.sessionHost(device, ComputerMode.Terminal))
        assertNull(state.sessionHost(device, ComputerMode.Desktop))
        assertEquals("d", state.sessionHost(device.copy(sharedWithMe = true), ComputerMode.Desktop))
        assertFalse(ComputerMode.Terminal.supportedBy(device.copy(supportsTunnelV3 = false)))
        assertFalse(ComputerMode.Desktop.supportedBy(device.copy(serviceSessions = false)))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sharedSessionDistinguishesLostAccessFromOfflineAndDisconnection() = runHarness { h ->
        val host = RemoteDeviceConnectionInfo("host", "Mac", null, supportsTerminal = true)
        val device =
            sharedDevice()
                .copy(
                    supportsTunnelV3 = true,
                    serviceSessions = true,
                    connections = listOf(host),
                )
        h.service.listDevicesHandler = { listOf(device) }
        h.model.setOpen(true)
        h.model.select(device.id)
        runCurrent()

        MockWebServer().use { server ->
            server.transport().use { api ->
                h.service.sessions =
                    ComputerSessionAccess(api, api.createService<RemoteDevicesApi>())
                suspend fun open(status: Int, code: String): ViewerFailure {
                    server.enqueue(
                        jsonResponse("""{"error":{"code":"$code","message":"Unavailable"}}""")
                            .setResponseCode(status),
                    )
                    val viewer = ComputerViewerState()
                    viewer.open(ComputerMode.Terminal)
                    val attempt = checkNotNull(viewer.page.value).attempt
                    viewer.connect(attempt) { acquired ->
                        h.model.withSession(device.id, attempt.mode, TerminalSession(), acquired)
                    }
                    assertEquals(
                        "/api/node-tunnel/v3/connect?service=control",
                        server.requireRequest().path,
                    )
                    return (viewer.page.value as ComputerViewerState.Recovery).reason
                }

                assertEquals(ViewerFailure.Access, open(403, "FORBIDDEN"))
                assertEquals(ViewerFailure.Access, open(404, "NOT_FOUND"))
                assertEquals(ViewerFailure.Offline, open(409, "HOST_OFFLINE"))
                assertEquals(ViewerFailure.Unsupported, open(409, "HOST_UNSUPPORTED"))
                assertEquals(ViewerFailure.Disconnected, open(503, "UNAVAILABLE"))
                assertEquals(5, server.requestCount)
                assertTrue(h.sessionFailures.isEmpty())
            }
        }
    }

    @Test
    fun workspaceCallsBindEachGrantToHostSessionAndOperation() = runTest {
        val host = "11111111-1111-4111-8111-111111111111"
        val sessionId = "22222222-2222-4222-8222-222222222222"
        MockWebServer().use { server ->
            server.transport().use { api ->
                val access = ComputerSessionAccess(api, api.createService<RemoteDevicesApi>())
                server.enqueue(
                    jsonResponse(
                        """{"service":"control","ticket":"t","ticketExp":1234,"target":{"nodeId":"$host","endpointId":"peer","relayUrls":[],"directAddrs":[]}}""",
                    ),
                )
                assertEquals(host, access.connect(host).target.nodeId)
                val connect = server.requireRequest()
                assertEquals("/api/node-tunnel/v3/connect?service=control", connect.path)
                assertEquals("Bearer test-token", connect.getHeader("Authorization"))
                assertEquals(
                    json(
                        """{"connectionId":"$host","services":["svc:meta","svc:fs","svc:resources"]}""",
                    ),
                    json(connect.body.readUtf8()),
                )

                for ((mode, operation) in
                    listOf(
                        ComputerMode.Desktop to "desktop",
                        ComputerMode.Terminal to "terminal",
                    )) {
                    server.enqueue(jsonResponse("""{"id":"grant","ticket":"signed"}"""))
                    val grant = access.authorize(host, mode, sessionId)
                    assertEquals("signed", grant.ticket)
                    val request = server.requireRequest()
                    assertEquals("/api/node-tunnel/v3/authorize-stream", request.path)
                    assertEquals(
                        json(
                            """{"connectionId":"$host","sessionId":"$sessionId","operation":"$operation"}""",
                        ),
                        json(request.body.readUtf8()),
                    )
                }

                server.enqueue(
                    jsonResponse("""{"error":{"code":"FORBIDDEN","message":"Denied"}}""")
                        .setResponseCode(403),
                )
                val rejection = runCatching {
                    access.authorize(host, ComputerMode.Terminal, sessionId)
                }
                    .exceptionOrNull()
                assertEquals(403, (rejection as ApiFailure.Http).status)
                assertEquals(4, server.requestCount)
            }
        }
    }

    @Test
    fun acceptsOnlyExpectedPeerAndControlServiceAndReadsOpenedBeforePayload() = runTest {
        val message =
            json(
                """{"type":"welcome","version":3,"nodeId":"host","endpointId":"peer","kind":"desktop","sessionId":"id","services":["svc:control"],"streamGrants":true,"screenFeatures":["pixelScroll","displaySwitch"]}""",
            )
        val wire = WireFixture()
        wire.writeFrame(message)
        wire.writeFrame(json("""{"type":"opened"}"""))
        wire.write("OKS2".encodeToByteArray())
        val stream = WireFixture(wire.sent)
        val welcome = stream.hello("host", "peer", "ticket", "1.2.3")
        assertEquals(ComputerWelcome("id", true, displaySwitch = true), welcome)
        stream.openOperation(ComputerMode.Desktop, "once")
        assertEquals("OKS2", stream.read(4).decodeToString())
        val sent = WireFixture(stream.sent)
        assertEquals(
            json(
                """{"type":"hello","versions":[3,3],"client":{"kind":"web","version":"1.2.3"},"ticket":"ticket"}""",
            ),
            sent.readFrame(),
        )
        assertEquals(
            json(
                """{"target":"svc:control","operation":"desktop","authorization":{"ticket":"once"}}""",
            ),
            sent.readFrame(),
        )
        assertTrue(
            runCatching { WireFixture(wire.sent).hello("other", "peer", "t", "v") }.isFailure,
        )
        assertTrue(
            runCatching { WireFixture(wire.sent).hello("host", "other", "t", "v") }.isFailure,
        )
        val wrong = WireFixture()
        wrong.writeFrame(json(message.toString().replace("svc:control", "svc:network")))
        assertTrue(
            runCatching { WireFixture(wrong.sent).hello("host", "peer", "t", "v") }.isFailure,
        )
    }

    @Test
    fun refusesHostsWithoutExplicitStreamGrants() = runTest {
        for (capability in listOf("", ",\"streamGrants\":false", ",\"streamGrants\":\"true\"")) {
            val wire = WireFixture()
            wire.writeFrame(
                json(
                    """{"type":"welcome","version":3,"nodeId":"host","endpointId":"peer","kind":"desktop","sessionId":"id","services":["svc:control"]$capability}""",
                ),
            )
            val failure = runCatching {
                WireFixture(wire.sent).hello("host", "peer", "t", "v")
            }
                .exceptionOrNull()
            assertEquals(ViewerFailure.Unsupported, (failure as? SessionException)?.failure)
        }
    }

    @Test
    fun rejectsOversizeBeforeReadingPayload() = runTest {
        for (length in listOf(-1, 0, 65537)) {
            val stream = WireFixture(ByteBuffer.allocate(4).putInt(length).array())
            assertTrue(runCatching { stream.readFrame() }.isFailure)
        }
        val stream = WireFixture()
        val large = "a".repeat(65536)
        assertTrue(runCatching { stream.writeFrame(json("""{"data":"$large"}""")) }.isFailure)
        assertArrayEquals(byteArrayOf(), stream.sent)
    }
}
