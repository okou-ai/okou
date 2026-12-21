package ai.okou.android.remotedevices

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class TerminalSessionTest {
    private val empty = json("""{"type":"list","ids":[]}""")
    private val shells =
        json("""{"type":"list","ids":["first","second"],"titles":{"second":"build"}}""")
    private val snapshot = json("""{"type":"snapshot","id":"second","cols":80,"rows":24}""")
    private val control = json("""{"type":"control","control":true}""")
    private val watch = json("""{"type":"control","control":false}""")

    private suspend fun TerminalSession.next() =
        WireFixture().let {
            writeNext(it)
            if (it.sent.isEmpty()) null else WireFixture(it.sent).readFrame()
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun idlePickerAcceptsPushedShellAfterHandshakeDeadline() = runTest {
        val incoming = Channel<ByteArray>()
        val outgoing = Channel<ByteArray>(Channel.UNLIMITED)
        val stream =
            object : ComputerStream {
                override suspend fun read(size: Int) =
                    incoming.receive().also { require(it.size == size) }

                override suspend fun write(bytes: ByteArray) = outgoing.send(bytes)
            }
        suspend fun push(list: JsonObject) {
            val frame = WireFixture().apply { writeFrame(list) }.sent
            incoming.send(frame.copyOfRange(0, 4))
            incoming.send(frame.copyOfRange(4, frame.size))
        }
        val session = TerminalSession()
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val job = launch { session.run(stream, ComputerWelcome("test", false)) }
        try {
            assertEquals("list", WireFixture(outgoing.receive()).readFrame().string("type"))
            push(shells)
            session.state.first { it.choosing }
            advanceTimeBy(30_000)
            push(json("""{"type":"list","ids":["second","new"]}"""))
            session.state.first { it.shells?.lastOrNull()?.id == "new" }
            session.attach("new")
            assertEquals(
                json("""{"type":"attach","id":"new"}"""),
                WireFixture(outgoing.receive()).readFrame(),
            )
        } finally {
            job.cancelAndJoin()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun onlyFirstEntryCreatesWhenEmptyAndNeverReplaysUncertainCreate() = runTest {
        val history = TerminalHistory()
        val session = TerminalSession(history)
        session.receive(empty)
        assertEquals("create", session.next()?.string("type"))
        session.receive(json("""{"type":"unavailable"}"""))
        assertEquals("list", session.next()?.string("type"))
        session.receive(empty)
        assertFalse(session.state.value.pending)
        assertTrue(session.state.value.unavailable)
        val reconnected = TerminalSession(history)
        reconnected.receive(empty)
        assertFalse(reconnected.state.value.pending)
        reconnected.receive(shells)
        assertEquals("build", reconnected.state.value.shells?.last()?.title)
    }

    @Test
    fun explicitSelectionForMultipleShellsAndReattachPreviousOnReconnect() = runTest {
        val history = TerminalHistory()
        val selection = TerminalSession(history)
        selection.receive(shells)
        assertFalse(selection.state.value.pending)
        selection.attach("first")
        assertEquals(json("""{"type":"attach","id":"first"}"""), selection.next())
        selection.receive(json("""{"type":"snapshot","id":"first","cols":80,"rows":24}"""))
        selection.receive(control)
        selection.input(checkNotNull(selection.state.value.screen), "old input")
        // Reconnect before a UI frame has observed the snapshot.
        val reconnect = TerminalSession(history)
        reconnect.receive(shells)
        assertEquals(json("""{"type":"attach","id":"first"}"""), reconnect.next())
        assertNull(reconnect.state.value.inputOwner)
        val missing = TerminalSession(history)
        missing.receive(json("""{"type":"list","ids":["second"]}"""))
        assertTrue(missing.state.value.choosing)
    }

    @Test
    fun refreshKeepsExistingShellsInPlaceAndUpdatesTitlesAndMembership() = runTest {
        val session = TerminalSession()
        session.receive(shells)
        session.attach("second")
        assertEquals("attach", session.next()?.string("type"))
        session.receive(snapshot)
        assertEquals("list", session.next()?.string("type"))
        session.receive(control)

        // A newly created shell's UUID can sort before both existing shells.
        session.receive(
            json("""{"type":"list","ids":["added","first","second"],"titles":{"added":"logs"}}"""),
        )
        assertEquals(
            listOf(Shell("first", null), Shell("second", null), Shell("added", "logs")),
            session.state.value.shells,
        )
        session.receive(
            json("""{"type":"list","ids":["added","second"],"titles":{"second":"deploy"}}"""),
        )
        assertEquals(
            listOf(Shell("second", "deploy"), Shell("added", null)),
            session.state.value.shells,
        )
        session.end(checkNotNull(session.state.value.screen).id)
        assertEquals(json("""{"type":"end","id":"second"}"""), session.next())
    }

    @Test
    fun watcherCannotWriteAndQueuedInputExpiresWhenControlMoves() = runTest {
        val session = TerminalSession()
        session.receive(json("""{"type":"list","ids":["second"]}"""))
        assertEquals("attach", session.next()?.string("type"))
        session.receive(snapshot)
        assertEquals("list", session.next()?.string("type"))
        val screen = checkNotNull(session.state.value.screen)
        session.receive(watch)
        session.input(screen, "ignored")
        session.resize(screen, 50, 120)
        session.take()
        assertEquals(json("""{"type":"take","id":"second"}"""), session.next())
        session.receive(control)
        session.input(screen, "stale")
        session.receive(watch)
        session.receive(control)
        assertNull(session.next())
        session.input(screen, "ls\r")
        assertEquals(json("""{"type":"input","id":"second","data":"ls\r"}"""), session.next())
        session.resize(screen, 500, 800)
        assertEquals(
            json("""{"type":"resize","id":"second","rows":160,"cols":400}"""),
            session.next(),
        )
        session.receive(snapshot)
        session.receive(control)
        session.input(screen, "old emulator")
        session.end("old")
        session.end("second")
        assertEquals(json("""{"type":"end","id":"second"}"""), session.next())
        session.receive(json("""{"type":"ended","id":"second"}"""))
        assertNull(session.state.value.screen)
        assertNull(session.state.value.control)
    }

    @Test
    fun acceptedInputPrecedesSwitchButNewInputWaitsForControl() = runTest {
        val session = TerminalSession()
        session.receive(shells)
        session.attach("second")
        assertEquals("attach", session.next()?.string("type"))
        session.receive(snapshot)
        assertEquals("list", session.next()?.string("type"))
        session.receive(shells)
        session.receive(control)
        val screen = checkNotNull(session.state.value.screen)

        // The writer has not drained the last keystroke when the user picks another shell.
        session.input(screen, "\r")
        session.attach("first")
        assertNull(session.state.value.inputOwner)
        session.input(screen, "late")
        assertEquals(json("""{"type":"input","id":"second","data":"\r"}"""), session.next())
        assertEquals(json("""{"type":"attach","id":"first"}"""), session.next())
        session.receive(json("""{"type":"snapshot","id":"first","cols":80,"rows":24}"""))
        assertEquals("list", session.next()?.string("type"))
    }

    @Test
    fun previousShellExitingDoesNotCancelAnAttachOrCreateInFlight() = runTest {
        for (action in listOf("attach", "create")) {
            val session = TerminalSession()
            session.receive(snapshot)
            assertEquals("list", session.next()?.string("type"))
            session.receive(shells)
            session.receive(control)
            if (action == "attach") session.attach("first") else session.create()
            assertEquals(action, session.next()?.string("type"))

            session.receive(json("""{"type":"detached"}"""))
            assertNull(session.state.value.screen)
            assertNull(session.state.value.control)
            assertTrue(session.state.value.pending)
            session.create()
            assertEquals("list", session.next()?.string("type"))
            session.receive(json("""{"type":"snapshot","id":"first","cols":80,"rows":24}"""))
            session.receive(control)
            assertFalse(session.state.value.pending)
            session.input(checkNotNull(session.state.value.screen), "x")
            assertEquals("input", session.next()?.string("type"))
        }
    }

    @Test
    fun keyboardDismissalRestoresOriginalGridBeforeTheFirstResizeIsAcknowledged() = runTest {
        val session = TerminalSession()
        session.receive(snapshot)
        assertEquals("list", session.next()?.string("type"))
        session.receive(control)
        val screen = checkNotNull(session.state.value.screen)

        session.resize(screen, 12, 80)
        assertEquals(
            json("""{"type":"resize","id":"second","rows":12,"cols":80}"""),
            session.next(),
        )
        session.resize(screen, 24, 80)
        session.receive(json("""{"type":"size","rows":12,"cols":80}"""))
        session.resize(screen, 24, 80)
        session.input(screen, "x")
        assertEquals(
            json("""{"type":"resize","id":"second","rows":24,"cols":80}"""),
            session.next(),
        )
        assertEquals("input", session.next()?.string("type"))

        session.receive(watch)
        session.receive(control)
        session.resize(screen, 24, 80)
        session.input(screen, "y")
        assertEquals(
            json("""{"type":"resize","id":"second","rows":24,"cols":80}"""),
            session.next(),
        )
        assertEquals("input", session.next()?.string("type"))
    }

    @Test
    fun sizeBoundsAndLargeUnicodePastePreserveCommandAndFrameBoundaries() = runTest {
        val session = TerminalSession()
        session.receive(snapshot)
        assertEquals("list", session.next()?.string("type"))
        session.receive(control)
        val data = "\u0001".repeat(8191) + "😀\r"
        session.input(checkNotNull(session.state.value.screen), data)
        assertEquals(
            data,
            checkNotNull(session.next()).string("data") +
                checkNotNull(session.next()).string("data"),
        )
        assertTrue(
            runCatching { session.receive(json("""{"type":"size","cols":400,"rows":161}""")) }
                .isFailure,
        )
        session.receive(json("""{"type":"detached"}"""))
        assertNull(session.state.value.screen)
        assertFalse(session.state.value.pending)
    }
}
