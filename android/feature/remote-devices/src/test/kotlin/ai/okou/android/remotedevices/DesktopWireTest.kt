package ai.okou.android.remotedevices

import ai.okou.android.api.expectFailure
import java.nio.ByteBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

internal class DesktopWireTest {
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
        val frame = channel.readDesktopPacket(false) { acks++ } as VideoFrame
        assertTrue(frame.key)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1), frame.bytes)
        assertEquals(1, acks)
        assertTrue(runCatching { WireFixture(prefix + display).negotiateDesktop(Avc) }.isFailure)
        val invalid = WireFixture(byteArrayOf(2, 1, 0, 0, 1))
        expectFailure<SessionException> { invalid.readDesktopPacket(false) {} }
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
    fun switchingRejectsOldGesturesAndKeepsViewOnlyThroughHotplugAndRapidSelection() = runTest {
        val spec = DisplaySpec(320, 180, Avc)
        val sender = DesktopInput(spec, true)
        val targets = DesktopTargets(DesktopPreferences())
        val first = RemoteDisplay(1, 320, 180, true)
        val second = RemoteDisplay(2, 180, 320, false)
        val original = DisplayCatalog(1, 0, 1, 320, 180, listOf(first))
        targets.configure(original, sender)
        targets.present(sender, spec, original)
        val old = checkNotNull(targets.state.value.input)
        val both = original.copy(displays = listOf(first, second))
        targets.configure(both, sender)
        assertTrue(targets.state.value.input === old)
        old.tap(12, 34, false)
        targets.setControl(false)
        targets.select(2)
        assertEquals(2, targets.state.value.selected)
        targets.select(2)
        targets.select(1)
        assertEquals(1, targets.state.value.selected)
        val intermediate = both.copy(epoch = 2, selection = 1, active = 2)
        targets.configure(intermediate, sender)
        assertTrue(targets.state.value.waitingForHost)
        assertEquals(1, targets.state.value.selected)
        targets.present(sender, spec, intermediate)
        assertEquals(null, targets.state.value.input)
        val removed = original.copy(epoch = 3, selection = 2, active = 0, width = 0, height = 0)
        assertTrue(removed.showChoices)
        targets.configure(removed, sender)
        assertEquals(0, targets.state.value.selected)
        assertTrue(targets.state.value.waitingForHost)
        targets.select(1)
        val latest = original.copy(epoch = 4, selection = 3)
        targets.configure(latest, sender)
        assertFalse(targets.state.value.waitingForHost)
        assertEquals(null, targets.state.value.input)
        sender.ready(4)
        targets.present(sender, spec, latest)
        assertEquals(null, checkNotNull(targets.state.value.input).control.value)
        old.setControl(true)
        old.key(13)
        sender.acknowledge()
        val wire = WireFixture()
        repeat(6) { sender.writeNext(wire) }
        val expected = byteArrayOf(4, 0, 0, 0, 2, 4, 0, 0, 0, 1, 4, 0, 0, 0, 1, 6, 0, 0, 0, 4, 0)
        assertArrayEquals(expected, wire.sent)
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
        val wire = WireFixture()
        sender.writeNext(wire)
        assertArrayEquals(byteArrayOf(0), wire.sent)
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
        val expected = byteArrayOf(2, 1, 1, 1, -10, 0, 2, 0, 1, 1, -10, 0)
        assertArrayEquals(expected, wire.sent.takeLast(12).toByteArray())
    }

    @Test
    fun textCollapsesCrlfToOneReturnAcrossPacketsAndPreservesAdjacentKeystrokes() = runTest {
        fun decodeStrokes(bytes: ByteArray): List<Int> {
            assertEquals(0, bytes.size % 12)
            val buffer = ByteBuffer.wrap(bytes)
            return List(bytes.size / 12) {
                assertEquals(2, buffer.get().toInt())
                assertEquals(1, buffer.get().toInt())
                val symbol = buffer.int
                assertEquals(2, buffer.get().toInt())
                assertEquals(0, buffer.get().toInt())
                assertEquals(symbol, buffer.int)
                symbol
            }
        }

        suspend fun record(send: DesktopInput.() -> Unit): List<List<Int>> {
            val input = DesktopInput(DisplaySpec(320, 180, Avc), false)
            val packets = mutableListOf<ByteArray>()
            val sink =
                object : ComputerStream {
                    override suspend fun read(size: Int): ByteArray = error("Unexpected read")

                    override suspend fun write(bytes: ByteArray) {
                        packets += bytes.copyOf()
                    }
                }
            input.send()
            input.acknowledge()
            while (true) {
                input.writeNext(sink)
                if (packets.last().contentEquals(byteArrayOf(0))) {
                    return packets.dropLast(1).map(::decodeStrokes)
                }
            }
        }

        val singleReturn = listOf(0x61, 0xff0d, 0x62)
        val doubleReturn = listOf(0x61, 0xff0d, 0xff0d, 0x62)
        assertEquals(listOf(singleReturn), record { text("a\rb") })
        assertEquals(listOf(singleReturn), record { text("a\nb") })
        assertEquals(listOf(singleReturn), record { text("a\r\nb") })
        assertEquals(listOf(listOf(0xff0d)), record { text("\r\n") })
        assertEquals(listOf(doubleReturn), record { text("a\n\nb") })
        assertEquals(listOf(doubleReturn), record { text("a\r\n\r\nb") })
        assertEquals(listOf(doubleReturn), record { text("a\n\rb") })
        assertEquals(listOf(doubleReturn), record { text("a\r\r\nb") })
        val separateEdits = record {
            text("a\r")
            text("\nb")
        }
        assertEquals(listOf(listOf(0x61, 0xff0d), listOf(0xff0d, 0x62)), separateEdits)
        val withEnter = record {
            text("a\r\n")
            key(0xff0d)
        }
        assertEquals(listOf(listOf(0x61, 0xff0d), listOf(0xff0d)), withEnter)
        val emoji = record { text("🚀\r\n😀") }
        assertEquals(listOf(listOf(0x0101f680, 0xff0d, 0x0101f600)), emoji)

        val split = record { text("a".repeat(255) + "\r\n🚀") }
        assertEquals(listOf(List(255) { 0x61 } + 0xff0d, listOf(0x0101f680)), split)

        val emojiSplit = record { text("a".repeat(254) + "🚀\r\n😀") }
        assertEquals(
            listOf(List(254) { 0x61 } + listOf(0x0101f680, 0xff0d), listOf(0x0101f600)),
            emojiSplit,
        )

        val exactBoundary = record { text("a".repeat(255) + "\r\n") }
        assertEquals(listOf(List(255) { 0x61 } + 0xff0d), exactBoundary)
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
        val expected = byteArrayOf(5, 0, 51, 0, 50, 0, 0, 0, 10)
        assertArrayEquals(expected, wire.sent.drop(6).toByteArray())
    }

    @Test
    fun switchedPointerNeverMergesIntoSentMotionOrAcrossAnAcknowledgement() = runTest {
        val sender = DesktopInput(DisplaySpec(320, 180, Avc), true)
        val input = sender.forDisplay(DisplaySpec(100, 100, Avc), true)
        val wire = WireFixture()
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
        val wire = WireFixture()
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
        val wire = WireFixture()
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
        val wire = WireFixture()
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

    private class SuspendedWire : ComputerStream {
        private val wire = WireFixture()
        val firstWriteStarted = CompletableDeferred<Unit>()
        val releaseFirstWrite = CompletableDeferred<Unit>()
        private var blocked = false
        val sent: ByteArray
            get() = wire.sent

        override suspend fun read(size: Int) = wire.read(size)

        override suspend fun write(bytes: ByteArray) {
            if (!blocked) {
                blocked = true
                firstWriteStarted.complete(Unit)
                releaseFirstWrite.await()
            }
            wire.write(bytes)
        }
    }

    private fun assertKeyRunsFollowedByAck(
        bytes: ByteArray,
        expectedRuns: List<Pair<Int, Int>>,
    ) {
        val totalStrokes = expectedRuns.sumOf { it.second }
        assertEquals(totalStrokes * 12 + 1, bytes.size)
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
    fun pasteAtEmptyQueueLimitFinishesOnceAndOversizedPasteRejectsWithoutDisconnecting() = runTest {
        suspend fun runCase(
            pasteChars: Int,
            expectedResult: DesktopTextResult,
            expectedWritten: Int,
        ) {
            val spec = DisplaySpec(320, 180, Avc)
            val sender = DesktopInput(spec, true)
            val input = sender.forDisplay(spec, controlling = true)
            val wire = SuspendedWire()
            input.key('a'.code)
            val firstWrite = launch(start = CoroutineStart.UNDISPATCHED) { sender.writeNext(wire) }
            wire.firstWriteStarted.await()

            assertEquals(expectedResult, input.text("x".repeat(pasteChars)))

            wire.releaseFirstWrite.complete(Unit)
            firstWrite.join()
            val ack = launch(start = CoroutineStart.UNDISPATCHED) { sender.acknowledge() }
            val expectedChunks = if (expectedWritten == 0) 0 else (expectedWritten + 255) / 256
            repeat(expectedChunks + 1) { sender.writeNext(wire) }
            ack.join()

            assertKeyRunsFollowedByAck(
                wire.sent,
                listOf('a'.code to 1, 'x'.code to expectedWritten),
            )
        }

        runCase(32_768, DesktopTextResult.Accepted, 32_768)
        runCase(32_769, DesktopTextResult.Rejected.TooLong, 0)
        runCase(40_000, DesktopTextResult.Rejected.TooLong, 0)
    }

    @Test
    fun pasteUnderKeyBackpressureSucceedsWithFreeSlotAndRejectsAtomicallyWhenFull() = runTest {
        suspend fun runCase(
            earlierKeys: Int,
            pasteChars: Int,
            expectedResult: DesktopTextResult,
            expectedWritten: Int,
        ) {
            val spec = DisplaySpec(320, 180, Avc)
            val sender = DesktopInput(spec, true)
            val input = sender.forDisplay(spec, controlling = true)
            val wire = SuspendedWire()
            input.key('a'.code)
            val firstWrite = launch(start = CoroutineStart.UNDISPATCHED) { sender.writeNext(wire) }
            wire.firstWriteStarted.await()

            repeat(earlierKeys) { input.key('b'.code) }
            assertEquals(expectedResult, input.text("x".repeat(pasteChars)))

            wire.releaseFirstWrite.complete(Unit)
            firstWrite.join()
            val ack = launch(start = CoroutineStart.UNDISPATCHED) { sender.acknowledge() }
            val expectedChunks = if (expectedWritten == 0) 0 else (expectedWritten + 255) / 256
            repeat(earlierKeys + expectedChunks + 1) { sender.writeNext(wire) }
            ack.join()

            assertKeyRunsFollowedByAck(
                wire.sent,
                listOf('a'.code to 1, 'b'.code to earlierKeys, 'x'.code to expectedWritten),
            )
        }

        runCase(127, 256, DesktopTextResult.Accepted, 256)
        runCase(127, 257, DesktopTextResult.Accepted, 257)
        runCase(127, 32_769, DesktopTextResult.Rejected.TooLong, 0)
        runCase(128, 1, DesktopTextResult.Rejected.QueueBusy, 0)
        runCase(128, 257, DesktopTextResult.Rejected.QueueBusy, 0)
    }

    @Test
    fun queuedTextBudgetRejectsSecondPasteOverRemainingCapacityWithoutTruncatingFirst() = runTest {
        val spec = DisplaySpec(320, 180, Avc)
        val sender = DesktopInput(spec, true)
        val input = sender.forDisplay(spec, controlling = true)
        val wire = SuspendedWire()
        input.key('a'.code)
        val firstWrite = launch(start = CoroutineStart.UNDISPATCHED) { sender.writeNext(wire) }
        wire.firstWriteStarted.await()

        assertEquals(DesktopTextResult.Accepted, input.text("b".repeat(32_512)))
        assertEquals(DesktopTextResult.Rejected.QueueBusy, input.text("x".repeat(257)))
        assertEquals(DesktopTextResult.Accepted, input.text("x".repeat(256)))
        assertEquals(DesktopTextResult.Rejected.QueueBusy, input.text("y"))

        wire.releaseFirstWrite.complete(Unit)
        firstWrite.join()
        // Draining one 256-code-point chunk frees capacity for a follow-up edit.
        sender.writeNext(wire)
        assertEquals(DesktopTextResult.Accepted, input.text("y".repeat(256)))

        val ack = launch(start = CoroutineStart.UNDISPATCHED) { sender.acknowledge() }
        // Remaining chunks: 126 of 'b', 1 of 'x', 1 of 'y', plus trailing ACK.
        repeat(126 + 1 + 1 + 1) { sender.writeNext(wire) }
        ack.join()

        assertKeyRunsFollowedByAck(
            wire.sent,
            listOf('a'.code to 1, 'b'.code to 32_512, 'x'.code to 256, 'y'.code to 256),
        )
    }

    @Test
    fun revokingControlMidPasteDropsRemainingChunksAndFreesTextCapacity() = runTest {
        val spec = DisplaySpec(320, 180, Avc)
        val sender = DesktopInput(spec, true)
        val input = sender.forDisplay(spec, controlling = true)
        val wire = WireFixture()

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
