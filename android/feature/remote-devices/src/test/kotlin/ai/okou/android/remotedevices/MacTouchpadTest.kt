package ai.okou.android.remotedevices

import java.nio.ByteBuffer
import kotlin.math.hypot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    private fun gesture() = MacTouchpadGesture(input, density = 1f, touchSlop = 6f)

    private fun pointer(mask: Int, x: Int = 100, y: Int = 100) =
        byteArrayOf(3, mask.toByte(), 0, x.toByte(), 0, y.toByte())

    private fun chord(modifier: Int, symbol: Int): ByteArray {
        val keys = ByteBuffer.allocate(24)
        for (key in listOf(modifier, symbol)) keys.put(2).put(1).putInt(key)
        for (key in listOf(symbol, modifier)) keys.put(2).put(0).putInt(key)
        return keys.array()
    }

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
        assertArrayEquals(
            pointer(1) +
                pointer(0) +
                pointer(4) +
                pointer(0) +
                byteArrayOf(5, 0, 100, 0, 100, 0, 0, 0, 20),
            input.touchpadBytes(),
        )
    }

    @Test
    fun pinchLocksOutScrollAndReleasesCommandAfterEachZoomStep() = runTest {
        val pinch = gesture()
        pinch.pan(0f, 0f, 2)
        // Hold one finger still and move the other 30 pixels away along their shared axis.
        pinch.pan(15f, 0f, 2, radiusChange = 15f)
        pinch.pan(0f, 20f, 2, radiusChange = -16f)
        pinch.finish()
        assertArrayEquals(
            chord(0xffeb, '='.code) + chord(0xffeb, '-'.code),
            input.touchpadBytes(),
        )
    }

    @Test
    fun pinchingWithOneFingerFixedStillZoomsWithSomeSidewaysMotion() = runTest {
        // Start 80 pixels apart. Move one finger 30 pixels along the gap and 4 across it.
        for (dx in listOf(15f, -15f)) {
            val pinch = gesture()
            pinch.pan(0f, 0f, 2)
            pinch.pan(dx, 2f, 2, radiusChange = hypot(40f + dx, 2f) - 40f)
            pinch.finish()
        }
        assertArrayEquals(
            chord(0xffeb, '='.code) + chord(0xffeb, '-'.code),
            input.touchpadBytes(),
        )
    }

    @Test
    fun threeAndFourFingerSwipesFollowTheContentAndOnlyFireOnce() = runTest {
        fun swipe(fingers: Int, dx: Float, dy: Float) {
            val swipe = gesture()
            for (n in 2..fingers) swipe.pan(0f, 0f, n)
            repeat(6) { swipe.pan(dx, dy, fingers) }
            for (n in fingers - 1 downTo 1) swipe.pan(0f, 0f, n)
            swipe.finish()
        }
        swipe(3, 2f, 0f)
        swipe(3, -17f, 1f)
        swipe(4, 17f, 0f)
        swipe(3, 0f, -17f)
        swipe(4, 1f, 17f)
        assertArrayEquals(
            chord(0xffe3, 0xff53) +
                chord(0xffe3, 0xff51) +
                chord(0xffe3, 0xff52) +
                chord(0xffe3, 0xff54),
            input.touchpadBytes(),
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
        assertArrayEquals(
            pointer(1) + pointer(1, 106, 103) + pointer(0, 106, 103),
            input.touchpadBytes(),
        )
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
        assertArrayEquals(
            pointer(1) + pointer(1, 106) + pointer(0, 106) + pointer(1, 106) + pointer(0, 106),
            input.touchpadBytes(wire),
        )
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
        assertArrayEquals(
            pointer(1) + pointer(0) + byteArrayOf(4, 0, 0, 0, 2),
            input.touchpadBytes(wire),
        )
    }

    @Test
    fun aRetiredUnsentPressNeverMovesOrClicksTheNewDesktop() = runTest {
        gesture().hold()
        input.retire()
        assertArrayEquals(byteArrayOf(), input.touchpadBytes())
    }
}
