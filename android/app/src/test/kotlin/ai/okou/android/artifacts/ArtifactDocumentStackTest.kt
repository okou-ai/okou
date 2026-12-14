package ai.okou.android.artifacts

import ai.okou.android.chat.ConversationCodeTarget
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ArtifactDocumentStackTest {
    private val rev1 = "rev-1".encodeUtf8()
    private val rev2 = "rev-2".encodeUtf8()

    private fun documentVisit(id: String): ArtifactPreviewVisit =
        ArtifactPreviewVisit(
            null,
            listOf(
                ArtifactPreviewEntry(id, id, item = ArtifactItem(id, id, ArtifactKind.File, null)),
            ),
            0,
        )

    private fun imageVisit(id: String): ArtifactPreviewVisit =
        ArtifactPreviewVisit(null, listOf(ArtifactPreviewEntry(id, "Image", item = null)), 0)

    private fun documentLayer(
        opener: String,
        target: String,
        revision: okio.ByteString = rev1,
    ): ArtifactDocumentLayer.Visit =
        ArtifactDocumentLayer.Visit(
            openerArtifactId = opener,
            openerRevision = revision,
            openingFocus = "link:$target",
            visit = documentVisit(target),
            initiallyExpanded = false,
        )

    private fun fullCodeLayer(
        opener: String,
        revision: okio.ByteString = rev1,
    ): ArtifactDocumentLayer.FullCode =
        ArtifactDocumentLayer.FullCode(
            openerArtifactId = opener,
            openerRevision = revision,
            openingFocus = "code",
            target = ConversationCodeTarget(opener, 0, "0"),
            previewOffsetPx = 42,
            initiallyExpanded = false,
        )

    @Test
    fun capsNestedDocumentsAtMaximumDepthWhileAllowingLeafViewers() {
        val stack = ArtifactDocumentStack()
        for (depth in 0 until MaxArtifactDocumentDepth) {
            assertTrue(stack.push(depth, documentLayer("doc-$depth", "doc-${depth + 1}")))
        }
        assertEquals(MaxArtifactDocumentDepth, stack.layers.size)
        // Another nested document at depth 16 is rejected.
        assertFalse(
            stack.push(
                MaxArtifactDocumentDepth,
                documentLayer("doc-$MaxArtifactDocumentDepth", "doc-overflow"),
            ),
        )
        // Leaf image gallery and full-code reader are still permitted at depth 16.
        val leafImage =
            ArtifactDocumentLayer.Visit(
                openerArtifactId = "doc-$MaxArtifactDocumentDepth",
                openerRevision = rev1,
                openingFocus = "img",
                visit = imageVisit("img-1"),
                initiallyExpanded = false,
            )
        assertTrue(stack.push(MaxArtifactDocumentDepth, leafImage))
        assertEquals(MaxArtifactDocumentDepth + 1, stack.layers.size)
        assertNotNull(stack.pop())

        assertTrue(
            stack.push(
                MaxArtifactDocumentDepth,
                fullCodeLayer("doc-$MaxArtifactDocumentDepth"),
            ),
        )
        assertEquals(MaxArtifactDocumentDepth + 1, stack.layers.size)
    }

    @Test
    fun reconcileTruncatesAtFirstInvalidatedAncestorAndClearsPendingState() {
        val stack = ArtifactDocumentStack()
        assertTrue(stack.push(0, documentLayer("doc-0", "doc-1")))
        assertTrue(stack.push(1, documentLayer("doc-1", "doc-2")))
        assertTrue(stack.push(2, fullCodeLayer("doc-2")))
        assertTrue(stack.openChat(3, "doc-2", rev1, "chat-link"))
        assertTrue(stack.reportChatUnavailable())

        // doc-1 revision changed: layers from depth 1 onward (doc-2 visit + FullCode) are dropped.
        val removed =
            stack.reconcile(
                artifactId = "doc-1",
                markdownRevision = rev2,
                hasContent = true,
                unavailable = false,
            )
        assertEquals(2, removed.size)
        assertEquals(1, stack.layers.size)
        assertEquals("doc-0", stack.layers.single().openerArtifactId)
        assertNull(stack.pendingReturn)
        assertNull(stack.pendingCodeReturn)
        assertNull(stack.unavailableChat)
    }

    @Test
    fun reconcilePreservesReturnAndCodeReturnOnSameRevisionRefresh() {
        val stack = ArtifactDocumentStack()
        assertTrue(stack.push(0, fullCodeLayer("doc-0", rev1)))
        assertNotNull(stack.pop())
        val codeReturn = stack.pendingCodeReturn
        assertNotNull(codeReturn)

        val removed =
            stack.reconcile(
                artifactId = "doc-0",
                markdownRevision = rev1,
                hasContent = true,
                unavailable = false,
            )
        assertTrue(removed.isEmpty())
        assertEquals(codeReturn, stack.pendingCodeReturn)

        // Now revision changes -> pendingCodeReturn is cleared.
        stack.reconcile(
            artifactId = "doc-0",
            markdownRevision = rev2,
            hasContent = true,
            unavailable = false,
        )
        assertNull(stack.pendingCodeReturn)
    }

    @Test
    fun popRestoresExpectedReturnKindAndClearsUnavailableChat() {
        val stack = ArtifactDocumentStack()
        assertTrue(stack.push(0, documentLayer("doc-0", "doc-1")))
        assertTrue(stack.push(1, fullCodeLayer("doc-1", rev1)))
        assertTrue(stack.openChat(2, "doc-1", rev1, "chat"))
        assertTrue(stack.reportChatUnavailable())

        val poppedCode = stack.pop()
        assertTrue(poppedCode is ArtifactDocumentLayer.FullCode)
        assertNull(stack.pendingReturn)
        assertNull(stack.unavailableChat)
        assertEquals(1, stack.pendingCodeReturn?.depth)
        assertEquals("doc-1", stack.pendingCodeReturn?.artifactId)
        assertEquals(rev1, stack.pendingCodeReturn?.revision)
        assertEquals(42, stack.pendingCodeReturn?.visit?.previewOffsetPx)

        val poppedVisit = stack.pop()
        assertTrue(poppedVisit is ArtifactDocumentLayer.Visit)
        assertNull(stack.pendingCodeReturn)
        assertEquals(0, stack.pendingReturn?.depth)
        assertEquals("doc-0", stack.pendingReturn?.artifactId)
        assertEquals("link:doc-1", stack.pendingReturn?.openingFocus)
    }

    @Test
    fun unavailableChatAppliesOnlyToMatchingDepthAndArtifact() {
        val stack = ArtifactDocumentStack()
        assertFalse(stack.reportChatUnavailable())

        assertTrue(stack.push(0, documentLayer("doc-0", "doc-1")))
        assertTrue(stack.openChat(1, "doc-1", rev1, "link-chat"))
        assertTrue(stack.reportChatUnavailable())
        assertEquals(ArtifactDocumentUnavailable(1, "doc-1"), stack.unavailableChat)

        stack.consumeChatUnavailable(0, "doc-1")
        assertNotNull(stack.unavailableChat)
        stack.consumeChatUnavailable(1, "doc-0")
        assertNotNull(stack.unavailableChat)
        stack.consumeChatUnavailable(1, "doc-1")
        assertNull(stack.unavailableChat)

        // Source button chat return works the same way.
        stack.openSourceChat(1, "doc-1")
        assertTrue(stack.pendingReturn?.fromSourceButton == true)
        assertTrue(stack.reportChatUnavailable())
        assertEquals(ArtifactDocumentUnavailable(1, "doc-1"), stack.unavailableChat)
    }

    @Test
    fun invalidateCutsMatchingOpenerAndClearsAffectedPendingStates() {
        val stack = ArtifactDocumentStack()
        assertTrue(stack.push(0, documentLayer("doc-0", "doc-1")))
        assertTrue(stack.push(1, documentLayer("doc-1", "doc-2")))
        assertTrue(stack.openChat(2, "doc-2", rev1, "chat"))
        assertTrue(stack.reportChatUnavailable())

        val removed = stack.invalidate(setOf("doc-1"))
        assertEquals(1, removed.size)
        assertEquals(1, stack.layers.size)
        assertNull(stack.pendingReturn)
        assertNull(stack.unavailableChat)
        assertTrue(stack.hasState)

        val cleared = stack.clear()
        assertEquals(1, cleared.size)
        assertFalse(stack.hasState)
    }

    @Test
    fun hasPendingReturnMatchesNonSourceAndCodeReturnsOnlyForTargetDepthAndArtifact() {
        val stack = ArtifactDocumentStack()
        assertFalse(stack.hasPendingReturn(0, "doc-0"))

        assertTrue(stack.push(0, documentLayer("doc-0", "doc-1")))
        assertNotNull(stack.pop())
        assertTrue(stack.hasPendingReturn(0, "doc-0"))
        assertFalse(stack.hasPendingReturn(1, "doc-0"))
        assertFalse(stack.hasPendingReturn(0, "doc-1"))
        stack.finishReturn(stack.pendingReturn)
        assertFalse(stack.hasPendingReturn(0, "doc-0"))

        assertTrue(stack.push(0, fullCodeLayer("doc-0")))
        assertNotNull(stack.pop())
        assertTrue(stack.hasPendingReturn(0, "doc-0"))
        assertFalse(stack.hasPendingReturn(1, "doc-0"))
        assertFalse(stack.hasPendingReturn(0, "doc-1"))
        stack.finishCodeReturn(0, checkNotNull(stack.pendingCodeReturn).visit)
        assertFalse(stack.hasPendingReturn(0, "doc-0"))

        stack.openSourceChat(0, "doc-0")
        assertFalse(stack.hasPendingReturn(0, "doc-0"))
    }

    @Test
    fun clearPendingForOtherArtifactClearsOnlyMismatchedArtifactsAtSameDepth() {
        val stack = ArtifactDocumentStack()
        assertTrue(stack.push(0, documentLayer("doc-0", "doc-1")))
        assertTrue(stack.openChat(1, "doc-1", rev1, "chat"))
        assertTrue(stack.reportChatUnavailable())

        stack.clearPendingForOtherArtifact(1, "doc-1")
        assertNotNull(stack.pendingReturn)
        assertNotNull(stack.unavailableChat)

        stack.clearPendingForOtherArtifact(0, "doc-2")
        assertNotNull(stack.pendingReturn)
        assertNotNull(stack.unavailableChat)

        stack.clearPendingForOtherArtifact(1, "doc-2")
        assertEquals(1, stack.layers.size)
        assertNull(stack.pendingReturn)
        assertNull(stack.unavailableChat)

        assertTrue(stack.push(1, fullCodeLayer("doc-1", rev1)))
        assertNotNull(stack.pop())
        assertNotNull(stack.pendingCodeReturn)

        stack.clearPendingForOtherArtifact(1, "doc-1")
        assertNotNull(stack.pendingCodeReturn)
        stack.clearPendingForOtherArtifact(0, "doc-2")
        assertNotNull(stack.pendingCodeReturn)
        stack.clearPendingForOtherArtifact(1, "doc-2")
        assertNull(stack.pendingCodeReturn)
        assertEquals(1, stack.layers.size)
    }
}
