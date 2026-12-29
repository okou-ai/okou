package ai.okou.android

import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.settings.*
import ai.okou.android.state.*
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.*
import org.junit.Test

internal class WorkspaceNavigationRoutesTest {
    private val rev1 = "rev-1".encodeUtf8()
    private val rev2 = "rev-2".encodeUtf8()
    private val linkOrigin = ArtifactDocumentChatOrigin("art-1", rev1, "link:chat")

    @Test
    fun wideLayoutUsesTheWindowWidthAndMinimumHeight() {
        assertEquals(null, workspaceListPaneWidth(839, 900))
        assertEquals(null, workspaceListPaneWidth(1100, 479))
        assertEquals(320, workspaceListPaneWidth(840, 480))
        assertEquals(320, workspaceListPaneWidth(1099, 900))
        assertEquals(344, workspaceListPaneWidth(1100, 480))
    }

    @Test
    fun artifactChatReturnCompletesNormallyWithUnavailableAndRecreationFallback() {
        val state = ArtifactChatReturnState()

        assertFalse(state.completeReturn(null))
        assertNull(state.pending)

        assertTrue(state.completeReturn(linkOrigin))
        val expected = ArtifactChatReturn("art-1", revision = rev1, openingFocus = "link:chat")
        assertEquals(expected, state.pending)

        assertTrue(state.completeReturn(linkOrigin, chatUnavailable = true))
        val expectedValue =
            ArtifactChatReturn("art-1", rev1, openingFocus = "link:chat", chatUnavailable = true)
        assertEquals(expectedValue, state.pending)

        assertFalse(
            state.completeReturn(null, chatUnavailable = false, fallbackArtifactId = "art-1"),
        )
        assertNull(state.pending)

        assertTrue(state.completeReturn(null, chatUnavailable = true, fallbackArtifactId = "art-1"))
        assertEquals(ArtifactChatReturn("art-1", chatUnavailable = true), state.pending)

        state.clearPending()
        assertNull(state.pending)
    }

    @Test
    fun channelReconcileAndSelectionClearStaleReturnsWhilePreservingMatchingRevision() {
        val state = ArtifactChatReturnState()

        state.completeReturn(linkOrigin)

        // Same artifact and matching revision stay pending.
        state.onArtifactSelected("art-1")
        state.reconcile("art-1", rev1, hasContent = true, unavailable = false)
        assertEquals("link:chat", state.pending?.openingFocus)

        // Content with a different revision invalidates focus return.
        state.reconcile("art-1", rev2, hasContent = true, unavailable = false)
        assertNull(state.pending)

        // Unavailable artifact clears pending return.
        state.completeReturn(linkOrigin)
        state.reconcile("art-1", null, hasContent = false, unavailable = true)
        assertNull(state.pending)

        // Opening an overlay or switching to another artifact clears pending return.
        state.completeReturn(linkOrigin)
        state.clearOnOverlayOpen()
        assertNull(state.pending)

        state.completeReturn(linkOrigin)
        state.onArtifactSelected("art-2")
        assertNull(state.pending)
    }

    @Test
    fun anOldCallbackCannotClearANewReturnToTheSameRow() {
        val returnFocus = DirectoryReturnFocus().apply { returningFrom("row") }
        val first = checkNotNull(returnFocus.pending)
        returnFocus.returningFrom("row")
        val latest = checkNotNull(returnFocus.pending)

        returnFocus.finish(first)

        assertSame(latest, returnFocus.pending)
    }

    @Test
    fun returnInboxAssignsDistinctEventIdsAndConsumesExactlyOnce() {
        val validAttempt = "11111111-2222-4333-8444-555555555555"
        val inbox = ConnectorAuthorizationReturnInbox()
        val first = inbox.submit(validAttempt)
        val second = inbox.submit(validAttempt)
        assertNotEquals(first.id, second.id)
        assertNull(inbox.consume(first.id))
        assertEquals(second, inbox.consume(second.id))
        assertNull(inbox.pending.value)
        assertFalse(inbox.consume(second.id) != null)
    }
}
