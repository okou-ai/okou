package ai.okou.android.remotedevices

import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

internal class DesktopWireTest {
    private val wire = WireFixture()

    private val activeSize = byteArrayOf(1, 64, 0, -76)
    private val header = "OKS2".encodeToByteArray() + activeSize + byteArrayOf(1, 0)

    @Test
    fun screenSharingConsentHasItsOwnDeadlineAfterCodecSelection() = runTest {
        suspend fun negotiate(helloMillis: Long = 0, consentMillis: Long = 0): DisplaySpec {
            val wire = WireFixture(header)
            val host =
                object : ComputerStream by wire {
                    override suspend fun read(size: Int): ByteArray {
                        delay(if (wire.sent.isEmpty()) helloMillis else consentMillis)
                        return wire.read(size)
                    }
                }
            return host.negotiateDesktop(Avc).display
        }

        assertEquals(DisplaySpec(320, 180, Avc), negotiate(consentMillis = 89_000))
        val expired = runCatching { negotiate(consentMillis = 91_000) }.exceptionOrNull()
        assertEquals(ViewerFailure.Disconnected, (expired as? SessionException)?.failure)
        val silent = runCatching { negotiate(helloMillis = 21_000) }.exceptionOrNull()
        assertEquals(ViewerFailure.Disconnected, (silent as? SessionException)?.failure)
    }

    @Test
    fun displayUpdatesRequireNegotiationAndAListedTarget() = runTest {
        val target = byteArrayOf(0, 0, 0, 2)
        val display = target + byteArrayOf(7, -128, 4, 56, 1)
        val catalog =
            byteArrayOf(4, 0, 0, 0, 25, 0, 0, 0, 1) + ByteArray(4) + target + activeSize + display
        val stream = WireFixture(header + catalog)
        stream.negotiateDesktop(Avc, displaySwitch = true)
        assertArrayEquals(byteArrayOf(41, 0, 0, 0, 0), stream.sent)
        val packet = stream.readDesktopPacket(true) { error("Unexpected ACK") } as DisplayCatalog
        assertEquals(listOf(RemoteDisplay(2, 1920, 1080, true)), packet.displays)
        assertFalse(packet.showChoices)
        assertTrue(runCatching { WireFixture(catalog).readDesktopPacket(false) {} }.isFailure)
        catalog[16] = 3
        assertTrue(runCatching { WireFixture(catalog).readDesktopPacket(true) {} }.isFailure)
    }

    @Test
    fun viewOnlyChosenDuringReconfigurationStillBlocksInputOnTheNewPicture() = runTest {
        val session = DesktopSession()
        val spec = DisplaySpec(320, 180, Avc)
        val sender = DesktopInput(spec, true)
        val monitor = RemoteDisplay(1, 320, 180, true)
        val first = DisplayCatalog(1, 0, 1, 320, 180, listOf(monitor))
        session.targets.configure(first, sender)
        session.targets.present(sender, spec, first)

        // The host moved the display after the last composition but before the click.
        val moved = first.copy(epoch = 2)
        session.targets.configure(moved, sender)
        session.setControl(false)
        session.targets.present(sender, spec, moved)
        checkNotNull(session.targets.state.value.input).tap(12, 34, false)
        sender.acknowledge()
        sender.writeNext(wire)
        assertArrayEquals(byteArrayOf(0), wire.sent)
    }

    @Test
    fun viewOnlyInvalidatesQueuedInputButKeepsDecoderAcknowledgements() = runTest {
        val input = DesktopInput(DisplaySpec(1280, 720, Avc), true)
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
        input.text("x".repeat(256) + "😀")
        input.writeNext(wire)
        assertEquals(256 * 12, wire.sent.size)
        input.writeNext(wire)
        assertEquals(257 * 12, wire.sent.size)
        val expected = byteArrayOf(2, 1, 1, 1, -10, 0, 2, 0, 1, 1, -10, 0)
        assertArrayEquals(expected, wire.sent.takeLast(12).toByteArray())
    }

    @Test
    fun touchpadKeepsSlowScrollAndTracksDragReversalsAfterSlop() = runTest {
        val input = DesktopInput(DisplaySpec(100, 100, Avc), true)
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
        val expected = byteArrayOf(5, 0, 51, 0, 50, 0, 0, 0, 10)
        assertArrayEquals(expected, wire.sent.drop(6).toByteArray())
    }

    @Test
    fun switchedPointerNeverMergesIntoSentMotionOrAcrossAnAcknowledgement() = runTest {
        val sender = DesktopInput(DisplaySpec(320, 180, Avc), true)
        val input = sender.forDisplay(DisplaySpec(100, 100, Avc), true)
        input.move(1, 0)
        sender.writeNext(wire)
        input.move(2, 0)
        sender.acknowledge()
        input.move(3, 0)
        repeat(3) { sender.writeNext(wire) }
        val expected = byteArrayOf(3, 0, 0, 51, 0, 50, 3, 0, 0, 53, 0, 50, 0, 3, 0, 0, 56, 0, 50)
        assertArrayEquals(expected, wire.sent)
    }

    @Test
    fun slowPeerKeepsLatestPointerAndTotalScrollAcrossInputBarriers() = runTest {
        val input = DesktopInput(DisplaySpec(800, 800, Avc), true)
        repeat(200) { input.move(1, -1) }
        input.click(false)
        repeat(200) { input.scroll(1, -1) }
        input.acknowledge()
        input.scroll(-2, 3)
        repeat(5) { input.writeNext(wire) }
        val expected =
            byteArrayOf(3, 0, 2, 88, 0, -56) +
                byteArrayOf(3, 1, 2, 88, 0, -56, 3, 0, 2, 88, 0, -56) +
                byteArrayOf(5, 2, 88, 0, -56, 0, -56, -1, 56) +
                byteArrayOf(0) +
                byteArrayOf(5, 2, 88, 0, -56, -1, -2, 0, 3)
        assertArrayEquals(expected, wire.sent)
    }

    @Test
    fun scrollNeverCrossesKeysOwnershipOrTheSignedWireRange() = runTest {
        val input = DesktopInput(DisplaySpec(100, 100, Avc), true)
        input.scroll(-1, 2)
        input.setControl(false)
        input.setControl(true)
        input.scroll(32767, 0)
        input.scroll(1, -1)
        input.key(65)
        input.scroll(0, 2)
        repeat(5) { input.writeNext(wire) }
        val expected =
            byteArrayOf(5, 0, 50, 0, 50, 127, -1, 0, 0) +
                byteArrayOf(5, 0, 50, 0, 50, 0, 1, -1, -1) +
                byteArrayOf(2, 1, 0, 0, 0, 65, 2, 0, 0, 0, 0, 65) +
                byteArrayOf(5, 0, 50, 0, 50, 0, 0, 0, 2)
        assertArrayEquals(expected, wire.sent)
    }

    @Test
    fun clickReleasesAtClampedPositionAndWheelMatchesHostFeature() = runTest {
        val display = DisplaySpec(300, 200, Avc)
        val input = DesktopInput(display, true)
        input.tap(400, -2, true)
        input.scroll(-2, 3)
        repeat(2) { input.writeNext(wire) }
        val expected =
            byteArrayOf(3, 4, 1, 43, 0, 0, 3, 0, 1, 43, 0, 0, 5, 1, 43, 0, 0, -1, -2, 0, 3)
        assertArrayEquals(expected, wire.sent)
        val linux = DesktopInput(display, false)
        val wheel = WireFixture()
        repeat(2) { linux.scroll(0, -3) }
        repeat(2) { linux.writeNext(wheel) }
        val pulse = byteArrayOf(3, 8, 0, -106, 0, 100, 3, 0, 0, -106, 0, 100)
        assertArrayEquals(pulse + pulse, wheel.sent)
    }

    private fun assertKeyRunsFollowedByAck(
        bytes: ByteArray,
        expectedRuns: List<Pair<Int, Int>>,
    ) {
        assertEquals(expectedRuns.sumOf { it.second } * 12 + 1, bytes.size)
        val buffer = ByteBuffer.wrap(bytes)
        for ((symbol, count) in expectedRuns) {
            repeat(count) {
                assertEquals(2, buffer.get().toInt())
                assertEquals(1, buffer.get().toInt())
                assertEquals(symbol, buffer.int)
                assertEquals(2, buffer.get().toInt())
                assertEquals(0, buffer.get().toInt())
                assertEquals(symbol, buffer.int)
            }
        }
        assertEquals(0, buffer.get().toInt())
        assertFalse(buffer.hasRemaining())
    }

    @Test
    fun revokingControlMidPasteDropsRemainingChunksAndFreesTextCapacity() = runTest {
        val spec = DisplaySpec(320, 180, Avc)
        val sender = DesktopInput(spec, true)
        val input = sender.forDisplay(spec, controlling = true)

        assertEquals(DesktopTextResult.Accepted, input.text("x".repeat(32_768)))
        sender.writeNext(wire)
        assertEquals(256 * 12, wire.sent.size)

        input.setControl(false)
        sender.writeNext(wire)
        assertEquals(256 * 12, wire.sent.size)

        input.setControl(true)
        assertEquals(DesktopTextResult.Accepted, input.text("y".repeat(32_768)))
        val ack = launch(start = CoroutineStart.UNDISPATCHED) { sender.acknowledge() }
        repeat(128 + 1) { sender.writeNext(wire) }
        ack.join()

        assertKeyRunsFollowedByAck(wire.sent, listOf('x'.code to 256, 'y'.code to 32_768))
    }
}
