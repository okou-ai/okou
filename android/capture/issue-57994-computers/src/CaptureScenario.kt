package ai.okou.android.capture

import ai.okou.android.CaptureNavigation
import ai.okou.android.MainActivity
import ai.okou.android.OkouTheme
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.ScreenCapture
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.jsonResponse
import ai.okou.android.remotedevices.CanonicalRemoteDeviceDirectoryService
import ai.okou.android.remotedevices.ComputerDetailHost
import ai.okou.android.remotedevices.ComputersVisibilityLifecycle
import ai.okou.android.remotedevices.RemoteDeviceDirectoryModel
import ai.okou.android.remotedevices.RemoteDeviceWorkspaceResources
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import computer.iroh.BiStream
import computer.iroh.Endpoint
import computer.iroh.EndpointOptions
import computer.iroh.IrohAndroid
import computer.iroh.RelayMode
import computer.iroh.presetMinimal
import java.nio.ByteBuffer
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

private const val host = "22222222-2222-4222-8222-222222222222"
private const val computer = "11111111-1111-4111-8111-111111111111"
private const val shell = "33333333-3333-4333-8333-333333333333"

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val nav = CaptureNavigation(instrumentation)
    private val device = UiDevice.getInstance(instrumentation)

    @Test
    fun nativeSessions() = runBlocking {
        IrohAndroid.installAndroidContext(instrumentation.targetContext.applicationContext)
        val endpoint =
            Endpoint.bind(
                EndpointOptions(
                    preset = presetMinimal(),
                    relayMode = RelayMode.disabled(),
                    bindAddr = "127.0.0.1:0",
                    alpns = listOf("okou/tunnel/3".encodeToByteArray()),
                ),
            )
        try {
            val peer = endpoint.id().use { it.toBytes().toHexString() }
            val addr = endpoint.boundSockets().first { it.startsWith("127.") }
            val backend =
                launch(Dispatchers.IO) {
                    withTimeout(100_000) {
                        serve(endpoint, peer, "terminal")
                        serve(endpoint, peer, "desktop")
                    }
                }
            try {
                MockWebServer().use { server ->
                    server.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse =
                                when (request.requestUrl?.encodedPath) {
                                    "/api/remote-devices/directory" ->
                                        jsonResponse(
                                            """{"devices":[{"id":"$computer","displayName":"Build Mac","accessAllowed":false,"accessExpiresAt":null,"sharedWithMe":true,"serviceSessions":true,"supportsTunnelV3":true,"connections":[{"id":"$host","displayName":"Studio","kind":"desktop","sshDependencyIds":[],"lastSeenAt":"2026-12-18T12:00:00Z","supportsRemoteDesktop":true,"supportsTerminal":true}]}]}""",
                                        )
                                    "/api/remote-devices/releases" -> jsonResponse("{}")
                                    "/api/node-tunnel/v3/connect" ->
                                        jsonResponse(
                                            """{"service":"control","ticket":"fixture","ticketExp":12345678,"target":{"endpointId":"$peer","nodeId":"$host","directAddrs":["$addr"],"relayUrls":[]}}""",
                                        )
                                    "/api/node-tunnel/v3/authorize-stream" ->
                                        jsonResponse("""{"id":"$host","ticket":"operation"}""")
                                    else -> MockResponse().setResponseCode(404)
                                }
                        }
                    ApiTransport(
                            server.url("/"),
                            WorkspaceTokenProvider { "fixture" },
                            "1.0.0",
                            allowLoopbackCleartext = true,
                        )
                        .use { api ->
                            val canonical =
                                CanonicalRemoteDeviceDirectoryService(
                                    api,
                                    {},
                                    object : RemoteDeviceWorkspaceResources {
                                        override suspend fun orgMembers() =
                                            error("unexpected member lookup")

                                        override suspend fun cloudComputersUsage() =
                                            error("unexpected cloud lookup")
                                    },
                                )
                            val narrow = mutableStateOf(false)
                            val model =
                                RemoteDeviceDirectoryModel(
                                    canonical,
                                    { true },
                                    onSessionFailure = { throw it },
                                )
                            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                                try {
                                    scenario.onActivity { activity ->
                                        model.setOpen(true, catalogOpen = false)
                                        model.select(computer)
                                        activity.setContent {
                                            val state by model.uiState.collectAsStateWithLifecycle()
                                            ComputersVisibilityLifecycle(model, true)
                                            val compact = narrow.value
                                            CompositionLocalProvider(
                                                LocalDensity provides
                                                    Density(
                                                        LocalDensity.current.density,
                                                        if (compact) 1.4f else 1f,
                                                    ),
                                            ) {
                                                OkouTheme(compact) {
                                                    Surface {
                                                        Box(
                                                            Modifier.fillMaxHeight()
                                                                .widthIn(
                                                                    max =
                                                                        if (compact) 320.dp
                                                                        else 1000.dp,
                                                                ),
                                                        ) {
                                                            ComputerDetailHost(
                                                                model,
                                                                state,
                                                                computer,
                                                                "fixture",
                                                                false,
                                                                remember {
                                                                    PaneReadAnnouncements()
                                                                },
                                                                {},
                                                                {},
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    nav.await(By.text("Remote terminal"))
                                    nav.await(By.text("Remote desktop"))
                                    ScreenCapture.takeScreenshot("entry.png")
                                    scenario.onActivity { narrow.value = true }
                                    instrumentation.waitForIdleSync()
                                    nav.await(By.text("Remote terminal"))
                                    ScreenCapture.takeScreenshot("narrow.png")
                                    scenario.onActivity { narrow.value = false }
                                    instrumentation.waitForIdleSync()
                                    nav.await(
                                            By.text("Remote terminal")
                                                .clickable(true)
                                                .enabled(true),
                                        )
                                        .click()
                                    nav.await(By.text("Esc")).click()
                                    nav.await(By.desc("Terminal sessions")).click()
                                    nav.await(By.text("build"))
                                    device.pressBack()
                                    nav.await(By.text("Ctrl"))
                                    device.pressBack()
                                    nav.await(
                                            By.text("Remote desktop").clickable(true).enabled(true),
                                        )
                                        .click()
                                    nav.await(By.text("View only")).click()
                                    nav.await(By.text("Take control")).click()
                                    nav.await(By.text("View only"))
                                    device.pressBack()
                                    nav.await(By.text("Remote terminal"))
                                    withTimeout(10_000) { backend.join() }
                                } finally {
                                    scenario.onActivity { model.setOpen(false) }
                                }
                            }
                        }
                }
            } finally {
                backend.cancel()
            }
        } finally {
            endpoint.shutdown()
            endpoint.close()
        }
    }

    private suspend fun serve(endpoint: Endpoint, peer: String, mode: String) {
        endpoint.acceptNext()!!.accept().connect().use { connection ->
            val control = Peer(connection.acceptBi())
            check(control.receive().getString("ticket") == "fixture")
            control.send(
                """{"type":"welcome","version":3,"services":["svc:control"],"kind":"standalone","nodeId":"$host","endpointId":"$peer","sessionId":"$host","streamGrants":true}""",
            )
            val operation = Peer(connection.acceptBi())
            val request = operation.receive()
            check(
                request.getString("operation") == mode &&
                    request.getJSONObject("authorization").getString("ticket") == "operation",
            )
            operation.send("""{"type":"opened"}""")
            if (mode == "terminal") {
                operation.list()
                check(operation.receive().getString("type") == "attach")
                operation.send("""{"type":"snapshot","id":"$shell","cols":80,"rows":24}""")
                operation.send("""{"type":"output","data":"YnVpbGQgJC0+"}""")
                operation.send("""{"type":"control","control":true}""")
                while (true) {
                    val action = operation.receive()
                    when (action.getString("type")) {
                        "list" -> operation.replyList()
                        "input" -> if (action.getString("data") == "\u001b") break
                    }
                }
            } else {
                operation.write("OKS2".encodeToByteArray())
                check(operation.read(1)[0].toInt() and 1 != 0)
                operation.write(byteArrayOf(1, 64, 0, -76, 1, 0))
                check(operation.read(4).contentEquals(ByteArray(4)))
                operation.write(ByteArray(5))
                check(operation.read(1)[0].toInt() == 0)
                // Synthetic 320x180 solid color Annex B IDR with SPS and PPS.
                val key =
                    Base64.getDecoder()
                        .decode(
                            "AAAAAWdCwAvaBQZ+fARAAAADAEAAAAMAo8UKqAAAAAFozg/IAAABZYiEOhGKAAIQMcADHAAEDOTk5OTk5OTk5OTk5OTk5OTk5OTrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrwAAABZQPIiEOhGKAAIQMcADHAAEDOTk5OTk5OTk5OTk5OTk5OTk5OTrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrrw==",
                        )
                operation.write(
                    ByteBuffer.allocate(key.size + 5).put(1).putInt(key.size).put(key).array(),
                )
                check(operation.read(1)[0].toInt() == 0)
            }
            connection.closed()
        }
    }
}

private class Peer(bi: BiStream) {
    private val incoming = bi.recv()
    private val outgoing = bi.send()

    suspend fun read(size: Int) = incoming.readExact(size.toUInt())

    suspend fun write(bytes: ByteArray) = outgoing.writeAll(bytes)

    suspend fun send(json: String) {
        val bytes = json.encodeToByteArray()
        write(ByteBuffer.allocate(bytes.size + 4).putInt(bytes.size).put(bytes).array())
    }

    suspend fun receive() = JSONObject(read(ByteBuffer.wrap(read(4)).int).decodeToString())

    suspend fun list() {
        check(receive().getString("type") == "list")
        replyList()
    }

    suspend fun replyList() =
        send("""{"type":"list","ids":["$shell"],"titles":{"$shell":"build"}}""")
}
