package ai.okou.android.remotedevices

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

// Read through an acknowledgement so a missing or coalesced event fails on the actual bytes.
internal suspend fun DesktopInput.touchpadBytes(wire: WireFixture = WireFixture()): ByteArray {
    acknowledge()
    while (true) {
        val packet = WireFixture()
        writeNext(packet)
        val bytes = packet.sent
        if (bytes.contentEquals(byteArrayOf(0))) return wire.sent
        wire.write(bytes)
    }
}

internal class MacTouchpadTest {
    private val spec = DisplaySpec(200, 200, Avc)
    private val input = DesktopInput(spec, pixelScroll = true)
    private val wire = WireFixture()

    private suspend fun assertGesture(expected: ByteArray) =
        assertArrayEquals(expected, input.touchpadBytes())

    private fun gesture() = MacTouchpadGesture(input, density = 1f, touchSlop = 6f)

    private fun pointer(mask: Int, x: Int = 100, y: Int = 100) =
        byteArrayOf(3, mask.toByte(), 0, x.toByte(), 0, y.toByte())

    @Test
    fun onlyMacMetadataEnablesMacGestures() = runTest {
        val reply = WireFixture()
        reply.writeFrame(json("""{"type":"opened"}"""))
        val stream = WireFixture(reply.sent)
        stream.requestMetadata()
        val request = WireFixture(stream.sent)
        assertEquals(json("""{"target":"svc:control","operation":"meta"}"""), request.readFrame())
        val get = "GET /v1/meta HTTP/1.1\r\n"
        assertEquals(get, request.read(get.length).decodeToString())

        suspend fun mac(status: Int, body: String): Boolean {
            val bytes =
                "HTTP/1.1 $status Test\r\nConnection: close\r\n\r\n$body".encodeToByteArray()
            var offset = 0
            return readMacHost {
                if (offset == bytes.size) byteArrayOf() else byteArrayOf(bytes[offset++])
            }
        }
        assertTrue(mac(200, """{"kind":"standalone","os":"macos"}"""))
        assertFalse(mac(200, """{"os":"linux","name":"macos"}"""))
        assertFalse(mac(200, """{"kind":"desktop"}"""))
        assertFalse(mac(403, """{"os":"macos"}"""))
    }

    @Test
    fun twoFingerTapAndScrollNeverProduceAnExtraClickOnLift() = runTest {
        gesture().finish()
        val tap = gesture()
        tap.pan(0f, 0f, 2)
        tap.pan(1f, 0f, 1)
        tap.finish()
        val scroll = gesture()
        scroll.pan(0f, 0f, 2)
        // Both fingers slide up, one by 10 pixels and the other by 30.
        scroll.pan(0f, -20f, 2, radiusChange = 10f)
        scroll.pan(0f, 0f, 1)
        scroll.finish()
        assertGesture(
            pointer(1) +
                pointer(0) +
                pointer(4) +
                pointer(0) +
                byteArrayOf(5, 0, 100, 0, 100, 0, 0, 0, 20),
        )
    }

    @Test
    fun holdKeepsTheButtonDownThroughMotionAndReleasesOnCancellation() = runTest {
        val drag = gesture()
        drag.hold()
        drag.pan(4f, 0f, 1)
        drag.pan(-2f, 1f, 1)
        drag.cancel()
        drag.finish()
        assertGesture(pointer(1) + pointer(1, 106, 103) + pointer(0, 106, 103))
    }

    @Test
    fun losingControlDropsUnsentDragMotionButReleasesTheLastDeliveredPress() = runTest {
        val drag = gesture()
        drag.hold()
        drag.pan(2f, 0f, 1)
        input.touchpadBytes(wire)
        drag.pan(6f, 0f, 1)
        input.setControl(false)
        input.setControl(true)
        drag.pan(8f, 0f, 1)
        drag.finish()
        gesture().finish()
        val expected =
            pointer(1) + pointer(1, 106) + pointer(0, 106) + pointer(1, 106) + pointer(0, 106)
        assertArrayEquals(expected, input.touchpadBytes(wire))
    }

    @Test
    fun resumingControlUsesTheTargetDisplaysLastWrittenPosition() = runTest {
        val target = input.forDisplay(DisplaySpec(400, 300, Avc), controlling = true)
        target.move(-80, -20)
        input.touchpadBytes(wire)
        target.move(60, 70)
        target.setControl(false)
        target.setControl(true)
        target.move(2, -3)
        assertArrayEquals(pointer(0, 120, 130) + pointer(0, 122, 127), input.touchpadBytes(wire))
    }

    @Test
    fun switchingDisplaysAfterLiftStillReleasesBeforeTheSelection() = runTest {
        val drag = gesture()
        drag.hold()
        input.touchpadBytes(wire)
        drag.finish()
        input.retire()
        input.selectDisplay(2)
        val expected = pointer(1) + pointer(0) + byteArrayOf(4, 0, 0, 0, 2)
        assertArrayEquals(expected, input.touchpadBytes(wire))
    }

    @Test
    fun aRetiredUnsentPressNeverMovesOrClicksTheNewDesktop() = runTest {
        gesture().hold()
        input.retire()
        assertGesture(byteArrayOf())
    }
}
