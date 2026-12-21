package ai.okou.android.capture

import ai.okou.android.CaptureNavigation
import ai.okou.android.MainActivity
import ai.okou.android.OkouTheme
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.ScreenCapture
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.jsonResponse
import ai.okou.android.remotedevices.CanonicalRemoteDeviceDirectoryService
import ai.okou.android.remotedevices.ComputerDetailHost
import ai.okou.android.remotedevices.ComputersVisibilityLifecycle
import ai.okou.android.remotedevices.RemoteDeviceDirectoryModel
import ai.okou.android.remotedevices.RemoteDeviceWorkspaceResources
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.KeyEvent
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inspector.WindowInspector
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
import androidx.core.view.children
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiSelector
import computer.iroh.BiStream
import computer.iroh.Endpoint
import computer.iroh.EndpointOptions
import computer.iroh.IrohAndroid
import computer.iroh.RelayMode
import computer.iroh.presetMinimal
import java.nio.ByteBuffer
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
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
    private val shortcuts = CompletableDeferred<Unit>()
    private val clearTitle = CompletableDeferred<Unit>()
    private val insertEarlier = CompletableDeferred<Unit>()
    private val returned = CompletableDeferred<Unit>()
    private val terminalClosed = CompletableDeferred<Unit>()
    private val desktopClosed = CompletableDeferred<Unit>()
    private val endAtHost = CompletableDeferred<Unit>()
    private val desktopKeys = CompletableDeferred<Unit>()
    private val moved = CompletableDeferred<Unit>()
    private val scrolled = CompletableDeferred<Unit>()
    private val clicked = CompletableDeferred<Unit>()

    private val displayClick = CompletableDeferred<Unit>()

    private suspend fun exerciseDisplay() {
        fun View.texture(): TextureView? =
            if (this is TextureView) this
            else (this as? ViewGroup)?.children?.firstNotNullOfOrNull { it.texture() }

        val bounds = Rect()
        instrumentation.runOnMainSync {
            check(Build.VERSION.SDK_INT >= 29)
            val surface =
                WindowInspector.getGlobalWindowViews()
                    .filter(View::hasWindowFocus)
                    .firstNotNullOfOrNull { it.texture() }
            checkNotNull(surface)
            val origin = IntArray(2)
            surface.getLocationOnScreen(origin)
            bounds.set(origin[0], origin[1], origin[0] + surface.width, origin[1] + surface.height)
            check(!bounds.isEmpty)
        }
        val display =
            device.findObject(UiSelector().packageName(instrumentation.targetContext.packageName))
        Log.i(
            "DesktopGesture",
            "Surface bounds $bounds, labeled=" + device.hasObject(By.desc("Remote desktop")),
        )
        val x = bounds.centerX()
        val y = bounds.centerY()
        val dx = bounds.width() / 4
        val left = Point(x - dx, y)
        val right = Point(x + dx, y)
        // The label belongs to the icon. Its parent button owns the enabled state.
        fun fitButton(enabled: Boolean) =
            nav.await(By.enabled(enabled).hasChild(By.desc("Fit to screen")))

        fitButton(false)
        // Both fingers lift before crossing touch slop. Neither contact is a remote click.
        check(display.performTwoPointerGesture(left, right, left, right, 5))
        check(
            display.performTwoPointerGesture(
                Point(x - dx / 2, y),
                Point(x + dx / 2, y),
                left,
                right,
                15,
            ),
        )
        fitButton(true).click()
        fitButton(false)
        check(device.click(x, y))
        withTimeout(10_000) { displayClick.await() }
        nav.await(By.desc("Remote desktop"))
    }

    private suspend fun verifyDisplay(operation: Peer) {
        // The first packet after touchpad input must be the single tap at the center.
        val packet = ByteBuffer.wrap(operation.read(12))
        val kind = packet.get().toInt()
        val button = packet.get().toInt()
        val x = packet.short.toInt()
        val y = packet.short.toInt()
        Log.i("DesktopGesture", "First display packet kind=$kind button=$button x=$x y=$y")
        check(kind == 3 && button == 1 && x in 159..161 && y in 89..91) {
            "Unexpected display input before the center click: kind=$kind button=$button x=$x y=$y"
        }
        check(packet.get().toInt() == 3 && packet.get().toInt() == 0)
        check(packet.short.toInt() == x && packet.short.toInt() == y)
        displayClick.complete(Unit)
    }

    private suspend fun exerciseTouchpad() {
        val description = "Touchpad."
        val pad = nav.await(By.descStartsWith(description)).visibleBounds
        val left = pad.centerX() - pad.width() / 8
        val right = pad.centerX() + pad.width() / 8
        check(device.swipe(left, pad.centerY(), right, pad.centerY(), 16))
        withTimeout(10_000) { moved.await() }
        val start = pad.centerY() + pad.height() / 5
        val end = pad.centerY() - pad.height() / 5
        check(
            device
                .findObject(UiSelector().descriptionStartsWith(description))
                .performTwoPointerGesture(
                    Point(left, start),
                    Point(right, start),
                    Point(left, end),
                    Point(right, end),
                    18,
                ),
        )
        withTimeout(10_000) { scrolled.await() }
        nav.await(By.descStartsWith(description)).click()
        withTimeout(10_000) { clicked.await() }
    }

    private suspend fun verifyTouchpad(operation: Peer) {
        while (!clicked.isCompleted) {
            when (val kind = operation.read(1)[0].toInt()) {
                3 -> {
                    val packet = ByteBuffer.wrap(operation.read(5))
                    val mask = packet.get().toInt()
                    val x = packet.short.toInt()
                    if (mask == 0) {
                        if (x > 160) moved.complete(Unit)
                    } else {
                        check(mask == 1 && scrolled.isCompleted)
                        val release = operation.read(6)
                        check(release[0].toInt() == 3 && release[1].toInt() == 0)
                        clicked.complete(Unit)
                    }
                }
                5 -> {
                    val packet = ByteBuffer.wrap(operation.read(8))
                    if (packet.getShort(6) > 0) scrolled.complete(Unit)
                }
                else -> error("Unexpected pointer command $kind")
            }
        }
    }

    private fun awaitIme(visible: Boolean) {
        check(Build.VERSION.SDK_INT >= 30)
        check(
            device.wait(
                object : Condition<UiDevice, Boolean> {
                    override fun apply(device: UiDevice): Boolean {
                        var shown: Boolean? = null
                        instrumentation.runOnMainSync {
                            shown =
                                WindowInspector.getGlobalWindowViews()
                                    .firstOrNull(View::hasWindowFocus)
                                    ?.rootWindowInsets
                                    ?.isVisible(WindowInsets.Type.ime())
                        }
                        return shown == visible
                    }
                },
                10_000,
            ),
        ) {
            "Expected focused window IME visibility $visible"
        }
    }

    private fun closeKeyboardFromAppBar() {
        awaitIme(true)
        nav.await(By.desc("Back")).click()
        awaitIme(false)
    }

    private fun desktopCommit() {
        fun View.activeEditor(): View? =
            if (onCheckIsTextEditor()) this
            else (this as? ViewGroup)?.children?.firstNotNullOfOrNull { it.activeEditor() }

        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync {
            check(Build.VERSION.SDK_INT >= 29)
            val connection =
                checkNotNull(
                    WindowInspector.getGlobalWindowViews()
                        .asSequence()
                        .filter(View::hasWindowFocus)
                        .mapNotNull { it.activeEditor() }
                        .firstNotNullOfOrNull { it.onCreateInputConnection(EditorInfo()) },
                )
            check(connection.setComposingText("zhong", 1))
            check(connection.commitText("中", 1))
            check(connection.performEditorAction(EditorInfo.IME_ACTION_SEND))
        }
    }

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
                        terminalClosed.complete(Unit)
                        serve(endpoint, peer, "desktop")
                        desktopClosed.complete(Unit)
                        serve(endpoint, peer, "desktop", stopFromHost = true)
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
                                    WorkspaceFeatureSwitches(readEnabled = { setOf("computers") }),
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
                                    nav.await(By.text("Remote terminal")).click()
                                    nav.await(By.text("Ctrl"))
                                    nav.await(By.text("Esc")).click()
                                    nav.await(By.text("←")).click()
                                    withTimeout(10_000) { shortcuts.await() }
                                    nav.await(By.desc("Terminal sessions")).click()
                                    nav.await(By.text("build"))
                                    clearTitle.complete(Unit)
                                    nav.await(By.text("Terminal 1"))
                                    insertEarlier.complete(Unit)
                                    val laterRow = nav.await(By.text("logs")).visibleBounds
                                    check(
                                        nav.await(By.text("Terminal 1")).visibleBounds.top <
                                            laterRow.top,
                                    )
                                    check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                                    check(
                                        device.wait(
                                            androidx.test.uiautomator.Until.gone(By.text("logs")),
                                            10_000,
                                        ),
                                    )
                                    nav.await(By.text("Ctrl"))
                                    nav.await(By.desc("Terminal sessions")).click()
                                    nav.await(By.text("End terminal")).click()
                                    nav.await(By.text("End Terminal 1?"))
                                    Log.i(
                                        "TerminalOrder",
                                        "Existing shell stayed first in picker and confirmation",
                                    )
                                    nav.await(By.text("Cancel")).click()
                                    nav.await(By.text("Ctrl"))
                                    nav.await(By.desc("Keyboard")).click()
                                    closeKeyboardFromAppBar()
                                    nav.await(By.text("Esc")).click()
                                    withTimeout(10_000) { returned.await() }
                                    check(!terminalClosed.isCompleted)
                                    scenario.moveToState(Lifecycle.State.CREATED)
                                    withTimeout(10_000) { terminalClosed.await() }
                                    scenario.moveToState(Lifecycle.State.RESUMED)
                                    nav.await(By.text("Reconnect"))
                                    check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                                    nav.await(By.text("Remote desktop")).click()
                                    nav.await(By.text("View only")).click()
                                    nav.await(By.text("Take control")).click()
                                    nav.await(By.text("View only"))
                                    exerciseTouchpad()
                                    exerciseDisplay()
                                    nav.await(By.desc("Keyboard")).click()
                                    nav.await(By.text("Esc"))
                                    closeKeyboardFromAppBar()
                                    nav.await(By.descStartsWith("Touchpad."))
                                    nav.await(By.desc("Keyboard")).click()
                                    nav.await(By.text("Esc"))
                                    desktopCommit()
                                    withTimeout(10_000) { desktopKeys.await() }
                                    nav.await(By.desc("Keyboard")).click()
                                    nav.await(By.descStartsWith("Touchpad."))
                                    awaitIme(false)
                                    enterFullscreen()
                                    check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                                    nav.await(By.descStartsWith("Touchpad."))
                                    check(!desktopClosed.isCompleted)
                                    Log.i("DesktopBack", "Live fullscreen Back restored controls")
                                    enterFullscreen()
                                    scenario.moveToState(Lifecycle.State.CREATED)
                                    withTimeout(10_000) { desktopClosed.await() }
                                    scenario.moveToState(Lifecycle.State.RESUMED)
                                    leaveError(appBar = true)
                                    nav.await(By.text("Remote desktop")).click()
                                    nav.await(By.descStartsWith("Touchpad."))
                                    enterFullscreen()
                                    endAtHost.complete(Unit)
                                    withTimeout(10_000) { backend.join() }
                                    leaveError(appBar = false)
                                } catch (error: Throwable) {
                                    Log.e("DesktopGesture", "Device interaction failed", error)
                                    throw error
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

    private fun enterFullscreen() {
        nav.await(By.desc("Fullscreen")).click()
        nav.await(By.desc("Exit fullscreen"))
        Log.i("DesktopBack", "Fullscreen visible")
    }

    private fun leaveError(appBar: Boolean) {
        nav.await(By.text("Reconnect"))
        awaitIme(false)
        val source = if (appBar) "app bar" else "system"
        Log.i("DesktopBack", "Recovery visible, IME hidden, pressing $source Back once")
        if (appBar) nav.await(By.desc("Back")).click()
        else check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
        check(device.wait(androidx.test.uiautomator.Until.gone(By.text("Reconnect")), 10_000)) {
            "Recovery still visible after one $source Back following fullscreen interruption"
        }
        nav.await(By.text("Remote terminal"))
        Log.i("DesktopBack", "Detail visible after one $source Back")
    }

    private suspend fun serve(
        endpoint: Endpoint,
        peer: String,
        mode: String,
        stopFromHost: Boolean = false,
    ) {
        endpoint.acceptNext()!!.accept().connect().use { connection ->
            Peer(connection.acceptBi()).use { control ->
                check(control.receive().getString("ticket") == "fixture")
                control.send(
                    """{"type":"welcome","version":3,"services":["svc:control"],"kind":"standalone","nodeId":"$host","endpointId":"$peer","sessionId":"$host","streamGrants":true,"screenFeatures":["pixelScroll"]}""",
                )
                Peer(connection.acceptBi()).use { operation ->
                    val request = operation.receive()
                    check(
                        request.getString("operation") == mode &&
                            request.getJSONObject("authorization").getString("ticket") ==
                                "operation",
                    )
                    operation.send("""{"type":"opened"}""")
                    if (mode == "terminal") {
                        operation.list()
                        check(operation.receive().getString("type") == "attach")
                        operation.send("""{"type":"snapshot","id":"$shell","cols":80,"rows":24}""")
                        val output =
                            Base64.getEncoder()
                                .encodeToString("build $ \u001b[?1h".encodeToByteArray())
                        operation.send("""{"type":"output","data":"$output"}""")
                        operation.send("""{"type":"control","control":true}""")
                        val expected = ArrayDeque(listOf("\u001b", "\u001bOD", "\u001b"))
                        while (expected.isNotEmpty()) {
                            val action = operation.receive()
                            when (action.getString("type")) {
                                "list" ->
                                    when {
                                        insertEarlier.isCompleted ->
                                            operation.send(
                                                """{"type":"list","ids":["00000000-0000-4000-8000-000000000001","$shell"],"titles":{"00000000-0000-4000-8000-000000000001":"logs"}}""",
                                            )
                                        clearTitle.isCompleted ->
                                            operation.send("""{"type":"list","ids":["$shell"]}""")
                                        else -> operation.replyList()
                                    }
                                "end" ->
                                    error("Cancelling confirmation must not terminate the shell")
                                "input" -> {
                                    check(action.getString("data") == expected.removeFirst()) {
                                        "Shortcut mismatch $action"
                                    }
                                    if (expected.size == 1) shortcuts.complete(Unit)
                                }
                            }
                        }
                        returned.complete(Unit)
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
                            ByteBuffer.allocate(key.size + 5)
                                .put(1)
                                .putInt(key.size)
                                .put(key)
                                .array(),
                        )
                        check(operation.read(1)[0].toInt() == 0)
                        if (stopFromHost) {
                            endAtHost.await()
                            connection.close(0L, byteArrayOf())
                            return
                        }
                        verifyTouchpad(operation)
                        verifyDisplay(operation)
                        for (keySym in listOf(0x01004e2d, 0xff0d)) {
                            val packet = operation.read(12)
                            val expected =
                                ByteBuffer.allocate(12)
                                    .put(2)
                                    .put(1)
                                    .putInt(keySym)
                                    .put(2)
                                    .put(0)
                                    .putInt(keySym)
                                    .array()
                            check(packet.contentEquals(expected)) {
                                "Wrong desktop input " + packet.toHexString()
                            }
                        }
                        desktopKeys.complete(Unit)
                    }
                    connection.closed()
                }
            }
        }
    }
}

private class Peer(private val bi: BiStream) : AutoCloseable {
    private val incoming = bi.recv()
    private val outgoing = bi.send()

    override fun close() {
        outgoing.close()
        incoming.close()
        bi.close()
    }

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
