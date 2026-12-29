package ai.okou.android.remotedevices

import java.nio.ByteBuffer
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

internal class ComputerToolsTest {
    @Test
    fun captureLimitsStayOnReliableVideoAndRejectOutOfBoundsFrames() = runTest {
        val expected = listOf(1, 9, 17, 25)
        for ((index, limit) in CaptureLimit.entries.withIndex()) {
            fun hello(width: Int) =
                WireFixture(
                    "OKS2".encodeToByteArray() +
                        ByteBuffer.allocate(6)
                            .putShort(width.toShort())
                            .putShort(limit.height.toShort())
                            .put(1)
                            .put(0)
                            .array(),
                )
            val wire = hello(limit.width)
            val expectedDisplaySpec = DisplaySpec(limit.width, limit.height, Avc)
            assertEquals(
                DesktopAdmission(expectedDisplaySpec, null),
                wire.negotiateDesktop(Avc, limit),
            )
            assertArrayEquals(byteArrayOf(expected[index].toByte(), 0, 0, 0, 0), wire.sent)
            assertTrue(
                runCatching { hello(limit.width + 1).negotiateDesktop(Avc, limit) }.isFailure,
            )
        }
    }

    @Test
    fun replacingTheStreamRetainsViewOnlyButNewVisitsStartFresh() {
        val viewer = ComputerViewerState()
        viewer.open("dev-1", ComputerMode.Desktop)
        val old = checkNotNull(viewer.page.value).attempt
        old.desktop.control = false
        viewer.open("dev-1", ComputerMode.Desktop, limit = CaptureLimit.Qhd)
        val next = checkNotNull(viewer.page.value).attempt
        assertTrue(next !== old)
        assertEquals(CaptureLimit.Qhd, next.desktop.resolution)
        assertTrue(!next.desktop.control)
        viewer.close()
        viewer.open("dev-1", ComputerMode.Desktop)
        val fresh = checkNotNull(viewer.page.value).attempt
        assertTrue(fresh.desktop.control)
        assertEquals(CaptureLimit.FullHd, fresh.desktop.resolution)
    }

    @Test
    fun countsOnlyRenderedFramesAndTrafficOnThisStreamOverElapsedTime() = runTest {
        val wire = WireFixture(ByteArray(100))
        val meter = DesktopMeter(wire, 1000)
        meter.read(100)
        meter.write(ByteArray(10))
        wire.write(ByteArray(1000))
        repeat(60) { meter.rendered() }
        val path = DesktopPath(direct = true, rttMs = 21)
        assertEquals(DesktopStatistics(30, 50, 5, path), meter.sample(3000, path))
        assertEquals(DesktopStatistics(0, 0, 0, null), meter.sample(4000, null))
    }

    @Test
    fun resourceMonitorRequiresCapabilityButNoInteractiveGrantOrSharedPresenceProbe() = runTest {
        val device =
            RemoteDeviceItem(
                "computer",
                "Mac",
                false,
                supportsResources = true,
                supportsTunnelV3 = true,
                connections = listOf(RemoteDeviceConnectionInfo("host", "Mac", null)),
            )
        val state = RemoteDeviceDirectoryUiState()
        assertNull(state.resourceHost(device))
        assertEquals("host", state.resourceHost(device.copy(sharedWithMe = true)))
        val newPresenceByHostId =
            mapOf("host" to RemoteDeviceHostPresence(RemoteDeviceHostLiveState.Online))
        val online = state.copy(presenceByHostId = newPresenceByHostId)
        assertNull(online.resourceHost(device.copy(supportsResources = false)))
        assertNull(online.resourceHost(device.copy(supportsTunnelV3 = false)))
        assertEquals("host", online.resourceHost(device))
        val wire = WireFixture()
        wire.writeFrame(json("""{"type":"opened"}"""))
        val stream = WireFixture(wire.sent)
        stream.openResources()
        val expected = json("""{"target":"svc:control","operation":"resources"}""")
        assertEquals(expected, WireFixture(stream.sent).readFrame())
    }

    @Test
    fun fragmentedEventsKeepReportedRatesAndMissingVolumesDistinctFromZero() = runTest {
        val head = "HTTP/1.0 200 OK\r\nContent-Type: text/event-stream\r\n\r\n"
        val event =
            """data: {"host":"电脑","cpuIdle":66.0,"memoryTotal":100,"memoryAvailable":20,"diskTotal":null,"diskAvailable":null,"rx":55.0,"tx":0}"""
        val bytes = (head + ": keepalive\n\n" + event + "\n\n" + event + "\n\n").encodeToByteArray()
        var position = 0
        val samples = mutableListOf<ComputerUsage>()
        val result = runCatching {
            readResourceEvents({
                if (position < bytes.size) byteArrayOf(bytes[position++]) else byteArrayOf()
            }) {
                samples.add(it)
            }
        }
        assertTrue(result.exceptionOrNull() is SessionException)
        val expected = ComputerUsage(34.0, Capacity(80, 100), null, 55, 0)
        assertEquals(listOf(expected, expected), samples)
        val expectedValue = Capacity(0, 100)
        assertEquals(expectedValue, json("""{"diskTotal":100,"diskAvailable":100}""").usage().disk)
    }

    @Test
    fun rejectsDeniedOversizedAndNonEventResponsesWithoutDisplayingSamples() = runTest {
        for (body in
            listOf(
                "HTTP/1.0 403 Forbidden\r\n\r\n",
                "HTTP/1.0 200 OK\r\nContent-Type: application/json\r\n\r\n",
                "HTTP/1.0 200 OK\r\nContent-Type: text/event-stream\r\n\r\ndata: " +
                    "a".repeat(65537),
            )) {
            var published = false
            val result = runCatching {
                readResourceEvents({ body.encodeToByteArray() }) { published = true }
            }
            assertTrue(result.isFailure && !published)
        }
    }
}
