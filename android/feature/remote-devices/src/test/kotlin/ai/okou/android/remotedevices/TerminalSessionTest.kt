package ai.okou.android.remotedevices

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal class TerminalSessionTest {
    private val empty = json("""{"type":"list","ids":[]}""")
    private val shells =
        json("""{"type":"list","ids":["first","second"],"titles":{"second":"build"}}""")
    private val snapshot = json("""{"type":"snapshot","id":"second","cols":80,"rows":24}""")
    private val control = json("""{"type":"control","control":true}""")
    private val watch = json("""{"type":"control","control":false}""")

    private suspend fun TerminalSession.assertNext(expected: String) =
        assertEquals(json(expected), next())

    private suspend fun TerminalSession.next() =
        WireFixture().let {
            writeNext(it)
            if (it.sent.isEmpty()) null else WireFixture(it.sent).readFrame()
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
        session.assertNext("""{"type":"take","id":"second"}""")
        session.receive(control)
        session.input(screen, "stale")
        session.receive(watch)
        session.receive(control)
        assertNull(session.next())
        session.input(screen, "ls\r")
        session.assertNext("""{"type":"input","id":"second","data":"ls\r"}""")
        session.resize(screen, 500, 800)
        session.assertNext("""{"type":"resize","id":"second","rows":160,"cols":400}""")
        session.receive(snapshot)
        session.receive(control)
        session.input(screen, "old emulator")
        session.end("old")
        session.end("second")
        session.assertNext("""{"type":"end","id":"second"}""")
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
        session.assertNext("""{"type":"input","id":"second","data":"\r"}""")
        session.assertNext("""{"type":"attach","id":"first"}""")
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
    fun sizeBoundsAndLargeUnicodePastePreserveCommandAndFrameBoundaries() = runTest {
        val session = TerminalSession()
        session.receive(snapshot)
        assertEquals("list", session.next()?.string("type"))
        session.receive(control)
        val data = "\u0001".repeat(8191) + "😀\r"
        session.input(checkNotNull(session.state.value.screen), data)
        val actual =
            checkNotNull(session.next()).string("data") +
                checkNotNull(session.next()).string("data")
        assertEquals(data, actual)
        assertTrue(
            runCatching { session.receive(json("""{"type":"size","cols":400,"rows":161}""")) }
                .isFailure,
        )
        session.receive(json("""{"type":"detached"}"""))
        assertNull(session.state.value.screen)
        assertFalse(session.state.value.pending)
    }
}
