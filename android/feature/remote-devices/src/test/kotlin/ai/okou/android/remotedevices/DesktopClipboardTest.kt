@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package ai.okou.android.remotedevices

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal class DesktopClipboardTest {
    private val stream = Stream()
    private val phone = Phone()
    private val clipboard = DesktopClipboard()

    private class Stream : ComputerStream, DesktopLink {
        val sent = WireFixture()
        val packets = Channel<ByteArray>(Channel.UNLIMITED)
        var opens = 0
        var active = 0

        override fun path(): DesktopPath? = null

        override suspend fun isMac() = false

        override suspend fun withClipboard(use: suspend (ComputerStream) -> Unit) {
            opens++
            active++
            try {
                use(this)
            } finally {
                active--
            }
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

    private fun TestScope.receiveFrame(stream: Stream, kind: Int, body: ByteArray = byteArrayOf()) {
        runStep { stream.frame(kind, body) }
    }

    private fun fileOffer(id: Int, length: Int, name: ByteArray): ByteArray =
        ByteBuffer.allocate(8).putInt(id).putInt(length).array() + name

    private fun fileOffer(id: Int, length: Int, name: String): ByteArray =
        fileOffer(id, length, name.encodeToByteArray())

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
        val serving = launch { exchange.serve(stream) }
        receiveFrame(stream, 9)
        assertTrue(stream.sent.sent.isEmpty())
        val ready = exchange.state.value
        exchange.request(phone, ready, receive = false)
        runStep { exchange.request(phone, ready, receive = false) }
        assertEquals(TransferStatus.Busy, exchange.state.value.status)
        val expected = byteArrayOf(1, 0, 0, 0, 5) + "hello".encodeToByteArray()
        assertArrayEquals(expected, stream.sent.sent)
        receiveFrame(stream, 6, ByteArray(4))
        assertEquals(TransferStatus.Sent, exchange.state.value.status)
        assertArrayEquals(expected, stream.sent.sent)
        runStep { exchange.request(phone, exchange.state.value, receive = false) }
        receiveFrame(stream, 7)
        assertEquals(TransferStatus.Failed, exchange.state.value.status)
        serving.cancelAndJoin()
    }

    @Test
    fun hostCopiesBeforeAndDuringAnUploadCannotCancelItOrAcknowledgeIt() = runTest {
        val exchange = ClipboardExchange { true }
        val serving = launch { exchange.serve(stream) }
        stream.frame(11)
        // The member taps Send while a host offer is still being read.
        runStep { stream.packets.trySend(byteArrayOf(1, 0, 0, 0, 1)) }
        exchange.request(phone, exchange.state.value, receive = false)
        runStep { stream.packets.trySend(byteArrayOf(65)) }
        val expected = byteArrayOf(1, 0, 0, 0, 5) + "hello".encodeToByteArray()
        assertArrayEquals(expected, stream.sent.sent)
        stream.frame(8)
        receiveFrame(stream, 1, "new".encodeToByteArray())
        assertEquals(TransferStatus.Busy, exchange.state.value.status)
        stream.frame(8)
        receiveFrame(stream, 3, fileOffer(9, 2, ".env"))
        assertEquals(TransferStatus.Busy, exchange.state.value.status)
        receiveFrame(stream, 6, ByteArray(4))
        assertEquals(TransferStatus.Sent, exchange.state.value.status)
        assertNull(exchange.state.value.offer)
        assertNull(phone.received)
        assertArrayEquals(expected, stream.sent.sent)
        receiveFrame(stream, 1, "later".encodeToByteArray())
        assertEquals("later", (exchange.state.value.offer as ClipboardOffer.Text).value)
        serving.cancelAndJoin()
    }

    @Test
    fun missingAcknowledgementExpiresWithoutReplayingTheUpload() = runTest {
        val exchange = ClipboardExchange { true }
        val serving = launch {
            val failure = runCatching { exchange.serve(stream) }.exceptionOrNull()
            assertTrue(failure is SessionException)
            exchange.unavailable()
        }
        receiveFrame(stream, 9)
        runStep { exchange.request(Phone(), exchange.state.value, receive = false) }
        assertEquals(TransferStatus.Busy, exchange.state.value.status)
        advanceTimeBy(120_001)
        serving.join()
        assertEquals(TransferStatus.Unavailable, exchange.state.value.status)
        assertEquals(10, stream.sent.sent.size)
    }

    @Test
    fun hostChangesInvalidateEarlierOffersAndOnlyExplicitRequestsReadFiles() = runTest {
        val exchange = ClipboardExchange { true }
        val serving = launch { exchange.serve(stream) }
        stream.frame(11)
        receiveFrame(stream, 1, "private".encodeToByteArray())
        val stale = exchange.state.value
        stream.frame(8)
        stream.frame(3, fileOffer(7, 2, "a.txt"))
        runCurrent()
        runStep { exchange.request(phone, stale, receive = true) }
        assertNull(phone.received)
        assertTrue(stream.sent.sent.isEmpty())
        val offer = exchange.state.value
        assertEquals("a.txt", (offer.offer as ClipboardOffer.File).name)
        runStep { exchange.request(phone, offer, receive = true) }
        assertArrayEquals(byteArrayOf(4, 0, 0, 0, 4, 0, 0, 0, 7), stream.sent.sent)
        receiveFrame(stream, 5, byteArrayOf(1, 2))
        assertArrayEquals(byteArrayOf(1, 2), phone.received)
        receiveFrame(stream, 10)
        assertFalse(exchange.state.value.canTransfer)
        assertNull(exchange.state.value.offer)
        serving.cancelAndJoin()
    }

    @Test
    fun unsupportedSessionHidesTheToolAndADifferentSessionCanUnlockIt() = runTest {
        val control = MutableStateFlow<Any?>(Any())
        val serving = launch { clipboard.run(stream, control) }
        runCurrent()
        assertNull(clipboard.exchange.value)
        receiveFrame(stream, 12)
        assertNull(clipboard.exchange.value)
        assertEquals(0, stream.active)
        advanceTimeBy(60_000)
        runCurrent()
        assertNull(clipboard.exchange.value)
        assertEquals(1, stream.opens)
        control.value = Any()
        receiveFrame(stream, 10)
        val exchange = checkNotNull(clipboard.exchange.value)
        assertFalse(exchange.state.value.canTransfer)
        receiveFrame(stream, 11)
        assertTrue(exchange.state.value.canTransfer)
        assertEquals(2, stream.opens)
        serving.cancelAndJoin()
    }

    @Test
    fun failedHandshakeCanBeRetriedWithoutDismissingThePanel() = runTest {
        val serving = launch { clipboard.run(stream, MutableStateFlow(Any())) }
        receiveFrame(stream, 8)
        assertEquals(TransferStatus.Unavailable, clipboard.exchange.value?.state?.value?.status)
        runStep { clipboard.reset() }
        assertEquals(TransferStatus.Waiting, clipboard.exchange.value?.state?.value?.status)
        receiveFrame(stream, 9)
        assertEquals(TransferStatus.Ready, clipboard.exchange.value?.state?.value?.status)
        assertEquals(2, stream.opens)
        serving.cancelAndJoin()
    }

    @Test
    fun viewOnlyEndsTheHelperAndRetakingControlCannotUseAnOldCallback() = runTest {
        val control = MutableStateFlow<Any?>(Any())
        val serving = launch { clipboard.run(stream, control) }
        stream.frame(11)
        receiveFrame(stream, 2, PngMagic)
        val old = checkNotNull(clipboard.exchange.value)
        val offer = old.state.value
        assertTrue(offer.offer is ClipboardOffer.Image)
        runStep { control.value = null }
        assertNull(clipboard.exchange.value)
        control.value = Any()
        receiveFrame(stream, 11)
        val fresh = checkNotNull(clipboard.exchange.value)
        assertEquals(2, stream.opens)
        assertTrue(old !== fresh)
        assertNull(fresh.state.value.offer)
        runStep { old.request(Phone(), offer, receive = false) }
        assertTrue(stream.sent.sent.isEmpty())
        serving.cancelAndJoin()
        assertNull(clipboard.exchange.value)
    }

    @Test
    fun unsupportedFilenameClearsOfferAndAllowsLaterValidOffersWithoutRetry() = runTest {
        val control = MutableStateFlow<Any?>(Any())
        val serving = launch { clipboard.run(stream, control) }
        stream.frame(11)
        receiveFrame(stream, 1, "before".encodeToByteArray())
        val exchange = checkNotNull(clipboard.exchange.value)
        assertEquals("before", (exchange.state.value.offer as ClipboardOffer.Text).value)

        // An unsupported filename clears the previous offer even without a preceding kind 8.
        receiveFrame(stream, 3, fileOffer(1, 2, ".gitignore"))
        assertEquals(TransferStatus.Ready, exchange.state.value.status)
        assertNull(exchange.state.value.offer)

        // Host sequence: kind 8, kind 3 (.env, 2 bytes), kind 8, kind 1 (valid text).
        stream.frame(8)
        receiveFrame(stream, 3, fileOffer(2, 2, ".env"))
        assertEquals(TransferStatus.Ready, exchange.state.value.status)
        assertNull(exchange.state.value.offer)
        assertTrue(stream.sent.sent.isEmpty())

        val unsafeNames = listOf("../private", " ", "a\\b", "Icon\r", "a\u0000b", "a\u202eb")
        for ((index, unsafe) in unsafeNames.withIndex()) {
            receiveFrame(stream, 3, fileOffer(3 + index, 1, unsafe))
            assertEquals(TransferStatus.Ready, exchange.state.value.status)
            assertNull(exchange.state.value.offer)
        }

        stream.frame(8)
        receiveFrame(stream, 1, "after".encodeToByteArray())
        assertEquals(TransferStatus.Ready, exchange.state.value.status)
        assertEquals("after", (exchange.state.value.offer as ClipboardOffer.Text).value)
        assertTrue(stream.sent.sent.isEmpty())
        assertEquals(1, stream.opens)
        serving.cancelAndJoin()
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
            listOf(
                1 to TextLimit + 1,
                2 to PngLimit + 1,
                3 to 8,
                3 to 264,
                5 to FileLimit,
                6 to 4,
            )) {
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
            assertTrue(error is IllegalStateException)
            assertTrue(wire.sent.isEmpty())
        }
        for ((body, expectedType) in
            listOf(
                fileOffer(1, FileLimit + 1, "ok.txt") to IllegalArgumentException::class.java,
                fileOffer(2, -1, "ok.txt") to IllegalArgumentException::class.java,
                fileOffer(3, 1, byteArrayOf(-1)) to CharacterCodingException::class.java,
            )) {
            val channel = Stream()
            var error: Throwable? = null
            val serving = launch {
                error = runCatching { ClipboardExchange { true }.serve(channel) }.exceptionOrNull()
            }
            channel.frame(9)
            receiveFrame(channel, 3, body)
            assertTrue(serving.isCompleted)
            serving.join()
            assertTrue(expectedType.isInstance(error))
            assertTrue(channel.sent.sent.isEmpty())
        }
    }

    @Test
    fun silentInitialHelloAndRetryExpireToUnavailableAndCanRecover() = runTest {
        val control = MutableStateFlow<Any?>(Any())
        val serving = launch { clipboard.run(stream, control) }
        runCurrent()
        assertEquals(1, stream.opens)
        assertEquals(1, stream.active)
        assertNull(clipboard.exchange.value)
        advanceTimeBy(19_999)
        runCurrent()
        assertNull(clipboard.exchange.value)
        assertEquals(1, stream.active)
        advanceTimeBy(1)
        runCurrent()
        val failed = checkNotNull(clipboard.exchange.value)
        assertEquals(TransferStatus.Unavailable, failed.state.value.status)
        assertEquals(0, stream.active)

        runStep { clipboard.reset() }
        val retrying = checkNotNull(clipboard.exchange.value)
        assertTrue(retrying !== failed)
        assertEquals(TransferStatus.Waiting, retrying.state.value.status)
        assertEquals(2, stream.opens)
        assertEquals(1, stream.active)
        advanceTimeBy(20_001)
        assertSame(retrying, clipboard.exchange.value)
        assertEquals(TransferStatus.Unavailable, retrying.state.value.status)
        assertEquals(0, stream.active)

        runStep { clipboard.reset() }
        assertEquals(TransferStatus.Waiting, clipboard.exchange.value?.state?.value?.status)
        receiveFrame(stream, 11)
        assertEquals(TransferStatus.Ready, clipboard.exchange.value?.state?.value?.status)
        assertEquals(3, stream.opens)
        assertEquals(1, stream.active)
        serving.cancelAndJoin()
        assertNull(clipboard.exchange.value)
        assertEquals(0, stream.active)
    }

    @Test
    fun lossOfControlAndExplicitUnsupportedDoNotSurfaceUnavailableOnHelloWait() = runTest {
        val control = MutableStateFlow<Any?>(Any())
        val serving = launch { clipboard.run(stream, control) }
        runCurrent()
        assertEquals(1, stream.opens)
        assertEquals(1, stream.active)
        assertNull(clipboard.exchange.value)
        advanceTimeBy(10_000)
        runCurrent()
        runStep { control.value = null }
        assertNull(clipboard.exchange.value)
        assertEquals(0, stream.active)
        advanceTimeBy(60_000)
        runCurrent()
        assertNull(clipboard.exchange.value)
        assertEquals(1, stream.opens)

        runStep { control.value = Any() }
        advanceTimeBy(20_001)
        assertEquals(TransferStatus.Unavailable, clipboard.exchange.value?.state?.value?.status)
        runStep { clipboard.reset() }
        assertEquals(TransferStatus.Waiting, clipboard.exchange.value?.state?.value?.status)
        assertEquals(3, stream.opens)
        assertEquals(1, stream.active)
        advanceTimeBy(10_000)
        runCurrent()
        runStep { control.value = null }
        assertNull(clipboard.exchange.value)
        assertEquals(0, stream.active)
        advanceTimeBy(60_000)
        runCurrent()
        assertNull(clipboard.exchange.value)
        assertEquals(3, stream.opens)

        runStep { control.value = Any() }
        advanceTimeBy(20_001)
        assertEquals(TransferStatus.Unavailable, clipboard.exchange.value?.state?.value?.status)
        runStep { clipboard.reset() }
        assertEquals(TransferStatus.Waiting, clipboard.exchange.value?.state?.value?.status)
        receiveFrame(stream, 12)
        assertNull(clipboard.exchange.value)
        assertEquals(0, stream.active)
        advanceTimeBy(60_000)
        runCurrent()
        assertNull(clipboard.exchange.value)
        assertEquals(5, stream.opens)
        serving.cancelAndJoin()
    }

    @Test
    fun healthyIdleAndLockedClipboardRemainUsablePastHelloDeadline() = runTest {
        val control = MutableStateFlow<Any?>(Any())
        val serving = launch { clipboard.run(stream, control) }
        receiveFrame(stream, 10)
        val exchange = checkNotNull(clipboard.exchange.value)
        assertEquals(TransferStatus.Waiting, exchange.state.value.status)
        advanceTimeBy(600_001)
        runCurrent()
        assertSame(exchange, clipboard.exchange.value)
        assertEquals(TransferStatus.Waiting, exchange.state.value.status)
        assertEquals(1, stream.opens)
        assertEquals(1, stream.active)

        receiveFrame(stream, 11)
        assertEquals(TransferStatus.Ready, exchange.state.value.status)
        advanceTimeBy(600_001)
        runCurrent()
        assertSame(exchange, clipboard.exchange.value)
        assertEquals(TransferStatus.Ready, exchange.state.value.status)
        receiveFrame(stream, 1, "after-idle".encodeToByteArray())
        assertEquals("after-idle", (exchange.state.value.offer as ClipboardOffer.Text).value)
        runStep { exchange.request(phone, exchange.state.value, receive = false) }
        assertEquals(TransferStatus.Busy, exchange.state.value.status)
        receiveFrame(stream, 6, ByteArray(4))
        assertEquals(TransferStatus.Sent, exchange.state.value.status)
        assertEquals(1, stream.opens)
        assertEquals(1, stream.active)
        serving.cancelAndJoin()
        assertEquals(0, stream.active)
    }

    @Test
    fun lockDuringUploadOrFileRequestStaysDisabledUntilUnlock() = runTest {
        val control = MutableStateFlow<Any?>(Any())
        val serving = launch { clipboard.run(stream, control) }
        receiveFrame(stream, 11)
        val exchange = checkNotNull(clipboard.exchange.value)
        assertEquals(TransferStatus.Ready, exchange.state.value.status)

        runStep { exchange.request(phone, exchange.state.value, receive = false) }
        val upload = byteArrayOf(1, 0, 0, 0, 5) + "hello".encodeToByteArray()
        assertArrayEquals(upload, stream.sent.sent)
        receiveFrame(stream, 10)
        assertEquals(TransferStatus.Busy, exchange.state.value.status)
        assertFalse(exchange.state.value.canTransfer)
        receiveFrame(stream, 7)
        assertEquals(TransferStatus.Waiting, exchange.state.value.status)
        assertFalse(exchange.state.value.canTransfer)
        assertNull(exchange.state.value.offer)
        assertSame(exchange, clipboard.exchange.value)
        assertEquals(1, stream.opens)
        receiveFrame(stream, 11)
        assertEquals(TransferStatus.Ready, exchange.state.value.status)
        assertTrue(exchange.state.value.canTransfer)
        assertArrayEquals(upload, stream.sent.sent)

        receiveFrame(stream, 3, fileOffer(7, 2, "a.txt"))
        runStep { exchange.request(phone, exchange.state.value, receive = true) }
        val fileRequest = byteArrayOf(4, 0, 0, 0, 4, 0, 0, 0, 7)
        assertArrayEquals(upload + fileRequest, stream.sent.sent)
        receiveFrame(stream, 10)
        assertFalse(exchange.state.value.canTransfer)
        receiveFrame(stream, 7)
        assertEquals(TransferStatus.Waiting, exchange.state.value.status)
        assertFalse(exchange.state.value.canTransfer)
        assertNull(exchange.state.value.offer)
        assertNull(phone.received)
        receiveFrame(stream, 11)
        assertEquals(TransferStatus.Ready, exchange.state.value.status)
        assertTrue(exchange.state.value.canTransfer)
        assertNull(exchange.state.value.offer)
        assertArrayEquals(upload + fileRequest, stream.sent.sent)

        runStep { exchange.request(phone, exchange.state.value, receive = false) }
        stream.frame(10)
        stream.frame(11)
        receiveFrame(stream, 6, ByteArray(4))
        assertEquals(TransferStatus.Sent, exchange.state.value.status)
        assertTrue(exchange.state.value.canTransfer)

        receiveFrame(stream, 3, fileOffer(8, 2, "b.txt"))
        runStep { exchange.request(phone, exchange.state.value, receive = true) }
        stream.frame(10)
        stream.frame(11)
        receiveFrame(stream, 7)
        assertEquals(TransferStatus.Failed, exchange.state.value.status)
        assertTrue(exchange.state.value.canTransfer)
        assertNull(exchange.state.value.offer)
        assertNull(phone.received)
        assertEquals(1, stream.opens)
        serving.cancelAndJoin()
    }

    @Test
    fun hostOfferChangesDuringFileRequestRetainLatestOfferWithoutCopyingStaleBytes() = runTest {
        val control = MutableStateFlow<Any?>(Any())
        val serving = launch { clipboard.run(stream, control) }
        receiveFrame(stream, 11)
        val exchange = checkNotNull(clipboard.exchange.value)

        receiveFrame(stream, 3, fileOffer(7, 2, "a.txt"))
        runStep { exchange.request(phone, exchange.state.value, receive = true) }
        val firstRequest = byteArrayOf(4, 0, 0, 0, 4, 0, 0, 0, 7)
        assertArrayEquals(firstRequest, stream.sent.sent)
        stream.frame(8)
        receiveFrame(stream, 1, "new".encodeToByteArray())
        assertEquals(TransferStatus.Busy, exchange.state.value.status)
        assertNull(phone.received)
        receiveFrame(stream, 7)
        assertEquals(TransferStatus.Ready, exchange.state.value.status)
        assertTrue(exchange.state.value.canTransfer)
        assertEquals("new", (exchange.state.value.offer as ClipboardOffer.Text).value)
        assertNull(phone.received)
        assertArrayEquals(firstRequest, stream.sent.sent)
        runStep { exchange.request(phone, exchange.state.value, receive = true) }
        assertEquals(TransferStatus.Copied, exchange.state.value.status)
        assertArrayEquals("new".encodeToByteArray(), phone.received)

        phone.received = null
        receiveFrame(stream, 3, fileOffer(8, 2, "old.txt"))
        runStep { exchange.request(phone, exchange.state.value, receive = true) }
        stream.frame(8)
        stream.frame(3, fileOffer(9, 3, "b.txt"))
        receiveFrame(stream, 7)
        assertEquals(TransferStatus.Ready, exchange.state.value.status)
        val replacement = exchange.state.value.offer as ClipboardOffer.File
        assertEquals(9, replacement.id)
        assertEquals("b.txt", replacement.name)
        assertNull(phone.received)
        runStep { exchange.request(phone, exchange.state.value, receive = true) }
        receiveFrame(stream, 5, byteArrayOf(4, 5, 6))
        assertEquals(TransferStatus.Copied, exchange.state.value.status)
        assertArrayEquals(byteArrayOf(4, 5, 6), phone.received)

        receiveFrame(stream, 3, fileOffer(10, 2, "c.txt"))
        runStep { exchange.request(phone, exchange.state.value, receive = true) }
        stream.frame(8)
        stream.frame(1, "stale".encodeToByteArray())
        stream.frame(8)
        receiveFrame(stream, 7)
        assertEquals(TransferStatus.Failed, exchange.state.value.status)
        assertNull(exchange.state.value.offer)

        receiveFrame(stream, 3, fileOffer(11, 2, "d.txt"))
        runStep { exchange.request(phone, exchange.state.value, receive = true) }
        stream.frame(8)
        stream.frame(1, "before-lock".encodeToByteArray())
        stream.frame(10)
        receiveFrame(stream, 7)
        assertEquals(TransferStatus.Waiting, exchange.state.value.status)
        assertFalse(exchange.state.value.canTransfer)
        assertNull(exchange.state.value.offer)
        receiveFrame(stream, 11)
        assertEquals(TransferStatus.Ready, exchange.state.value.status)
        assertNull(exchange.state.value.offer)
        assertEquals(1, stream.opens)
        serving.cancelAndJoin()
    }

    @Test
    fun inFlightHostChangesKeepDeadlinesFailClosedChecksAndControlCancellation() = runTest {
        for (preceding in listOf(listOf(8), listOf(10), listOf(10, 11))) {
            val staleStream = Stream()
            val stalePhone = Phone()
            val exchange = ClipboardExchange { true }
            val serving = launch {
                val failure = runCatching { exchange.serve(staleStream) }.exceptionOrNull()
                assertTrue(failure is IllegalStateException)
                exchange.unavailable()
            }
            staleStream.frame(11)
            receiveFrame(staleStream, 3, fileOffer(7, 2, "a.txt"))
            runStep { exchange.request(stalePhone, exchange.state.value, receive = true) }
            for (kind in preceding) {
                staleStream.frame(kind)
            }
            receiveFrame(staleStream, 5, byteArrayOf(1, 2))
            serving.join()
            assertEquals(TransferStatus.Unavailable, exchange.state.value.status)
            assertNull(stalePhone.received)
        }

        val invalidUploadFrames =
            listOf(
                listOf(10 to byteArrayOf(), 6 to ByteArray(4)),
                listOf(10 to byteArrayOf(), 8 to byteArrayOf()),
                listOf(10 to byteArrayOf(), 1 to "x".encodeToByteArray()),
            )
        for (frames in invalidUploadFrames) {
            val badStream = Stream()
            val exchange = ClipboardExchange { true }
            val serving = launch {
                val failure = runCatching { exchange.serve(badStream) }.exceptionOrNull()
                assertTrue(failure is IllegalStateException)
                exchange.unavailable()
            }
            receiveFrame(badStream, 11)
            runStep { exchange.request(Phone(), exchange.state.value, receive = false) }
            for ((kind, body) in frames) {
                badStream.frame(kind, body)
            }
            runCurrent()
            serving.join()
            assertEquals(TransferStatus.Unavailable, exchange.state.value.status)
        }

        for ((kind, length) in listOf(10 to 1, 1 to TextLimit + 1, 6 to 4)) {
            val badStream = Stream()
            val exchange = ClipboardExchange { true }
            val serving = launch {
                val failure = runCatching { exchange.serve(badStream) }.exceptionOrNull()
                assertTrue(failure is IllegalStateException)
                exchange.unavailable()
            }
            badStream.frame(11)
            receiveFrame(badStream, 3, fileOffer(7, 2, "a.txt"))
            runStep { exchange.request(Phone(), exchange.state.value, receive = true) }
            val header = ByteBuffer.allocate(5).put(kind.toByte()).putInt(length).array()
            runStep { badStream.packets.trySend(header) }
            serving.join()
            assertEquals(TransferStatus.Unavailable, exchange.state.value.status)
        }

        val timeoutStream = Stream()
        val timeoutExchange = ClipboardExchange { true }
        val timeoutJob = launch {
            val failure = runCatching { timeoutExchange.serve(timeoutStream) }.exceptionOrNull()
            assertTrue(failure is SessionException)
            timeoutExchange.unavailable()
        }
        timeoutStream.frame(11)
        receiveFrame(timeoutStream, 3, fileOffer(7, 2, "a.txt"))
        runStep { timeoutExchange.request(Phone(), timeoutExchange.state.value, receive = true) }
        advanceTimeBy(60_000)
        timeoutStream.frame(8)
        receiveFrame(timeoutStream, 1, "new".encodeToByteArray())
        assertEquals(TransferStatus.Busy, timeoutExchange.state.value.status)
        advanceTimeBy(60_001)
        timeoutJob.join()
        assertEquals(TransferStatus.Unavailable, timeoutExchange.state.value.status)
        assertEquals(9, timeoutStream.sent.sent.size)

        val control = MutableStateFlow<Any?>(Any())
        val cancelStream = Stream()
        val cancelPhone = Phone()
        val cancelJob = launch { clipboard.run(cancelStream, control) }
        cancelStream.frame(11)
        receiveFrame(cancelStream, 3, fileOffer(7, 2, "a.txt"))
        val active = checkNotNull(clipboard.exchange.value)
        runStep { active.request(cancelPhone, active.state.value, receive = true) }
        cancelStream.frame(8)
        receiveFrame(cancelStream, 1, "new".encodeToByteArray())
        assertEquals(TransferStatus.Busy, active.state.value.status)
        runStep { control.value = null }
        assertNull(clipboard.exchange.value)
        assertNull(cancelPhone.received)
        cancelJob.cancelAndJoin()
    }
}
