package ai.okou.android

import ai.okou.android.artifacts.ArtifactChatReturn
import ai.okou.android.artifacts.ArtifactDocumentChatOrigin
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.WorkflowsMode
import ai.okou.android.state.WorkflowsRoute
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class WorkspaceNavigationRoutesTest {
    @Test
    fun deduplicateBackStackKeepsLatestOccurrenceAndPreservesResourcesKey() {
        assertEquals(emptyList<String>(), deduplicateBackStack(emptyList()))
        assertEquals(listOf("b"), deduplicateBackStack(listOf("b")))
        assertEquals(listOf("a", "b"), deduplicateBackStack(listOf("a", "b")))
        assertEquals(listOf("b", "a"), deduplicateBackStack(listOf("a", "b", "a")))
        assertEquals(
            listOf("a", "c", "b", "d"),
            deduplicateBackStack(listOf("a", "b", "c", "b", "d")),
        )
        val first = WorkspaceScreen.Settings(SettingsDestination.Overview, baseDepth = 0)
        val second = WorkspaceScreen.Settings(SettingsDestination.Instructions, baseDepth = 0)
        assertEquals(
            listOf(second),
            deduplicateBackStack(listOf(first, second), contentKey = WorkspaceScreen::key),
        )
        assertEquals(
            WorkspaceDetailPage.Resources("thread-1").key,
            WorkspaceDetailPage.Resources("thread-1", retainedPreviewVisit = null).key,
        )
    }

    @Test
    fun workspaceScreenDirectionResolvesPushPopAndSameKeySuppression() {
        val workspace = WorkspaceScreen.Workspace(depth = 0)
        val directConnector =
            WorkspaceScreen.DirectConnector(
                slug = "github",
                accountId = "acct-1",
                depth = 1,
                openPermissions = false,
            )
        val directWorkflow =
            WorkspaceScreen.DirectWorkflow(
                route = WorkflowsRoute(mode = WorkflowsMode.Chat, id = "wf-1"),
                depth = 1,
            )
        val settingsOverview = WorkspaceScreen.Settings(SettingsDestination.Overview, baseDepth = 0)
        val settingsInstructions =
            WorkspaceScreen.Settings(SettingsDestination.Instructions, baseDepth = 0)
        val settingsAccount = WorkspaceScreen.Settings(SettingsDestination.Account, baseDepth = 0)
        val settingsSwitches =
            WorkspaceScreen.Settings(SettingsDestination.FeatureSwitches, baseDepth = 0)

        assertEquals(
            WorkspacePageDirection.Push,
            workspaceScreenDirection(workspace, directConnector),
        )
        assertEquals(
            WorkspacePageDirection.Pop,
            workspaceScreenDirection(directConnector, workspace),
        )
        assertNull(workspaceScreenDirection(directConnector, directWorkflow))
        assertEquals(
            WorkspacePageDirection.Push,
            workspaceScreenDirection(workspace, settingsOverview),
        )
        assertNull(workspaceScreenDirection(settingsOverview, settingsInstructions))
        assertEquals(
            WorkspacePageDirection.Push,
            workspaceScreenDirection(settingsOverview, settingsAccount),
        )
        assertEquals(
            WorkspacePageDirection.Push,
            workspaceScreenDirection(settingsAccount, settingsSwitches),
        )
        assertEquals(
            WorkspacePageDirection.Pop,
            workspaceScreenDirection(settingsSwitches, settingsAccount),
        )
    }

    @Test
    fun artifactChatReturnCompletesNormallyWithUnavailableAndRecreationFallback() {
        val state = ArtifactChatReturnState()
        val rev = "rev-1".encodeUtf8()
        val origin =
            ArtifactDocumentChatOrigin(
                artifactId = "art-1",
                revision = rev,
                openingFocus = "link:chat",
            )

        assertFalse(state.completeReturn(origin = null))
        assertNull(state.pending)

        assertTrue(state.completeReturn(origin))
        assertEquals(
            ArtifactChatReturn(
                artifactId = "art-1",
                revision = rev,
                openingFocus = "link:chat",
                chatUnavailable = false,
            ),
            state.pending,
        )

        assertTrue(state.completeReturn(origin, chatUnavailable = true))
        assertEquals(
            ArtifactChatReturn(
                artifactId = "art-1",
                revision = rev,
                openingFocus = "link:chat",
                chatUnavailable = true,
            ),
            state.pending,
        )

        assertFalse(
            state.completeReturn(
                origin = null,
                chatUnavailable = false,
                fallbackArtifactId = "art-1",
            ),
        )
        assertNull(state.pending)

        assertTrue(
            state.completeReturn(
                origin = null,
                chatUnavailable = true,
                fallbackArtifactId = "art-1",
            ),
        )
        assertEquals(
            ArtifactChatReturn(
                artifactId = "art-1",
                revision = null,
                openingFocus = null,
                chatUnavailable = true,
            ),
            state.pending,
        )

        state.clearPending()
        assertNull(state.pending)
    }

    @Test
    fun unavailableFeedbackAndFocusReturnConsumeIndependentlyInEitherOrder() {
        val state = ArtifactChatReturnState()
        val rev = "rev-1".encodeUtf8()
        val origin =
            ArtifactDocumentChatOrigin(
                artifactId = "art-1",
                revision = rev,
                openingFocus = "link:chat",
            )

        // Consuming unavailable feedback first keeps focus return pending.
        assertTrue(state.completeReturn(origin, chatUnavailable = true))
        assertTrue(
            state.pending?.hasPendingFocus(
                "art-1",
                markdownRevision = rev,
                hasContent = true,
                unavailable = false,
            ) == true,
        )
        assertFalse(
            state.pending?.hasPendingFocus(
                "art-1",
                markdownRevision = "rev-2".encodeUtf8(),
                hasContent = true,
                unavailable = false,
            ) == true,
        )
        assertFalse(
            state.pending?.hasPendingFocus(
                "art-1",
                markdownRevision = rev,
                hasContent = false,
                unavailable = true,
            ) == true,
        )
        assertTrue(state.pending?.chatUnavailable == true)

        state.consumeUnavailable("art-1")
        assertFalse(state.pending?.chatUnavailable == true)
        assertEquals("link:chat", state.pending?.openingFocus)
        state.consumeFocus(state.pending)
        assertNull(state.pending)

        // Consuming focus return first keeps unavailable feedback pending.
        assertTrue(state.completeReturn(origin, chatUnavailable = true))
        state.consumeFocus(state.pending)
        assertNull(state.pending?.openingFocus)
        assertTrue(state.pending?.chatUnavailable == true)
        state.consumeUnavailable("art-1")
        assertNull(state.pending)
    }

    @Test
    fun sourceChatReturnClearsOnNormalReturnAndSurvivesUntilUnavailableFeedbackConsumed() {
        val state = ArtifactChatReturnState()
        val sourceOrigin = ArtifactDocumentChatOrigin(artifactId = "art-1")

        assertTrue(state.completeReturn(sourceOrigin))
        assertFalse(
            state.pending?.hasPendingFocus(
                "art-1",
                markdownRevision = null,
                hasContent = true,
                unavailable = false,
            ) == true,
        )
        assertFalse(
            state.pending?.isStale(
                markdownRevision = "rev-2".encodeUtf8(),
                hasContent = true,
                unavailable = false,
            ) == true,
        )
        assertTrue(
            state.pending?.isStale(
                markdownRevision = null,
                hasContent = false,
                unavailable = true,
            ) == true,
        )
        state.clearSourceChat("art-1")
        assertNull(state.pending)

        assertTrue(state.completeReturn(sourceOrigin, chatUnavailable = true))
        // Normal source-focus completion leaves pending unavailable feedback intact.
        state.clearSourceChat("art-1")
        assertTrue(state.pending?.chatUnavailable == true)
        state.consumeUnavailable("art-1")
        assertNull(state.pending)
    }

    @Test
    fun channelReconcileAndSelectionClearStaleReturnsWhilePreservingMatchingRevision() {
        val state = ArtifactChatReturnState()
        val rev1 = "rev-1".encodeUtf8()
        val rev2 = "rev-2".encodeUtf8()
        val origin = ArtifactDocumentChatOrigin("art-1", rev1, "link:chat")

        state.completeReturn(origin)

        // Same artifact and matching revision stay pending.
        state.onArtifactSelected("art-1")
        state.reconcile(
            "art-1",
            markdownRevision = rev1,
            hasContent = true,
            unavailable = false,
        )
        assertEquals("link:chat", state.pending?.openingFocus)

        // Content with a different revision invalidates focus return.
        state.reconcile(
            "art-1",
            markdownRevision = rev2,
            hasContent = true,
            unavailable = false,
        )
        assertNull(state.pending)

        // Unavailable artifact clears pending return.
        state.completeReturn(origin)
        state.reconcile(
            "art-1",
            markdownRevision = null,
            hasContent = false,
            unavailable = true,
        )
        assertNull(state.pending)

        // Opening an overlay or switching to another artifact clears pending return.
        state.completeReturn(origin)
        state.clearOnOverlayOpen()
        assertNull(state.pending)

        state.completeReturn(origin)
        state.onArtifactSelected("art-2")
        assertNull(state.pending)
    }
}
