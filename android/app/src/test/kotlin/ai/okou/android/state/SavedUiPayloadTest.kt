package ai.okou.android.state

import ai.okou.android.ActivityComposeFixture
import ai.okou.android.artifacts.*
import ai.okou.android.artifacts.ArtifactFilter as Filter
import ai.okou.android.artifacts.ArtifactPreviewMode as PreviewMode
import ai.okou.android.chat.*
import ai.okou.android.chat.ConversationLinkSource as LinkSource
import ai.okou.android.foryou.ForYouFocusReturn
import ai.okou.android.foryou.ForYouPageState
import ai.okou.android.foryou.rememberForYouPageState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.setTextAndSelectAll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import okio.ByteString
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.*
import org.junit.Test

internal class SavedUiPayloadTest : ActivityComposeFixture() {

    private inner class ParcelHarness<T : Any>(
        private val restoration: StateRestorationTester,
        private val read: () -> T,
    ) {
        fun mutate(block: (T) -> Unit) = compose.runOnIdle { block(read()) }

        fun restore(verify: (T) -> Unit) {
            restoration.emulateSavedInstanceStateRestore()
            compose.runOnIdle { verify(read()) }
        }
    }

    private fun <T : Any> withParcel(
        rememberState: @Composable () -> T,
        throughParcel: Boolean = true,
        transform: (Any?) -> Any? = { it },
        block: ParcelHarness<T>.() -> Unit,
    ) {
        val restoration = StateRestorationTester(compose)
        lateinit var holder: T
        restoration.setContent {
            val capture: @Composable () -> Unit = {
                val current = rememberState()
                SideEffect { holder = current }
            }
            if (throughParcel) {
                TransformSavedState(
                    { parcelRoundTrip(transform(it), javaClass.classLoader) },
                    capture,
                )
            } else {
                capture()
            }
        }
        ParcelHarness(restoration) { holder }.block()
    }

    private fun findVisit(
        target: ConversationFindTarget? = null,
        restoreFocus: Boolean = false,
        selection: TextRange = TextRange(5),
        index: Int = 0,
        offset: Int = 0,
        focused: String? = null,
        openingRow: DirectoryOpeningRow? = null,
        focusOnEntry: Boolean = false,
    ) =
        ConversationFindVisit(
            null,
            emptyList(),
            false,
            restoreFocus,
            threadId = "thread",
            initialQuery = "query",
            initialSelection = selection,
            initialFirstVisibleItemIndex = index,
            initialFirstVisibleItemScrollOffset = offset,
            initialFocusedResult = focused,
            initialOpeningRow = openingRow,
            initialTarget = target,
            initialFocusOnEntry = focusOnEntry,
        )

    @Test
    fun navigationAndReturnRecordsRoundTripNestedFieldsAndDocumentOriginsThroughParcel() {
        val nav =
            WorkspaceNavigation(
                target = WorkspaceTarget.Chat("thread"),
                settings = SettingsDestination.CreditBalance,
                search = SearchRoute.OpenBeforeLink,
                artifacts = ArtifactsDestination("source", "result", PreviewMode.HostedWeb),
                chatResourcesId = "resources",
                chatArtifactLink = "https://example.com/" + "x".repeat(520),
                chatArtifactFocusKey = "artifact:result",
                searchMessageAnchor = SearchMessageAnchor(41, 3..7),
                forYouReturnThread = "feed-thread",
                settingsReturnDirectly = true,
            )
        val expected = nav.copy(chatArtifactLink = RetainedExternalImagePreview)
        val src = LinkSource("message", ConversationAnchor("anchor", 17.5f))
        val route =
            WorkflowsRoute(
                WorkflowsMode.Directory,
                "workflow",
                WorkflowTab.Automations,
                WorkflowScope.Shared,
                WorkflowDraftReturn(WorkflowDraftAction.Use, true),
                "workflow:row",
                src,
            )
        val link = ConversationLinkReturn(nav, "linked", src, fromPreview = true)
        val revision = "0123456789abcdef".decodeHex()
        val expectedOriginNav =
            WorkspaceNavigation(
                target = WorkspaceTarget.Chat("chat-1"),
                artifacts =
                    ArtifactsDestination(
                        sourceId = "chat-1",
                        searchResultId = "art-hub",
                        documentOrigin =
                            ArtifactDocumentChatOrigin("art-hub", revision, "link:peer-chat"),
                    ),
            )
        fun originReturn(
            thread: String,
            key: String,
            artifact: String,
            rev: ByteString,
            focus: String,
            anchor: ConversationAnchor? = null,
            link: String? = null,
        ) =
            ConversationLinkReturn(
                WorkspaceNavigation(WorkspaceTarget.Chat(thread), chatArtifactLink = link),
                thread,
                LinkSource(key, anchor),
                fromPreview = true,
                documentOrigin = ArtifactDocumentChatOrigin(artifact, rev, focus),
            )
        val validReturn =
            originReturn(
                thread = "chat-a",
                key = "key-1",
                artifact = "art-inline",
                rev = "rev-1".encodeUtf8(),
                focus = "link:inline-chat",
                anchor = ConversationAnchor("event-1", 12f),
                link = "art-inline",
            )
        val filteredInMemoryReturn =
            originReturn(
                thread = "chat-b",
                key = "key-2",
                artifact = "${ExternalImagePreviewPrefix}temp-1",
                rev = revision,
                focus = "link:ignored",
            )
        val filteredOversizedFieldsReturn =
            originReturn(
                thread = "chat-c",
                key = "key-3",
                artifact = "art-keep",
                rev = "x".repeat(80).encodeUtf8(),
                focus = "f".repeat(MAX_SAVED_ARTIFACT_LINK_CHARS + 1),
            )
        withParcel({
            (rememberWorkspaceNavigation() to rememberConversationLinkReturns()) to
                (rememberWorkflowChatReturns() to rememberWorkflowsRoute())
        }) {
            mutate { (navAndLinks, workflowStates) ->
                val (workspace, links) = navAndLinks
                val (workflows, workflowRoute) = workflowStates
                workspace.value = nav
                links.value = listOf(link)
                workflows.value = listOf(WorkflowChatReturn(nav, route))
                workflowRoute.value = route
            }
            restore { (navAndLinks, workflowStates) ->
                val (workspace, links) = navAndLinks
                val (workflows, workflowRoute) = workflowStates
                assertEquals(expected, workspace.value)
                assertEquals(listOf(link.copy(navigation = expected)), links.value)
                assertEquals(listOf(WorkflowChatReturn(expected, route)), workflows.value)
                assertEquals(route, workflowRoute.value)

                workflows.value = emptyList()
                workflowRoute.value = WorkflowsRoute()
                workspace.value = expectedOriginNav
                links.value =
                    listOf(validReturn, filteredInMemoryReturn, filteredOversizedFieldsReturn)
                verifySavedState(compose.activity)
            }
            restore { (navAndLinks, _) ->
                val (workspace, links) = navAndLinks
                assertEquals(expectedOriginNav, workspace.value)
                assertEquals(3, links.value.size)
                assertEquals(validReturn, links.value[0])
                assertNull(links.value[1].documentOrigin)
                val expectedValue = ArtifactDocumentChatOrigin(artifactId = "art-keep")
                assertEquals(expectedValue, links.value[2].documentOrigin)
            }
        }
    }

    @Test
    fun restoredCreditUsageDropsTheDirectReturnInheritedFromBalance() {
        val usage =
            WorkspaceNavigation(WorkspaceTarget.Chat("thread"), SettingsDestination.CreditUsage)
        withParcel({ rememberWorkspaceNavigation() }) {
            mutate { it.value = usage.copy(settingsReturnDirectly = true) }
            restore { assertEquals(usage, it.value) }
        }
    }

    @Test
    fun findAndCodeVisitsPreserveSelectionFocusAndPosition() {
        val code =
            ConversationCodeVisit(
                "thread",
                ConversationCodeTarget("message", 4, "block"),
                ConversationAnchor("event", 9f),
                previewOffsetPx = 72,
                expanded = true,
            )
        val capturedFindMaps = mutableListOf<Map<*, *>>()
        withParcel(
            rememberState = { rememberConversationFindHost() to rememberConversationCodeVisit() },
            transform = { saved ->
                if (saved is Map<*, *> && "threadId" in saved) capturedFindMaps += saved
                saved
            },
        ) {
            mutate { (host, codeState) ->
                host.visit =
                    findVisit(
                            ConversationFindTarget(
                                id = "run",
                                markdownBlockPath = "block",
                                isRun = true,
                                bodyIndex = 6,
                                markdownImage = "image",
                                initiallyPositioned = true,
                            ),
                            restoreFocus = true,
                            selection = TextRange(1, 4),
                            index = 2,
                            offset = 29,
                            focused = "focused",
                            openingRow = DirectoryOpeningRow(3, 11),
                            focusOnEntry = true,
                        )
                        .also {
                            it.returnFocus.returningFrom(
                                "return",
                                InputMode.Keyboard,
                                previousIndex = 7,
                                rowOffset = 13,
                            )
                        }
                codeState.value = code
            }
            restore { (host, codeState) ->
                assertEquals(code, codeState.value)
                val find = checkNotNull(host.visit)
                assertEquals("thread", find.threadId)
                assertEquals("query", find.input.text.toString())
                assertEquals(TextRange(1, 4), find.input.selection)
                assertEquals("focused", find.focusedResult)
                assertEquals(2, find.position.firstVisibleItemIndex)
                assertEquals(29, find.position.firstVisibleItemScrollOffset)
                assertEquals(DirectoryOpeningRow(3, 11), find.openingRow)
                assertTrue(find.restoreActionsFocus)
                assertTrue(find.focusOnEntry)
                assertTrue(find.needsSnapshot)
                val f = checkNotNull(find.returnFocus.pending)
                assertEquals("return", f.rowKey)
                assertEquals(InputMode.Keyboard, f.inputMode)
                assertEquals(7, f.previousIndex)
                assertEquals(13, f.rowOffset)
                val t = checkNotNull(find.target)
                assertEquals("run", t.id)
                assertEquals("block", t.markdownBlockPath)
                assertTrue(t.isRun)
                assertEquals(6, t.bodyIndex)
                assertEquals("image", t.markdownImage)
                assertTrue(t.positioned)
                val conversationFindTarget =
                    ConversationFindTarget(
                        "run",
                        "block",
                        markdownImage = "x".repeat(600),
                        initiallyPositioned = true,
                    )
                host.visit =
                    findVisit(conversationFindTarget).also {
                        it.returnFocus.returningFrom(
                            "touch-return",
                            InputMode.Touch,
                            keyboardOnly = false,
                        )
                    }
            }
            restore { (host, _) ->
                val find = checkNotNull(host.visit)
                assertFalse(find.focusOnEntry)
                assertFalse(find.restoreActionsFocus)
                assertNull(find.focusedResult)
                val touchReturn = checkNotNull(find.returnFocus.pending)
                assertEquals("touch-return", touchReturn.rowKey)
                assertEquals(InputMode.Touch, touchReturn.inputMode)
                assertEquals(false, capturedFindMaps.last()["returnByKeyboard"])
                val t = checkNotNull(find.target)
                assertEquals("run", t.id)
                assertEquals("block", t.markdownBlockPath)
                assertNull(t.markdownImage)
                assertTrue(t.positioned)
                assertFalse(t.highlighted)
            }
        }
    }

    @Test
    fun workspaceNavigationDropsNonRestorableArtifactResultIdsAndFindOmitsEmptyPadding() {
        val captured = mutableListOf<Map<*, *>>()
        val nonRestorableIds =
            listOf(
                "${ExternalImagePreviewPrefix}https://cdn.example/secret.png",
                "https://pv-capability-slug.okou.app/",
                "a".repeat(MAX_SAVED_ARTIFACT_LINK_CHARS + 1),
            )
        withParcel(
            rememberState = { rememberWorkspaceNavigation() to rememberConversationFindHost() },
            transform = { saved ->
                if (saved is Map<*, *> && "threadId" in saved) captured += saved
                saved
            },
        ) {
            for (unsafeId in nonRestorableIds) {
                mutate { (nav, host) ->
                    val artifactsDestination =
                        ArtifactsDestination("source", searchResultId = unsafeId)
                    nav.value = WorkspaceNavigation(artifacts = artifactsDestination)
                    host.visit = findVisit()
                }
                restore { (nav, _) ->
                    assertEquals("source", nav.value.artifacts?.sourceId)
                    assertNull(unsafeId, nav.value.artifacts?.searchResultId)
                }
            }
        }
        val fields = captured.first()
        for (omitted in
            listOf(
                "focusedResult",
                "returnKey",
                "returnByKeyboard",
                "restoreActionsFocus",
                "focusOnEntry",
                "hasTarget",
                "targetId",
                "markdownBlockPath",
                "isRun",
                "markdownImage",
                "positioned",
            )) assertFalse("Expected $omitted to be omitted", omitted in fields)
    }

    @Test
    fun artifactPageRetainsMetadataAndResolvesPreviewKinds() {
        val imageOpening =
            ArtifactCatalogOpening(ArtifactQuery(Filter.Images, "diagram"), PreviewMode.Image)
        val demoQuery = ArtifactQuery(Filter.All, "demo")
        fun demoOpening(mode: PreviewMode) = ArtifactCatalogOpening(demoQuery, mode)
        withParcel({
            listOf(
                rememberArtifactPageState { ArtifactKind.Video },
                rememberArtifactPageState { ArtifactKind.Avatar },
                rememberArtifactPageState { ArtifactKind.Presentation },
                rememberArtifactPageState { ArtifactKind.PresentationFile },
            )
        }) {
            mutate { pages ->
                val (video, avatar, presentation, pptx) = pages
                video.filter = Filter.Files
                video.selectedId = "video"
                video.restoreSourceArtifactId = "source"
                video.pickerArtifactId = "picker"
                video.openingRow = DirectoryOpeningRow(5, 24)
                video.catalogOpening = imageOpening
                avatar.selectedId = "avatar-1"
                avatar.catalogOpening = ArtifactCatalogOpening(demoQuery)
                presentation.selectedId = "slides-1"
                presentation.catalogOpening = ArtifactCatalogOpening(demoQuery)
                pptx.selectedId = "pptx-1"
                pptx.catalogOpening = demoOpening(PreviewMode.HostedWeb)
            }
            restore { pages ->
                val (video, avatar, presentation, pptx) = pages
                assertEquals(Filter.Files, video.filter)
                assertEquals("video", video.selectedId)
                assertEquals("source", video.restoreSourceArtifactId)
                assertEquals("picker", video.pickerArtifactId)
                assertEquals(DirectoryOpeningRow(5, 24), video.openingRow)
                assertEquals(imageOpening.copy(mode = PreviewMode.Video), video.catalogOpening)
                assertEquals(demoOpening(PreviewMode.Video), avatar.catalogOpening)
                assertEquals(demoOpening(PreviewMode.HostedWeb), presentation.catalogOpening)
                assertEquals(demoOpening(PreviewMode.Standard), pptx.catalogOpening)
            }
        }
    }

    @Test
    fun imageViewerStateRoundTripsViewpointThroughParcel() {
        val expected = ArtifactImageViewpoint(2.5f, 0.4f, 0.6f)
        var current: ArtifactImageViewpoint? = expected
        withParcel({ rememberArtifactImageViewerState { current } }) {
            restore { assertEquals(expected, it.pendingViewpoint) }
            mutate { viewer ->
                current = null
                viewer.pendingViewpoint = null
            }
            restore { assertNull(it.pendingViewpoint) }
        }
    }

    @Test
    fun fullConversationAndWorkflowReturnHistoriesFitTheActivityBudget() =
        withParcel(
            { rememberConversationLinkReturns() to rememberWorkflowChatReturns() },
            throughParcel = false,
        ) {
            mutate { (links, workflows) ->
                val visits =
                    List(16) { i ->
                        val id = "10000000-0000-4000-8000-" + i.toString().padStart(12, '0')
                        val nav =
                            WorkspaceNavigation(
                                target = WorkspaceTarget.Chat(id),
                                chatResourcesId = id,
                                chatArtifactLink = "https://api.okou.ai/artifacts/$id",
                                chatArtifactFocusKey = "artifact:$id",
                                searchMessageAnchor = SearchMessageAnchor(23, 1..8),
                            )
                        val linkSource = LinkSource("message:$id", ConversationAnchor(id, 15f))
                        ConversationLinkReturn(nav, id, linkSource, fromPreview = true)
                    }
                links.value = visits
                workflows.value = visits.map {
                    WorkflowChatReturn(
                        it.navigation,
                        WorkflowsRoute(WorkflowsMode.Chat, it.threadId, triggerSource = it.source),
                    )
                }
                verifySavedState(compose.activity)
            }
        }

    @Test
    fun licenseSearchInputRoundTripsWithinLimitAndDropsOversizedQuery() =
        withParcel({ rememberLicenseSearchInput() }) {
            mutate { search ->
                search.state.edit {
                    replace(0, length, "commonmark")
                    selection = TextRange(2, 6)
                }
            }
            restore { s ->
                assertEquals("commonmark", s.state.text.toString())
                assertEquals("commonmark", s.committedText)
                assertEquals(TextRange(2, 6), s.state.selection)
                s.state.setTextAndSelectAll("x".repeat(300))
            }
            restore { s ->
                assertEquals("", s.state.text.toString())
                assertEquals("", s.committedText)
            }
        }

    @Test
    fun composerDestinationPanelRoundTripsThroughParcelAndDropsOversizedInput() {
        val name = "x".repeat(ProjectNameLimit + 1)
        val raw = "\uFEFF $name  "
        val folder = ProjectFolder("computer", "/home/设计 + notes", "/home", "Laptop")
        withParcel({ rememberComposerDestinationPanel("new:") }) {
            mutate { it.value = ComposerDestinationPanel.Picker }
            restore { panel ->
                assertEquals(ComposerDestinationPanel.Picker, panel.value)
                val editor =
                    ProjectCreationEditor(
                        restoreFocus = false,
                        initialName = raw,
                        initialSelection = TextRange(2, 6),
                        initialFolder = folder,
                        initiallyRevoked = true,
                    )
                editor.field.submitProjectName()
                panel.value = ComposerDestinationPanel.NewProject(editor)
            }
            restore { panel ->
                val editor = (panel.value as ComposerDestinationPanel.NewProject).editor
                assertEquals(folder, editor.folder)
                assertTrue(editor.revoked)
                val f = editor.field
                assertEquals(raw, f.input.text.toString())
                assertEquals(name, f.overlongSubmission)
                assertEquals(TextRange(2, 6), f.input.selection)
                assertEquals(TextRange(2, 6), f.focusedSelection)
                val initialName = "x".repeat(ComposerProjectNameInputLimit + 1)
                val tooLong = ProjectCreationEditor(restoreFocus = false, initialName = initialName)
                panel.value = ComposerDestinationPanel.NewProject(tooLong)
            }
            restore { assertNull(it.value) }
        }
    }

    @Test
    fun cardsComposedDuringUncommittedSwipesDoNotFillSavedState() {
        var neighbors by mutableStateOf(1..240)
        lateinit var pages: ForYouPageState
        compose.setContent {
            pages = rememberForYouPageState()
            SideEffect { pages.open("selected") }
            pages.cardPositions.Content("selected") { rememberScrollState() }
            // Batch the adjacent pages that would be composed and discarded across deck refreshes.
            for (page in neighbors) {
                val id = "00000000-0000-4000-8000-${page.toString().padStart(12, '0')}"
                key(id) {
                    pages.cardPositions.Content(id) {
                        rememberScrollState()
                        rememberSavedNullableEnum<ForYouFocusReturn>()
                    }
                }
            }
        }
        compose.runOnIdle { neighbors = IntRange.EMPTY }
        compose.runOnIdle {
            assertEquals("selected", pages.lastCardId)
            verifySavedState(compose.activity)
        }
    }

    @Test
    fun forYouPageStateKeepsCardAndEditorStateSeparateAndBoundsEviction() {
        val restoration = StateRestorationTester(compose)
        var cardId by mutableStateOf("card-1")
        var showPrecomposed by mutableStateOf(true)
        lateinit var pages: ForYouPageState
        val cardFocus = mutableMapOf<String, MutableState<ForYouFocusReturn?>>()
        val editorCounts = mutableMapOf<String, MutableIntState>()
        restoration.setContent {
            pages = rememberForYouPageState()
            pages.cardPositions.Content(cardId) {
                val focus = rememberSavedNullableEnum<ForYouFocusReturn>()
                SideEffect { cardFocus[cardId] = focus }
            }
            pages.editorState.Content(cardId) {
                val count = rememberSavedInt()
                SideEffect { editorCounts[cardId] = count }
            }
            if (showPrecomposed) {
                pages.cardPositions.Content("precomposed") {
                    val focus = rememberSavedNullableEnum<ForYouFocusReturn>()
                    SideEffect { cardFocus["precomposed"] = focus }
                }
            }
        }

        compose.runOnIdle {
            pages.open("card-1")
            cardFocus.getValue("card-1").value = ForYouFocusReturn.Source
            editorCounts.getValue("card-1").intValue = 11
            cardFocus.getValue("precomposed").value = ForYouFocusReturn.Direction
            showPrecomposed = false
        }
        compose.runOnIdle {
            assertEquals("card-1", pages.lastCardId)
            cardId = "card-2"
        }
        compose.runOnIdle {
            pages.open("card-2")
            cardFocus.getValue("card-2").value = ForYouFocusReturn.Feedback
            editorCounts.getValue("card-2").intValue = 22
            for (index in 3..(SavedStatePolicy.FOR_YOU_CARD_STATES + 1)) {
                pages.open("card-$index")
            }
            verifySavedState(compose.activity)
        }

        restoration.emulateSavedInstanceStateRestore()

        val lastExpected = "card-${SavedStatePolicy.FOR_YOU_CARD_STATES + 1}"
        compose.runOnIdle {
            assertEquals(lastExpected, pages.lastCardId)
            assertEquals(ForYouFocusReturn.Feedback, cardFocus.getValue("card-2").value)
            assertEquals(22, editorCounts.getValue("card-2").intValue)
            cardId = "card-1"
        }
        compose.runOnIdle {
            assertNull(cardFocus.getValue("card-1").value)
            assertEquals(0, editorCounts.getValue("card-1").intValue)
            cardId = "precomposed"
        }
        compose.runOnIdle { assertNull(cardFocus.getValue("precomposed").value) }
    }

    @Test
    fun workflowDraftDetourRestoresPromotesAndDropsInMemoryOnlyLinks() =
        withParcel({ rememberHubArtifactNavigation { null } }, throughParcel = false) {
            mutate { navigation ->
                val original = navigation.active
                original.page.filter = Filter.Images
                original.page.selectedId = "image"
                navigation.suspendForWorkflowDraft("image")
                assertNotSame(original.previews, navigation.active.previews)
                navigation.active.page.filter = Filter.Files
                navigation.active.page.selectedId = "file"
            }
            restore { navigation ->
                assertTrue(navigation.finishWorkflowDraft(currentId = "file", restore = true))
                assertEquals("image", navigation.active.page.selectedId)
                navigation.suspendForWorkflowDraft("image")
                val current = navigation.active
                current.page.filter = Filter.Files
                current.page.selectedId = "file"
                assertTrue(navigation.finishWorkflowDraft(currentId = "file", restore = false))
                assertSame(current, navigation.active)
                assertEquals(Filter.Files, current.page.filter)
                navigation.suspendForWorkflowDraft("file")
                assertEquals(null, navigation.active.page.selectedId)
                assertTrue(navigation.finishWorkflowDraft(currentId = null, restore = true))
                assertSame(current, navigation.active)

                navigation.active.page.selectedId = "https://pv-capability-slug.okou.app/"
                navigation.suspendForWorkflowDraft("https://pv-capability-slug.okou.app/")
                verifySavedState(compose.activity)
            }
            restore { navigation ->
                assertFalse(navigation.finishWorkflowDraft(currentId = null, restore = true))
                assertNull(navigation.active.page.selectedId)
            }
        }

    @Test
    fun retainsPreviewTracksActiveAndSuspendedDetourVisits() =
        withParcel({ rememberHubArtifactNavigation { null } }, throughParcel = false) {
            mutate { navigation ->
                val original = navigation.active
                original.page.selectedId = "catalog-art"
                assertTrue(navigation.retainsPreview(original, "catalog-art", null))
                assertFalse(navigation.retainsPreview(original, "catalog-art", "search-art"))
                assertTrue(navigation.retainsPreview(original, "search-art", "search-art"))

                navigation.suspendForWorkflowDraft("catalog-art")
                val workflowVisit = navigation.active
                workflowVisit.page.selectedId = "detour-art"
                assertTrue(navigation.retainsPreview(original, "catalog-art", null))
                assertFalse(navigation.retainsPreview(original, "search-art", null))
                assertTrue(navigation.retainsPreview(workflowVisit, "detour-art", null))

                navigation.finishWorkflowDraft(currentId = "detour-art", restore = true)
                assertTrue(navigation.retainsPreview(original, "catalog-art", null))
                assertFalse(navigation.retainsPreview(workflowVisit, "detour-art", null))
            }
        }

    @Test
    fun hubPreviewStateDefersEvictionWhileMountedAndEvictsOnUnretainedDetach() {
        var mounted by mutableStateOf(true)
        var retained by mutableStateOf(true)
        lateinit var navigation: HubArtifactNavigation
        compose.setContent {
            val state = rememberHubArtifactNavigation { null }
            SideEffect { navigation = state }
            if (mounted)
                state.active.previews.Content("art-1", retain = { retained }) {
                    var count by rememberSaveable { mutableIntStateOf(0) }
                    Button(onClick = { count++ }) { Text("Preview $count") }
                }
        }
        text("Preview 0").performClick()
        assertDisplayed("Preview 1")

        // Removing state while mounted must not orphan the live provider if the visit stays open.
        compose.runOnIdle { navigation.active.previews.removeState("art-1") }
        compose.runOnIdle { mounted = false }
        compose.runOnIdle { mounted = true }
        assertDisplayed("Preview 1")

        // Detaching once unretained evicts saved state for future visits.
        compose.runOnIdle {
            retained = false
            mounted = false
        }
        compose.runOnIdle {
            retained = true
            mounted = true
        }
        assertDisplayed("Preview 0")
    }

    @Test
    fun oversizedSearchKeysLinkReturnSourcesAndWorkflowTriggersAreDroppedOnSave() {
        val oversizedSearchKey = "s".repeat(MAX_SAVED_SEARCH_QUERY_CHARS + 1)
        val oversizedLinkKey = "k".repeat(MAX_SAVED_ARTIFACT_LINK_CHARS + 1)
        val restoration = StateRestorationTester(compose)
        lateinit var searchHost: ChatSearchHost
        var observedRoute = WorkflowsRoute()
        var observedReturns = emptyList<ConversationLinkReturn>()
        restoration.setContent {
            val host = rememberChatSearchHost()
            var route by rememberWorkflowsRoute()
            var returns by rememberConversationLinkReturns()
            SideEffect {
                searchHost = host
                observedRoute = route
                observedReturns = returns
            }
            Column {
                LazyColumn(state = host.visit.position, modifier = Modifier.height(80.dp)) {
                    item(key = oversizedSearchKey) { Text("Oversized hit") }
                }
                Button(
                    onClick = {
                        host.visit.restoreQuery("ok")
                        host.visit.returnToResult(oversizedSearchKey, InputMode.Keyboard)
                        route =
                            WorkflowsRoute(
                                mode = WorkflowsMode.Chat,
                                id = "wf-1",
                                triggerSource =
                                    LinkSource(oversizedLinkKey, ConversationAnchor("event-1", 8f)),
                            )
                        val conversationLinkReturn =
                            ConversationLinkReturn(
                                navigation = WorkspaceNavigation(WorkspaceTarget.Chat("c-1")),
                                threadId = "c-1",
                                source =
                                    LinkSource(
                                        oversizedLinkKey,
                                        ConversationAnchor("event-2", 4f),
                                    ),
                            )
                        returns = listOf(conversationLinkReturn)
                    },
                ) {
                    Text("Save oversized keys")
                }
            }
        }
        text("Save oversized keys").performClick()
        compose.runOnIdle { verifySavedState(compose.activity) }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals("ok", searchHost.visit.keyword)
            assertNull(searchHost.visit.pendingAnchor)
            assertNull(searchHost.visit.returnFocus.pending)
            assertEquals("wf-1", observedRoute.id)
            assertNull(observedRoute.triggerSource)
            assertEquals("", observedReturns.single().source.key)
            assertEquals(ConversationAnchor("event-2", 4f), observedReturns.single().source.anchor)
        }
    }

    @Test
    fun handOffComposerTracksTargetThreadInRecentPagesForEviction() =
        withParcel({ rememberConversationUiState() }, throughParcel = false) {
            mutate { uiState ->
                uiState.handOffComposer(source = "new:", threadId = "thread-0")
                assertEquals("composer:new:", uiState.composerKey("thread-0"))
                assertEquals("composer:after-send:thread-0", uiState.composerKey("new:"))
                for (index in 1..SavedStatePolicy.CONVERSATION_STATES) uiState.open("other-$index")
            }
            restore { uiState ->
                assertEquals("composer:thread-0", uiState.composerKey("thread-0"))
                assertEquals("composer:new:", uiState.composerKey("new:"))
            }
        }

    @Test
    fun localFileSaveTargetRoundTripsBoundedKeyAndDropsOversizedKeyOnSave() =
        withParcel({ rememberLocalFileSaveTarget() }) {
            mutate { target ->
                target.value = "0:docs/report.pdf"
                verifySavedState(compose.activity)
            }
            restore { target ->
                assertEquals("0:docs/report.pdf", target.value)
                target.value = "0:${"a".repeat(MAX_SAVED_ARTIFACT_LINK_CHARS)}"
                verifySavedState(compose.activity)
            }
            restore { assertNull(it.value) }
        }
}
