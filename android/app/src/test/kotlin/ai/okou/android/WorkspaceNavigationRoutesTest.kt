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
    fun routeBackStackIncludesDistinctPreviousAndOmitsNullOrMatchingKey() {
        assertEquals(listOf("b"), routeBackStack(current = "b", previous = null))
        assertEquals(listOf("a", "b"), routeBackStack(current = "b", previous = "a"))
        assertEquals(
            listOf("b"),
            routeBackStack(current = "b", previous = "b"),
        )
        val first = WorkspaceScreen.Settings(SettingsDestination.Overview, baseDepth = 0)
        val second = WorkspaceScreen.Settings(SettingsDestination.Instructions, baseDepth = 0)
        assertEquals(
            listOf(second),
            routeBackStack(current = second, previous = first, contentKey = WorkspaceScreen::key),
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
    fun hubDetourCompletesNormallyAndWithUnavailableFeedback() {
        val state = WorkspaceDocumentChatReturnState()
        val rev = "rev-1".encodeUtf8()

        assertFalse(state.completeHubDetour())
        assertNull(state.hub.pending)

        state.beginHubDetour(
            ArtifactDocumentChatOrigin(
                artifactId = "art-1",
                revision = rev,
                openingFocus = "link:chat",
            ),
        )
        assertNull(state.hub.pending)
        assertTrue(state.completeHubDetour())
        assertEquals(
            ArtifactChatReturn(
                artifactId = "art-1",
                revision = rev,
                openingFocus = "link:chat",
                chatUnavailable = false,
            ),
            state.hub.pending,
        )
        assertFalse(state.completeHubDetour())

        state.beginHubDetour(
            ArtifactDocumentChatOrigin(
                artifactId = "art-1",
                revision = rev,
                openingFocus = "link:chat",
            ),
        )
        assertTrue(state.completeHubDetour(chatUnavailable = true))
        assertEquals(
            ArtifactChatReturn(
                artifactId = "art-1",
                revision = rev,
                openingFocus = "link:chat",
                chatUnavailable = true,
            ),
            state.hub.pending,
        )
    }

    @Test
    fun hubDetourRecreationFallbackReportsUnavailableWhenOriginWasLost() {
        val state = WorkspaceDocumentChatReturnState()

        assertFalse(state.completeHubDetour(chatUnavailable = false, fallbackArtifactId = "art-1"))
        assertNull(state.hub.pending)

        assertTrue(state.completeHubDetour(chatUnavailable = true, fallbackArtifactId = "art-1"))
        assertEquals(
            ArtifactChatReturn(
                artifactId = "art-1",
                revision = null,
                openingFocus = null,
                chatUnavailable = true,
            ),
            state.hub.pending,
        )
    }

    @Test
    fun hubDetourSuspendPreservesDetourAcrossAbandonAndRestoresOrDiscards() {
        val state = WorkspaceDocumentChatReturnState()
        val origin =
            ArtifactDocumentChatOrigin(
                artifactId = "art-1",
                revision = "rev-1".encodeUtf8(),
                openingFocus = "link:hub",
            )

        state.beginHubDetour(origin)
        state.suspendHubDetour()
        // Leaving the source chat for Manage Connectors abandons the active detour slot,
        // while keeping the suspended hub detour intact for restoration on return.
        state.abandonHubDetour()
        assertFalse(state.completeHubDetour())

        state.finishSuspendedHubDetour(restore = true)
        assertTrue(state.completeHubDetour())
        assertEquals("art-1", state.hub.pending?.artifactId)
        assertEquals("link:hub", state.hub.pending?.openingFocus)

        state.beginHubDetour(origin)
        state.suspendHubDetour()
        state.finishSuspendedHubDetour(restore = false)
        assertFalse(state.completeHubDetour())
    }

    @Test
    fun unavailableFeedbackAndFocusReturnConsumeIndependentlyInEitherOrder() {
        val state = WorkspaceDocumentChatReturnState()
        val rev = "rev-1".encodeUtf8()
        val origin =
            ArtifactDocumentChatOrigin(
                artifactId = "art-1",
                revision = rev,
                openingFocus = "link:chat",
            )

        // Consuming unavailable feedback first keeps focus return pending.
        state.beginHubDetour(origin)
        assertTrue(state.completeHubDetour(chatUnavailable = true))
        assertTrue(
            state.hub.pending?.hasPendingFocus(
                "art-1",
                markdownRevision = rev,
                hasContent = true,
                unavailable = false,
            ) == true,
        )
        assertFalse(
            state.hub.pending?.hasPendingFocus(
                "art-1",
                markdownRevision = "rev-2".encodeUtf8(),
                hasContent = true,
                unavailable = false,
            ) == true,
        )
        assertFalse(
            state.hub.pending?.hasPendingFocus(
                "art-1",
                markdownRevision = rev,
                hasContent = false,
                unavailable = true,
            ) == true,
        )
        assertTrue(state.hub.pending?.chatUnavailable == true)

        state.hub.consumeUnavailable("art-1")
        assertFalse(state.hub.pending?.chatUnavailable == true)
        assertEquals("link:chat", state.hub.pending?.openingFocus)
        state.hub.consumeFocus(state.hub.pending)
        assertNull(state.hub.pending)

        // Consuming focus return first keeps unavailable feedback pending.
        state.beginHubDetour(origin)
        assertTrue(state.completeHubDetour(chatUnavailable = true))
        state.hub.consumeFocus(state.hub.pending)
        assertNull(state.hub.pending?.openingFocus)
        assertTrue(state.hub.pending?.chatUnavailable == true)
        state.hub.consumeUnavailable("art-1")
        assertNull(state.hub.pending)
    }

    @Test
    fun sourceChatReturnClearsOnNormalReturnAndSurvivesUntilUnavailableFeedbackConsumed() {
        val state = WorkspaceDocumentChatReturnState()
        val sourceOrigin = ArtifactDocumentChatOrigin(artifactId = "art-1")

        state.beginHubDetour(sourceOrigin)
        assertTrue(state.completeHubDetour())
        assertFalse(
            state.hub.pending?.hasPendingFocus(
                "art-1",
                markdownRevision = null,
                hasContent = true,
                unavailable = false,
            ) == true,
        )
        assertFalse(
            state.hub.pending?.isStale(
                markdownRevision = "rev-2".encodeUtf8(),
                hasContent = true,
                unavailable = false,
            ) == true,
        )
        assertTrue(
            state.hub.pending?.isStale(
                markdownRevision = null,
                hasContent = false,
                unavailable = true,
            ) == true,
        )
        state.hub.clearSourceChat("art-1")
        assertNull(state.hub.pending)

        state.beginHubDetour(sourceOrigin)
        assertTrue(state.completeHubDetour(chatUnavailable = true))
        // Normal source-focus completion leaves pending unavailable feedback intact.
        state.hub.clearSourceChat("art-1")
        assertTrue(state.hub.pending?.chatUnavailable == true)
        state.hub.consumeUnavailable("art-1")
        assertNull(state.hub.pending)
    }

    @Test
    fun chatDetourTracksByStackIndexShiftsOnOverflowAndSupportsUnavailableFallback() {
        val state = WorkspaceDocumentChatReturnState()
        val firstOrigin = ArtifactDocumentChatOrigin("art-1", "rev-1".encodeUtf8(), "link:first")
        val secondOrigin = ArtifactDocumentChatOrigin("art-2", "rev-2".encodeUtf8(), "link:second")
        val thirdOrigin = ArtifactDocumentChatOrigin("art-3", "rev-3".encodeUtf8(), "link:third")

        state.recordChatDetour(stackIndex = 0, origin = firstOrigin)
        state.recordChatDetour(stackIndex = 1, origin = secondOrigin)

        // Opening another preview clears only pending chat return, preserving outer detour entries.
        state.clearChatPending()
        assertTrue(state.completeChatDetour(stackIndex = 1, chatUnavailable = true))
        assertEquals("art-2", state.chat.pending?.artifactId)
        assertEquals("link:second", state.chat.pending?.openingFocus)
        assertTrue(state.chat.pending?.chatUnavailable == true)

        state.clearChatPending()
        assertNull(state.chat.pending)
        assertTrue(state.completeChatDetour(stackIndex = 0))
        assertEquals("art-1", state.chat.pending?.artifactId)
        assertEquals("link:first", state.chat.pending?.openingFocus)
        assertFalse(state.chat.pending?.chatUnavailable == true)

        // Retiring leading entries drops evicted indices and shifts remaining detours down.
        state.recordChatDetour(stackIndex = 0, origin = firstOrigin)
        state.recordChatDetour(stackIndex = 2, origin = secondOrigin)
        state.recordChatDetour(stackIndex = 15, origin = thirdOrigin)
        state.retireLeadingChatDetours(count = 2)
        assertTrue(state.completeChatDetour(stackIndex = 0))
        assertEquals("art-2", state.chat.pending?.artifactId)
        assertTrue(state.completeChatDetour(stackIndex = 13))
        assertEquals("art-3", state.chat.pending?.artifactId)
        assertFalse(state.completeChatDetour(stackIndex = 15))

        // Process-death fallback reports unavailable when the recorded origin is absent.
        state.clearChatPending()
        assertFalse(
            state.completeChatDetour(
                stackIndex = 0,
                chatUnavailable = false,
                fallbackArtifactId = "art-fallback",
            ),
        )
        assertNull(state.chat.pending)
        assertTrue(
            state.completeChatDetour(
                stackIndex = 0,
                chatUnavailable = true,
                fallbackArtifactId = "art-fallback",
            ),
        )
        assertEquals(
            ArtifactChatReturn(artifactId = "art-fallback", chatUnavailable = true),
            state.chat.pending,
        )

        // clearAll drops hub, suspended hub, and chat detour state together.
        state.beginHubDetour(firstOrigin)
        state.suspendHubDetour()
        state.beginHubDetour(secondOrigin)
        state.recordChatDetour(stackIndex = 0, origin = thirdOrigin)
        state.clearAll()
        assertFalse(state.completeHubDetour())
        state.finishSuspendedHubDetour(restore = true)
        assertFalse(state.completeHubDetour())
        assertFalse(state.completeChatDetour(stackIndex = 0))
        assertNull(state.hub.pending)
        assertNull(state.chat.pending)
    }

    @Test
    fun channelReconcileAndSelectionClearStaleReturnsWhilePreservingMatchingRevision() {
        val state = WorkspaceDocumentChatReturnState()
        val rev1 = "rev-1".encodeUtf8()
        val rev2 = "rev-2".encodeUtf8()

        state.beginHubDetour(ArtifactDocumentChatOrigin("art-1", rev1, "link:chat"))
        state.completeHubDetour()

        // Same artifact and matching revision stay pending.
        state.hub.onArtifactSelected("art-1")
        state.hub.reconcile(
            "art-1",
            markdownRevision = rev1,
            hasContent = true,
            unavailable = false,
        )
        assertEquals("link:chat", state.hub.pending?.openingFocus)

        // Content with a different revision invalidates focus return.
        state.hub.reconcile(
            "art-1",
            markdownRevision = rev2,
            hasContent = true,
            unavailable = false,
        )
        assertNull(state.hub.pending)

        // Unavailable artifact clears pending return.
        state.beginHubDetour(ArtifactDocumentChatOrigin("art-1", rev1, "link:chat"))
        state.completeHubDetour()
        state.hub.reconcile(
            "art-1",
            markdownRevision = null,
            hasContent = false,
            unavailable = true,
        )
        assertNull(state.hub.pending)

        // Opening an overlay or switching to another artifact clears pending return.
        state.beginHubDetour(ArtifactDocumentChatOrigin("art-1", rev1, "link:chat"))
        state.completeHubDetour()
        state.hub.clearOnOverlayOpen()
        assertNull(state.hub.pending)

        state.beginHubDetour(ArtifactDocumentChatOrigin("art-1", rev1, "link:chat"))
        state.completeHubDetour()
        state.hub.onArtifactSelected("art-2")
        assertNull(state.hub.pending)
    }
}
