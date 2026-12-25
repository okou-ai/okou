package ai.okou.android

import ai.okou.android.api.generated.CreateThreadRequestReasoningEffort
import ai.okou.android.artifacts.ArtifactChatReturn
import ai.okou.android.artifacts.ArtifactDocumentChatOrigin
import ai.okou.android.chat.*
import ai.okou.android.settings.*
import ai.okou.android.state.*
import ai.okou.android.state.SettingsDestination as Dest
import androidx.compose.ui.input.InputMode
import okhttp3.HttpUrl.Companion.toHttpUrl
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
    fun deduplicateBackStackKeepsLatestOccurrence() {
        assertEquals(emptyList<String>(), deduplicateBackStack(emptyList()))
        assertEquals(listOf("b"), deduplicateBackStack(listOf("b")))
        assertEquals(listOf("a", "b"), deduplicateBackStack(listOf("a", "b")))
        assertEquals(listOf("b", "a"), deduplicateBackStack(listOf("a", "b", "a")))
        val expectedList = listOf("a", "c", "b", "d")
        assertEquals(expectedList, deduplicateBackStack(listOf("a", "b", "c", "b", "d")))
        val first = WorkspaceScreen.Settings(Dest.Overview, baseDepth = 0)
        val second = WorkspaceScreen.Settings(Dest.Instructions, baseDepth = 0)
        assertEquals(
            listOf(second),
            deduplicateBackStack(listOf(first, second), contentKey = WorkspaceScreen::key),
        )
    }

    @Test
    fun buildLinkAncestorRoutesPreservesOwnerChatAndRootContextualOrigins() {
        val mainPage: (WorkspaceTarget) -> WorkspaceDetailPage.Main = { target ->
            val key = (target as? WorkspaceTarget.Chat)?.let { "thread:${it.id}" }
            WorkspaceDetailPage.Main(target, key)
        }
        val source = ConversationLinkSource("key-1", null)
        fun ancestorKeys(
            entry: ConversationLinkReturn,
            currentMainKey: String = "thread:chat-b",
            resolvePage: (ConversationLinkReturn) -> WorkspaceDetailPage? = {
                mainPage(WorkspaceTarget.Chat(it.threadId))
            },
        ) =
            buildLinkAncestorRoutes(listOf(entry), 1, 0, currentMainKey, resolvePage, mainPage)
                .map(WorkspaceDetailRoute::key)

        // Chat A (from HubArtifact) -> Resources(A) -> Chat B keeps [Hub, Chat A, Resources(A)].
        val resourcesEntry =
            ConversationLinkReturn(
                WorkspaceNavigation(
                    target = WorkspaceTarget.Chat("chat-a"),
                    chatResourcesId = "chat-a",
                    artifacts = ArtifactsDestination(sourceId = "chat-a"),
                ),
                "chat-a",
                source,
                fromPreview = true,
            )
        assertEquals(
            listOf("hub:Artifact", "thread:chat-a", "chat-resources:chat-a"),
            ancestorKeys(resourcesEntry) { WorkspaceDetailPage.Resources(it.threadId) },
        )

        // ForYou -> Chat A -> Chat B keeps [ForYou, Chat A] so popping Chat B is a strict prefix.
        val forYouEntry =
            ConversationLinkReturn(
                WorkspaceNavigation(WorkspaceTarget.Chat("chat-a"), forYouReturnThread = "chat-a"),
                "chat-a",
                source,
            )
        val expected = listOf(mainPage(WorkspaceTarget.ForYou).key, "thread:chat-a")
        assertEquals(expected, ancestorKeys(forYouEntry))

        // Same-chat anchor jump and revoked source stop cleanly without exposing root origins.
        assertEquals(
            emptyList<String>(),
            ancestorKeys(forYouEntry, currentMainKey = "thread:chat-a"),
        )
        assertEquals(emptyList<String>(), ancestorKeys(resourcesEntry) { null })
    }

    @Test
    fun workspaceScreenDirectionResolvesPushPopAndSameKeySuppression() {
        fun settings(page: Dest) = WorkspaceScreen.Settings(page, baseDepth = 0)
        val workspace = WorkspaceScreen.Workspace(depth = 0)
        val directConnector = WorkspaceScreen.DirectConnector(slug = "github", depth = 1)
        val directWorkflow =
            WorkspaceScreen.DirectWorkflow(WorkflowsRoute(WorkflowsMode.Chat, "wf-1"), depth = 1)
        val overview = settings(Dest.Overview)
        val account = settings(Dest.Account)
        val switches = settings(Dest.FeatureSwitches)
        val usage = settings(Dest.CreditUsage)
        val push = WorkspacePageDirection.Push
        val pop = WorkspacePageDirection.Pop

        for ((from, to, expected) in
            listOf(
                Triple(workspace, directConnector, push),
                Triple(directConnector, workspace, pop),
                Triple(directConnector, directWorkflow, null),
                Triple(workspace, overview, push),
                Triple(overview, settings(Dest.Instructions), null),
                Triple(overview, account, push),
                Triple(account, switches, push),
                Triple(switches, account, pop),
                Triple(settings(Dest.CreditBalance), settings(Dest.MemberCreditBalances), push),
                Triple(overview, usage, push),
            )) {
            assertEquals(expected, workspaceScreenDirection(from, to))
        }
        assertEquals(2, usage.depth)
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
        assertEquals(
            ArtifactChatReturn("art-1", rev1, openingFocus = "link:chat", chatUnavailable = true),
            state.pending,
        )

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
    fun unavailableFeedbackAndFocusReturnConsumeIndependentlyInEitherOrder() {
        val state = ArtifactChatReturnState()

        // Consuming unavailable feedback first keeps focus return pending.
        assertTrue(state.completeReturn(linkOrigin, chatUnavailable = true))
        assertTrue(
            state.pending?.hasPendingFocus("art-1", rev1, hasContent = true, unavailable = false) ==
                true,
        )
        assertFalse(
            state.pending?.hasPendingFocus("art-1", rev2, hasContent = true, unavailable = false) ==
                true,
        )
        assertFalse(
            state.pending?.hasPendingFocus("art-1", rev1, hasContent = false, unavailable = true) ==
                true,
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
        val sourceOrigin = ArtifactDocumentChatOrigin("art-1")

        assertTrue(state.completeReturn(sourceOrigin))
        assertFalse(
            state.pending?.hasPendingFocus("art-1", null, hasContent = true, unavailable = false) ==
                true,
        )
        assertFalse(state.pending?.isStale(rev2, hasContent = true, unavailable = false) == true)
        assertTrue(state.pending?.isStale(null, hasContent = false, unavailable = true) == true)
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
        val expectedText = "https://app.okou.ai/browsers/thread-1".toHttpUrl()
        assertEquals(expectedText, conversationBrowserSessionUrl("thread-1", "https://app.okou.ai"))
        val expected = "https://app.okou.ai/browsers/thread-1".toHttpUrl()
        assertEquals(expected, conversationBrowserSessionUrl("thread-1", "https://app.okou.ai/"))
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
                        DefaultModelPreference("gpt-test", null, emptyMap()),
                        1L,
                        "GPT 5.6 Sol",
                    ),
                options = options,
            )
        fun stateWith(entry: ComposerEntry) =
            ComposerState(ComposerJournal(format = 5, entries = mapOf(target.key to entry)))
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
                ComposerEntry(createdThreadId = threadId, createdModel = DraftModelSelection(null)),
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

    @Test
    fun defaultModelDraftPolicyUsesCurrentModelsSavedEffortWithoutRetiredOverride() {
        val options =
            DefaultModelOptions(
                listOf(
                    DefaultModelChoice(
                        id = "current-model",
                        label = "Current model",
                        canSelect = true,
                        efforts = listOf(ModelEffort.LOW, ModelEffort.MEDIUM, ModelEffort.HIGH),
                        defaultEffort = ModelEffort.MEDIUM,
                        fastMultiplier = null,
                    ),
                ),
            )
        val confirmed =
            DefaultModelPreference(
                selectedModel = "current-model",
                serviceTier = null,
                modelSettings =
                    mapOf(
                        "current-model" to ModelSetting(ModelEffort.LOW),
                        "retired-model" to ModelSetting(ModelEffort.HIGH),
                    ),
            )
        val defaults = DefaultModelState(DefaultModelRecord(confirmed), options = options)
        val resolved = options.asDraftModelPolicy().resolve(defaults.draftDefaults())
        assertEquals("current-model", resolved.model)
        assertEquals(CreateThreadRequestReasoningEffort.LOW, resolved.reasoningEffort)
        assertFalse(resolved.fast)
    }
}
