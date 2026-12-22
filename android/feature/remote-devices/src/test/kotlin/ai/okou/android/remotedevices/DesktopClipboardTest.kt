@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package ai.okou.android.remotedevices

import java.nio.ByteBuffer
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class DesktopClipboardTest {
    private class Stream : ComputerStream, DesktopLink {
        val sent = WireFixture()
        val packets = Channel<ByteArray>(Channel.UNLIMITED)
        var opens = 0

        override fun path(): DesktopPath? = null

        override suspend fun isMac() = false

        override suspend fun withClipboard(use: suspend (ComputerStream) -> Unit) {
            opens++
            use(this)
        }

        override suspend fun read(size: Int) = packets.receive().also { check(it.size == size) }

        override suspend fun write(bytes: ByteArray) = sent.write(bytes)

        fun frame(kind: Int, body: ByteArray = byteArrayOf()) {
            packets.trySend(ByteBuffer.allocate(5).put(kind.toByte()).putInt(body.size).array())
            if (body.isNotEmpty()) packets.trySend(body)
        }
    }

    private class Phone : PhoneClipboard {
        var received: ByteArray? = null

        override suspend fun send(stream: ComputerStream) = stream.sendClipboardText("hello")

        override suspend fun receive(offer: ClipboardOffer, stream: ComputerStream) {
            received =
                when (offer) {
                    is ClipboardOffer.File -> stream.read(offer.size)
                    is ClipboardOffer.Text -> offer.value.encodeToByteArray()
                    is ClipboardOffer.Image -> offer.png
                }
        }
    }

    @Test
    fun helperUsesTheActiveDesktopGrantAndDoesNotRequestAnotherTicket() = runTest {
        val wire = WireFixture()
        wire.writeFrame(json("""{"type":"opened"}"""))
        val stream = WireFixture(wire.sent)
        stream.openClipboard("desktop-grant")
        assertEquals(
            json(
                """{"target":"svc:control","operation":"desktop","authorization":{"desktop":"desktop-grant"}}""",
            ),
            WireFixture(stream.sent).readFrame(),
        )
    }

    @Test
    fun sendIsExplicitSerialAndNeedsAnAcknowledgementBeforeSuccess() = runTest {
        val exchange = ClipboardExchange { true }
        val stream = Stream()
        val phone = Phone()
        val serving = launch { exchange.serve(stream) }
        stream.frame(9)
        runCurrent()
        assertTrue(stream.sent.sent.isEmpty())
        val ready = exchange.state.value
        exchange.request(phone, ready, receive = false)
        exchange.request(phone, ready, receive = false)
        runCurrent()
        assertEquals(TransferStatus.Busy, exchange.state.value.status)
        val expected = byteArrayOf(1, 0, 0, 0, 5) + "hello".encodeToByteArray()
        assertArrayEquals(expected, stream.sent.sent)
        stream.frame(6, ByteArray(4))
        runCurrent()
        assertEquals(TransferStatus.Sent, exchange.state.value.status)
        assertArrayEquals(expected, stream.sent.sent)
        exchange.request(phone, exchange.state.value, receive = false)
        runCurrent()
        stream.frame(7)
        runCurrent()
        assertEquals(TransferStatus.Failed, exchange.state.value.status)
        serving.cancelAndJoin()
    }

    @Test
    fun hostCopiesBeforeAndDuringAnUploadCannotCancelItOrAcknowledgeIt() = runTest {
        val exchange = ClipboardExchange { true }
        val stream = Stream()
        val phone = Phone()
        val serving = launch { exchange.serve(stream) }
        stream.frame(11)
        // The member taps Send while a host offer is still being read.
        stream.packets.trySend(byteArrayOf(1, 0, 0, 0, 1))
        runCurrent()
        exchange.request(phone, exchange.state.value, receive = false)
        stream.packets.trySend(byteArrayOf(65))
        runCurrent()
        val expected = byteArrayOf(1, 0, 0, 0, 5) + "hello".encodeToByteArray()
        assertArrayEquals(expected, stream.sent.sent)
        stream.frame(8)
        stream.frame(1, "new".encodeToByteArray())
        runCurrent()
        assertEquals(TransferStatus.Busy, exchange.state.value.status)
        stream.frame(6, ByteArray(4))
        runCurrent()
        assertEquals(TransferStatus.Sent, exchange.state.value.status)
        assertNull(exchange.state.value.offer)
        assertNull(phone.received)
        assertArrayEquals(expected, stream.sent.sent)
        stream.frame(1, "later".encodeToByteArray())
        runCurrent()
        assertEquals("later", (exchange.state.value.offer as ClipboardOffer.Text).value)
        serving.cancelAndJoin()
    }

    @Test
    fun missingAcknowledgementExpiresWithoutReplayingTheUpload() = runTest {
        val stream = Stream()
        val exchange = ClipboardExchange { true }
        val serving = launch {
            val failure = runCatching { exchange.serve(stream) }.exceptionOrNull()
            assertTrue(failure is SessionException)
            exchange.unavailable()
        }
        stream.frame(9)
        runCurrent()
        exchange.request(Phone(), exchange.state.value, receive = false)
        runCurrent()
        assertEquals(TransferStatus.Busy, exchange.state.value.status)
        advanceTimeBy(120_001)
        serving.join()
        assertEquals(TransferStatus.Unavailable, exchange.state.value.status)
        assertEquals(10, stream.sent.sent.size)
    }

    @Test
    fun hostChangesInvalidateEarlierOffersAndOnlyExplicitRequestsReadFiles() = runTest {
        val exchange = ClipboardExchange { true }
        val stream = Stream()
        val phone = Phone()
        val serving = launch { exchange.serve(stream) }
        stream.frame(11)
        stream.frame(1, "private".encodeToByteArray())
        runCurrent()
        val stale = exchange.state.value
        stream.frame(8)
        stream.frame(
            3,
            ByteBuffer.allocate(8).putInt(7).putInt(2).array() + "a.txt".encodeToByteArray(),
        )
        runCurrent()
        exchange.request(phone, stale, receive = true)
        runCurrent()
        assertNull(phone.received)
        assertTrue(stream.sent.sent.isEmpty())
        val offer = exchange.state.value
        assertEquals("a.txt", (offer.offer as ClipboardOffer.File).name)
        exchange.request(phone, offer, receive = true)
        runCurrent()
        assertArrayEquals(byteArrayOf(4, 0, 0, 0, 4, 0, 0, 0, 7), stream.sent.sent)
        stream.frame(5, byteArrayOf(1, 2))
        runCurrent()
        assertArrayEquals(byteArrayOf(1, 2), phone.received)
        stream.frame(10)
        runCurrent()
        assertFalse(exchange.state.value.canTransfer)
        assertNull(exchange.state.value.offer)
        serving.cancelAndJoin()
    }

    @Test
    fun unsupportedSessionHidesTheToolAndADifferentSessionCanUnlockIt() = runTest {
        val clipboard = DesktopClipboard()
        val stream = Stream()
        val control = MutableStateFlow<Any?>(Any())
        val serving = launch { clipboard.run(stream, control) }
        runCurrent()
        assertNull(clipboard.exchange.value)
        stream.frame(12)
        runCurrent()
        assertNull(clipboard.exchange.value)
        assertEquals(1, stream.opens)
        control.value = Any()
        stream.frame(10)
        runCurrent()
        val exchange = checkNotNull(clipboard.exchange.value)
        assertFalse(exchange.state.value.canTransfer)
        stream.frame(11)
        runCurrent()
        assertTrue(exchange.state.value.canTransfer)
        assertEquals(2, stream.opens)
        serving.cancelAndJoin()
    }

    @Test
    fun failedHandshakeCanBeRetriedWithoutDismissingThePanel() = runTest {
        val clipboard = DesktopClipboard()
        val stream = Stream()
        val serving = launch { clipboard.run(stream, MutableStateFlow(Any())) }
        stream.frame(8)
        runCurrent()
        assertEquals(TransferStatus.Unavailable, clipboard.exchange.value?.state?.value?.status)
        clipboard.reset()
        runCurrent()
        assertEquals(TransferStatus.Waiting, clipboard.exchange.value?.state?.value?.status)
        stream.frame(9)
        runCurrent()
        assertEquals(TransferStatus.Ready, clipboard.exchange.value?.state?.value?.status)
        assertEquals(2, stream.opens)
        serving.cancelAndJoin()
    }

    @Test
    fun viewOnlyEndsTheHelperAndRetakingControlCannotUseAnOldCallback() = runTest {
        val clipboard = DesktopClipboard()
        val stream = Stream()
        val control = MutableStateFlow<Any?>(Any())
        val serving = launch { clipboard.run(stream, control) }
        stream.frame(11)
        stream.frame(2, PngMagic)
        runCurrent()
        val old = checkNotNull(clipboard.exchange.value)
        val offer = old.state.value
        assertTrue(offer.offer is ClipboardOffer.Image)
        control.value = null
        runCurrent()
        assertNull(clipboard.exchange.value)
        control.value = Any()
        stream.frame(11)
        runCurrent()
        val fresh = checkNotNull(clipboard.exchange.value)
        assertEquals(2, stream.opens)
        assertTrue(old !== fresh)
        assertNull(fresh.state.value.offer)
        old.request(Phone(), offer, receive = false)
        runCurrent()
        assertTrue(stream.sent.sent.isEmpty())
        serving.cancelAndJoin()
        assertNull(clipboard.exchange.value)
    }

    @Test
    fun rejectsUnsafeNamesUnsolicitedFilesAndInvalidLengthsBeforeAllocation() = runTest {
        for (name in listOf("", "../private", ".hidden", "a\\b", "a\u0000b", "x".repeat(256))) {
            assertTrue(runCatching { clipboardName(name) }.isFailure)
        }
        val stream = WireFixture()
        assertTrue(runCatching { stream.sendClipboardText("我".repeat(TextLimit / 2)) }.isFailure)
        assertTrue(stream.sent.isEmpty())
        for ((kind, length) in
            listOf(1 to TextLimit + 1, 2 to PngLimit + 1, 3 to 264, 5 to FileLimit, 6 to 4)) {
            val wire =
                WireFixture(
                    ByteBuffer.allocate(10)
                        .put(9)
                        .putInt(0)
                        .put(kind.toByte())
                        .putInt(length)
                        .array(),
                )
            val error = runCatching { ClipboardExchange { true }.serve(wire) }.exceptionOrNull()
            assertTrue(error is IllegalStateException || error is IllegalArgumentException)
        }
    }
}
