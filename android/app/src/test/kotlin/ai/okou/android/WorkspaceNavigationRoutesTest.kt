package ai.okou.android

import ai.okou.android.artifacts.ArtifactChatReturn
import ai.okou.android.artifacts.ArtifactDocumentChatOrigin
import ai.okou.android.chat.ChatModelPickerState
import ai.okou.android.chat.ComposerEntry
import ai.okou.android.chat.ComposerJournal
import ai.okou.android.chat.ComposerState
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConversationLinkSource
import ai.okou.android.chat.DraftModelSelection
import ai.okou.android.settings.DefaultModelChoice
import ai.okou.android.settings.DefaultModelOptions
import ai.okou.android.settings.DefaultModelPreference
import ai.okou.android.settings.DefaultModelRecord
import ai.okou.android.settings.DefaultModelState
import ai.okou.android.state.ArtifactsDestination
import ai.okou.android.state.ConversationLinkReturn
import ai.okou.android.state.SettingsDestination
import ai.okou.android.state.WorkflowsMode
import ai.okou.android.state.WorkflowsRoute
import ai.okou.android.state.WorkspaceNavigation
import ai.okou.android.state.WorkspaceTarget
import androidx.compose.ui.input.InputMode
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

internal class WorkspaceNavigationRoutesTest {
    private val rev1 = "rev-1".encodeUtf8()
    private val rev2 = "rev-2".encodeUtf8()
    private val linkOrigin =
        ArtifactDocumentChatOrigin(
            artifactId = "art-1",
            revision = rev1,
            openingFocus = "link:chat",
        )

    @Test
    fun wideLayoutUsesTheWindowWidthAndMinimumHeight() {
        assertEquals(null, workspaceListPaneWidth(839, 900))
        assertEquals(null, workspaceListPaneWidth(1100, 479))
        assertEquals(320, workspaceListPaneWidth(840, 480))
        assertEquals(320, workspaceListPaneWidth(1099, 900))
        assertEquals(344, workspaceListPaneWidth(1100, 480))
    }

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
        assertEquals(
            WorkspacePageDirection.Push,
            workspaceScreenDirection(
                WorkspaceScreen.Settings(SettingsDestination.CreditBalance, baseDepth = 0),
                WorkspaceScreen.Settings(SettingsDestination.MemberCreditBalances, baseDepth = 0),
            ),
        )
        assertEquals(
            WorkspacePageDirection.Push,
            workspaceScreenDirection(
                WorkspaceScreen.Settings(SettingsDestination.Overview, baseDepth = 0),
                WorkspaceScreen.Settings(SettingsDestination.CreditUsage, baseDepth = 0),
            ),
        )
        assertEquals(
            2,
            WorkspaceScreen.Settings(SettingsDestination.CreditUsage, baseDepth = 0).depth,
        )
    }

    @Test
    fun buildLinkAncestorRoutesPreservesOwnerChatAndRootContextualOrigins() {
        val mainPage: (WorkspaceTarget) -> WorkspaceDetailPage.Main = { target ->
            val key = (target as? WorkspaceTarget.Chat)?.let { "thread:${it.id}" }
            WorkspaceDetailPage.Main(target, key)
        }
        val source = ConversationLinkSource("key-1", null)

        // Chat A (from HubArtifact) -> Resources(A) -> Chat B keeps [Hub, Chat A, Resources(A)].
        val resourcesEntry =
            ConversationLinkReturn(
                navigation =
                    WorkspaceNavigation(
                        target = WorkspaceTarget.Chat("chat-a"),
                        chatResourcesId = "chat-a",
                        artifacts = ArtifactsDestination(sourceId = "chat-a"),
                    ),
                threadId = "chat-a",
                source = source,
                fromPreview = true,
            )
        val resourcesAncestors =
            buildLinkAncestorRoutes(
                linkReturns = listOf(resourcesEntry),
                linkDepth = 1,
                linkGeneration = 0,
                currentMainKey = "thread:chat-b",
                resolvePage = { WorkspaceDetailPage.Resources(it.threadId) },
                mainPage = mainPage,
            )
        assertEquals(
            listOf("hub:Artifact", "thread:chat-a", "chat-resources:chat-a"),
            resourcesAncestors.map(WorkspaceDetailRoute::key),
        )

        // ForYou -> Chat A -> Chat B keeps [ForYou, Chat A] so popping Chat B is a strict prefix.
        val forYouEntry =
            ConversationLinkReturn(
                navigation =
                    WorkspaceNavigation(
                        target = WorkspaceTarget.Chat("chat-a"),
                        forYouReturnThread = "chat-a",
                    ),
                threadId = "chat-a",
                source = source,
            )
        val forYouAncestors =
            buildLinkAncestorRoutes(
                linkReturns = listOf(forYouEntry),
                linkDepth = 1,
                linkGeneration = 0,
                currentMainKey = "thread:chat-b",
                resolvePage = { mainPage(WorkspaceTarget.Chat(it.threadId)) },
                mainPage = mainPage,
            )
        assertEquals(
            listOf(mainPage(WorkspaceTarget.ForYou).key, "thread:chat-a"),
            forYouAncestors.map(WorkspaceDetailRoute::key),
        )

        // Same-chat anchor jump and revoked source stop cleanly without exposing root origins.
        assertEquals(
            emptyList<WorkspaceDetailRoute>(),
            buildLinkAncestorRoutes(
                linkReturns = listOf(forYouEntry),
                linkDepth = 1,
                linkGeneration = 0,
                currentMainKey = "thread:chat-a",
                resolvePage = { mainPage(WorkspaceTarget.Chat(it.threadId)) },
                mainPage = mainPage,
            ),
        )
        assertEquals(
            emptyList<WorkspaceDetailRoute>(),
            buildLinkAncestorRoutes(
                linkReturns = listOf(resourcesEntry),
                linkDepth = 1,
                linkGeneration = 0,
                currentMainKey = "thread:chat-b",
                resolvePage = { null },
                mainPage = mainPage,
            ),
        )
    }

    @Test
    fun workspaceScreenDirectionResolvesPushPopAndSameKeySuppression() {
        val workspace = WorkspaceScreen.Workspace(depth = 0)
        val directConnector = WorkspaceScreen.DirectConnector(slug = "github", depth = 1)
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

        assertFalse(state.completeReturn(origin = null))
        assertNull(state.pending)

        assertTrue(state.completeReturn(linkOrigin))
        assertEquals(
            ArtifactChatReturn(
                artifactId = "art-1",
                revision = rev1,
                openingFocus = "link:chat",
                chatUnavailable = false,
            ),
            state.pending,
        )

        assertTrue(state.completeReturn(linkOrigin, chatUnavailable = true))
        assertEquals(
            ArtifactChatReturn(
                artifactId = "art-1",
                revision = rev1,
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

        // Consuming unavailable feedback first keeps focus return pending.
        assertTrue(state.completeReturn(linkOrigin, chatUnavailable = true))
        assertTrue(
            state.pending?.hasPendingFocus(
                "art-1",
                markdownRevision = rev1,
                hasContent = true,
                unavailable = false,
            ) == true,
        )
        assertFalse(
            state.pending?.hasPendingFocus(
                "art-1",
                markdownRevision = rev2,
                hasContent = true,
                unavailable = false,
            ) == true,
        )
        assertFalse(
            state.pending?.hasPendingFocus(
                "art-1",
                markdownRevision = rev1,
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
        assertTrue(state.completeReturn(linkOrigin, chatUnavailable = true))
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
                markdownRevision = rev2,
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

        state.completeReturn(linkOrigin)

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
        state.completeReturn(linkOrigin)
        state.reconcile(
            "art-1",
            markdownRevision = null,
            hasContent = false,
            unavailable = true,
        )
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
        val returnFocus = DirectoryReturnFocus().apply { returningFrom("row", InputMode.Keyboard) }
        val first = checkNotNull(returnFocus.pending)
        returnFocus.returningFrom("row", InputMode.Keyboard)
        val latest = checkNotNull(returnFocus.pending)

        returnFocus.finish(first)

        assertSame(latest, returnFocus.pending)
    }

    @Test
    fun touchReturnTracksARefreshingRowWithoutRequestingFocus() {
        val returns = DirectoryReturnFocus()
        returns.returningFrom("row", InputMode.Touch, keyboardOnly = false)
        val request = checkNotNull(returns.pending)
        val row = DirectoryReturnFocus.RowPosition("row", 3)
        fun restore(refreshRow: DirectoryReturnFocus.RowPosition?) {
            returns.restore(
                request,
                InputMode.Touch,
                requestFocus = { error("Touch should not focus the row") },
                requestFallback = { error("Touch should not focus the fallback") },
                refreshRow = refreshRow,
            )
        }

        restore(row)
        assertSame(request, returns.pending)
        assertSame(row, request.refreshRow)
        restore(null)
        assertNull(returns.pending)
    }

    @Test
    fun conversationBrowserSessionUrlEncodesThreadIdAsSinglePathSegment() {
        assertEquals(
            "https://app.okou.ai/browsers/thread-1".toHttpUrl(),
            conversationBrowserSessionUrl("thread-1", "https://app.okou.ai"),
        )
        assertEquals(
            "https://app.okou.ai/browsers/thread-1".toHttpUrl(),
            conversationBrowserSessionUrl("thread-1", "https://app.okou.ai/"),
        )
        val encoded = conversationBrowserSessionUrl("../other?x=1#frag", "https://app.okou.ai")
        assertEquals(listOf("browsers", "../other?x=1#frag"), encoded.pathSegments)
        assertNull(encoded.encodedQuery)
        assertNull(encoded.fragment)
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

    @Test
    fun acceptedChatRetainsSubmittedModelDisabledUntilListArrives() {
        val threadId = "11111111-1111-4111-8111-111111111111"
        val target = ComposerTarget()
        val options =
            DefaultModelOptions(
                listOf(
                    DefaultModelChoice(
                        id = "gpt-test",
                        label = "GPT 5.6 Sol",
                        canSelect = true,
                        efforts = emptyList(),
                        defaultEffort = null,
                        fastMultiplier = null,
                    ),
                ),
            )
        val knownDefaults =
            DefaultModelState(
                record =
                    DefaultModelRecord(
                        confirmed = DefaultModelPreference("gpt-test", null, emptyMap()),
                        lastRefreshMillis = 1L,
                        confirmedLabel = "GPT 5.6 Sol",
                    ),
                options = options,
            )
        fun stateWith(entry: ComposerEntry) =
            ComposerState(
                journal =
                    ComposerJournal(
                        format = 5,
                        entries = mapOf(target.key to entry),
                        newChatModel = null,
                    ),
            )
        fun picker(defaults: DefaultModelState, state: ComposerState) =
            ChatModelPickerState(
                defaults = defaults,
                conversation = null,
                draft = state.draftModel(target),
                draftReady = state.displaysDraftModel(target),
                draftEditable = state.canEditDraftModel(target),
            )

        val overrideState =
            stateWith(
                ComposerEntry(
                    createdThreadId = threadId,
                    createdModel = DraftModelSelection(null),
                ),
            )
        assertFalse(overrideState.usesDraftModel(target))
        assertFalse(overrideState.canEditDraftModel(target))
        assertTrue(overrideState.displaysDraftModel(target))
        assertEquals(DraftModelSelection(null), overrideState.draftModel(target))
        val overridePicker = picker(knownDefaults, overrideState)
        assertTrue(overridePicker.selectionKnown)
        assertNull(overridePicker.selectedId)
        assertFalse(overridePicker.enabled)

        val inheritedState = stateWith(ComposerEntry(createdThreadId = threadId))
        assertTrue(inheritedState.displaysDraftModel(target))
        assertNull(inheritedState.draftModel(target))
        val inheritedPicker = picker(knownDefaults, inheritedState)
        assertTrue(inheritedPicker.selectionKnown)
        assertEquals("gpt-test", inheritedPicker.selectedId)
        assertEquals("GPT 5.6 Sol", inheritedPicker.choice?.label)
        assertFalse(inheritedPicker.enabled)

        val unknownPicker =
            picker(DefaultModelState(record = null, options = options), inheritedState)
        assertFalse(unknownPicker.selectionKnown)
        assertFalse(unknownPicker.enabled)
    }
}
