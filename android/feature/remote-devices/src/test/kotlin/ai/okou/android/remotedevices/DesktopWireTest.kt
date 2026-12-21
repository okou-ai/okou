package ai.okou.android.remotedevices

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal class DesktopWireTest {
    @Test
    fun screenSharingConsentHasItsOwnDeadlineAfterCodecSelection() = runTest {
        suspend fun negotiate(helloMillis: Long = 0, consentMillis: Long = 0): DisplaySpec {
            val wire = WireFixture("OKS2".encodeToByteArray() + byteArrayOf(1, 64, 0, -76, 1, 0))
            val host =
                object : ComputerStream by wire {
                    override suspend fun read(size: Int): ByteArray {
                        delay(if (wire.sent.isEmpty()) helloMillis else consentMillis)
                        return wire.read(size)
                    }
                }
            return host.negotiateDesktop(Avc)
        }

        assertEquals(DisplaySpec(320, 180, Avc), negotiate(consentMillis = 89_000))
        val expired = runCatching { negotiate(consentMillis = 91_000) }.exceptionOrNull()
        assertEquals(ViewerFailure.Disconnected, (expired as? SessionException)?.failure)
        val silent = runCatching { negotiate(helloMillis = 21_000) }.exceptionOrNull()
        assertEquals(ViewerFailure.Disconnected, (silent as? SessionException)?.failure)
    }

    @Test
    fun videoNegotiatesOnlySupportedCodecsAndDoesNotAcknowledgeAnEncodedPicture() = runTest {
        val prefix = "OKS2".encodeToByteArray()
        val display = byteArrayOf(7, -128, 4, 56, 2, 1)
        val probe = byteArrayOf(0, 0, 0, 0, 0)
        val key = byteArrayOf(1, 0, 0, 0, 4, 0, 0, 0, 1)
        val channel = WireFixture(prefix + display + probe + key)
        assertEquals(DisplaySpec(1920, 1080, Hevc), channel.negotiateDesktop(Avc or Hevc))
        assertArrayEquals(byteArrayOf(11, 0, 0, 0, 0), channel.sent)
        var acks = 0
        val frame = channel.readVideoFrame { acks++ }
        assertTrue(frame.key)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1), frame.bytes)
        assertEquals(1, acks)
        assertTrue(runCatching { WireFixture(prefix + display).negotiateDesktop(Avc) }.isFailure)
        val invalid = WireFixture(byteArrayOf(2, 1, 0, 0, 1))
        assertTrue(runCatching { invalid.readVideoFrame {} }.exceptionOrNull() is SessionException)
    }

    @Test
    fun viewOnlyInvalidatesQueuedInputButKeepsDecoderAcknowledgements() = runTest {
        val input = DesktopInput(DisplaySpec(1280, 720, Avc), true)
        val wire = WireFixture()
        input.text("a")
        input.setControl(false)
        input.tap(0, 0, false)
        input.scroll(3, 8)
        input.acknowledge()
        input.setControl(true)
        repeat(2) { input.writeNext(wire) }
        assertArrayEquals(byteArrayOf(0), wire.sent)
        input.text("中")
        input.writeNext(wire)
        assertArrayEquals(byteArrayOf(0, 2, 1, 1, 0, 78, 45, 2, 0, 1, 0, 78, 45), wire.sent)
    }

    @Test
    fun viewOnlyCannotMoveThePointerOrReviveInputFromThePreviousControlPeriod() = runTest {
        val input = DesktopInput(DisplaySpec(320, 180, Avc), true)
        val wire = WireFixture()
        val firstOwner = checkNotNull(input.control.value)
        input.key(65)
        input.setControl(false)
        assertEquals(null, input.control.value)
        input.tap(12, 34, false)
        input.move(10, 20)
        input.setControl(true)
        assertTrue(checkNotNull(input.control.value) !== firstOwner)
        input.click(false)
        repeat(2) { input.writeNext(wire) }
        assertArrayEquals(byteArrayOf(3, 1, 0, -96, 0, 90, 3, 0, 0, -96, 0, 90), wire.sent)
    }

    @Test
    fun pasteBatchesCompleteKeyTransitionsAcrossMultiplePackets() = runTest {
        val input = DesktopInput(DisplaySpec(320, 180, Avc), false)
        val wire = WireFixture()
        input.text("x".repeat(256) + "😀")
        input.writeNext(wire)
        assertEquals(256 * 12, wire.sent.size)
        input.writeNext(wire)
        assertEquals(257 * 12, wire.sent.size)
        assertArrayEquals(
            byteArrayOf(2, 1, 1, 1, -10, 0, 2, 0, 1, 1, -10, 0),
            wire.sent.takeLast(12).toByteArray(),
        )
    }

    @Test
    fun touchpadKeepsSlowScrollAndTracksDragReversalsAfterSlop() = runTest {
        val input = DesktopInput(DisplaySpec(100, 100, Avc), true)
        val wire = WireFixture()
        val drag = DesktopTouchpadGesture(input, density = 3f, touchSlop = 6f)
        assertFalse(drag.pan(0f, 0f, 1))
        assertTrue(drag.pan(8f, 0f, 1))
        assertTrue(drag.pan(-7f, 0f, 1))
        input.writeNext(wire)
        assertArrayEquals(byteArrayOf(3, 0, 0, 51, 0, 50), wire.sent)

        val scroll = DesktopTouchpadGesture(input, density = 3f, touchSlop = 6f)
        assertTrue(scroll.pan(0f, 0f, 2))
        repeat(36) { scroll.pan(0f, -1f, 2) }
        assertTrue(scroll.pan(8f, 0f, 1))
        input.acknowledge()
        input.writeNext(wire)
        assertArrayEquals(
            byteArrayOf(5, 0, 51, 0, 50, 0, 0, 0, 10),
            wire.sent.drop(6).toByteArray(),
        )
    }

    @Test
    fun slowPeerKeepsLatestPointerAndTotalScrollAcrossInputBarriers() = runTest {
        val input = DesktopInput(DisplaySpec(800, 800, Avc), true)
        val wire = WireFixture()
        repeat(200) { input.move(1, -1) }
        input.click(false)
        repeat(200) { input.scroll(1, -1) }
        input.acknowledge()
        input.scroll(-2, 3)
        repeat(5) { input.writeNext(wire) }
        assertArrayEquals(
            byteArrayOf(3, 0, 2, 88, 0, -56) +
                byteArrayOf(3, 1, 2, 88, 0, -56, 3, 0, 2, 88, 0, -56) +
                byteArrayOf(5, 2, 88, 0, -56, 0, -56, -1, 56) +
                byteArrayOf(0) +
                byteArrayOf(5, 2, 88, 0, -56, -1, -2, 0, 3),
            wire.sent,
        )
    }

    @Test
    fun scrollNeverCrossesKeysOwnershipOrTheSignedWireRange() = runTest {
        val input = DesktopInput(DisplaySpec(100, 100, Avc), true)
        val wire = WireFixture()
        input.scroll(-1, 2)
        input.setControl(false)
        input.setControl(true)
        input.scroll(32767, 0)
        input.scroll(1, -1)
        input.key(65)
        input.scroll(0, 2)
        repeat(5) { input.writeNext(wire) }
        assertArrayEquals(
            byteArrayOf(5, 0, 50, 0, 50, 127, -1, 0, 0) +
                byteArrayOf(5, 0, 50, 0, 50, 0, 1, -1, -1) +
                byteArrayOf(2, 1, 0, 0, 0, 65, 2, 0, 0, 0, 0, 65) +
                byteArrayOf(5, 0, 50, 0, 50, 0, 0, 0, 2),
            wire.sent,
        )
    }

    @Test
    fun clickReleasesAtClampedPositionAndWheelMatchesHostFeature() = runTest {
        val display = DisplaySpec(300, 200, Avc)
        val input = DesktopInput(display, true)
        val wire = WireFixture()
        input.tap(400, -2, true)
        input.scroll(-2, 3)
        repeat(2) { input.writeNext(wire) }
        assertArrayEquals(
            byteArrayOf(3, 4, 1, 43, 0, 0, 3, 0, 1, 43, 0, 0, 5, 1, 43, 0, 0, -1, -2, 0, 3),
            wire.sent,
        )
        val linux = DesktopInput(display, false)
        val wheel = WireFixture()
        repeat(2) { linux.scroll(0, -3) }
        repeat(2) { linux.writeNext(wheel) }
        val pulse = byteArrayOf(3, 8, 0, -106, 0, 100, 3, 0, 0, -106, 0, 100)
        assertArrayEquals(pulse + pulse, wheel.sent)
    }
}
