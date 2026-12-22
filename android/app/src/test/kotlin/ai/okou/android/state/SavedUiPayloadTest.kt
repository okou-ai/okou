package ai.okou.android.state

import ai.okou.android.TestOkouApplication
import ai.okou.android.artifacts.ArtifactDocumentChatOrigin
import ai.okou.android.artifacts.ArtifactFilter
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewMode
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.artifacts.ExternalImagePreviewPrefix
import ai.okou.android.artifacts.MAX_SAVED_ARTIFACT_LINK_CHARS
import ai.okou.android.chat.ComposerProjectNameInputLimit
import ai.okou.android.chat.ConversationAnchor
import ai.okou.android.chat.ConversationCodeTarget
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationFindTarget
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationLinkSource
import ai.okou.android.chat.DraftInput
import ai.okou.android.chat.FollowUpDraft
import ai.okou.android.chat.ProjectCreationEditor
import ai.okou.android.chat.ProjectNameLimit
import ai.okou.android.chat.SearchMessageAnchor
import android.os.Parcel
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.setTextAndSelectAll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class SavedUiPayloadTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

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
        transform: (Any?) -> Any? = { it },
        block: ParcelHarness<T>.() -> Unit,
    ) {
        val restoration = StateRestorationTester(compose)
        lateinit var holder: T
        restoration.setContent {
            ThroughParcel(transform) {
                val current = rememberState()
                SideEffect { holder = current }
            }
        }
        ParcelHarness(restoration) { holder }.block()
    }

    private fun boundDraft(): Pair<FollowUpDraft, DraftInput> {
        val followUp = FollowUpDraft("new:project")
        return followUp to DraftInput("new:", "new:project").apply { bind(null, followUp) }
    }

    @Test
    fun externalResultsFollowTheLiveDraftWhenConfirmationComesAfterRecreation() {
        lateinit var selection: MutableState<AttachmentPickerSelection?>
        lateinit var camera: MutableState<PendingCameraCapture?>
        fun attach() {
            compose.activityRule.scenario.onActivity { activity ->
                activity.setContent {
                    val p = rememberAttachmentPickerSelection()
                    val c = rememberPendingCameraCapture()
                    SideEffect {
                        selection = p
                        camera = c
                    }
                }
            }
        }
        val (followUp, draft) = boundDraft()
        attach()
        compose.runOnIdle {
            selection.value = AttachmentPickerSelection(draft, "replace")
            camera.value = PendingCameraCapture("workspace", draft, "photo", "image.jpg")
        }
        val previous = selection
        compose.activityRule.scenario.recreate()
        attach()
        compose.runOnIdle {
            assertNotSame(previous, selection)
            followUp.moveTo("created")
            assertEquals("thread:created", selection.value?.draft?.key)
            assertEquals("replace", selection.value?.replacing)
            assertEquals("thread:created", camera.value?.draft?.key)
            assertEquals("photo", camera.value?.captureId)
        }
    }

    @Test
    fun externalResultsRestoreFromSavedKeysWithoutALiveComposer() {
        val (followUp, draft) = boundDraft()
        withParcel({ rememberAttachmentPickerSelection() to rememberPendingCameraCapture() }) {
            mutate { (selection, camera) ->
                selection.value = AttachmentPickerSelection(draft, null)
                camera.value = PendingCameraCapture("workspace", draft, "photo", "image.jpg", true)
                followUp.moveTo("created")
            }
            restore { (selection, camera) ->
                val file = checkNotNull(selection.value)
                val photo = checkNotNull(camera.value)
                for ((label, restored) in listOf("file" to file.draft, "photo" to photo.draft)) {
                    assertNotSame(label, draft, restored)
                    assertEquals(label, "thread:created", restored.key)
                    assertEquals(label, "new:project", restored.source)
                }
                assertNull(file.replacing)
                assertTrue(photo.captured)
            }
        }
    }

    @Test
    fun navigationAndReturnRecordsRoundTripNestedFieldsAndDocumentOriginsThroughParcel() {
        val nav =
            WorkspaceNavigation(
                target = WorkspaceTarget.Chat("thread"),
                settings = SettingsDestination.CreditBalance,
                search = SearchRoute.OpenBeforeLink,
                artifacts =
                    ArtifactsDestination("source", "result", ArtifactPreviewMode.Presentation),
                chatResourcesId = "resources",
                chatArtifactLink = "https://example.com/" + "x".repeat(520),
                chatArtifactFocusKey = "artifact:result",
                searchMessageAnchor = SearchMessageAnchor(41, 3..7),
                forYouReturnThread = "feed-thread",
                settingsReturnDirectly = true,
            )
        val expected = nav.copy(chatArtifactLink = RetainedExternalImagePreview)
        val src = ConversationLinkSource("message", ConversationAnchor("anchor", 17.5f))
        val draftReturn = WorkflowDraftReturn(WorkflowDraftAction.Use, true)
        val route =
            WorkflowsRoute(
                WorkflowsMode.Directory,
                "workflow",
                WorkflowTab.Automations,
                WorkflowScope.Shared,
                draftReturn,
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
                            ArtifactDocumentChatOrigin(
                                artifactId = "art-hub",
                                revision = revision,
                                openingFocus = "link:peer-chat",
                            ),
                    ),
            )
        val validReturn =
            ConversationLinkReturn(
                navigation =
                    WorkspaceNavigation(
                        WorkspaceTarget.Chat("chat-a"),
                        chatArtifactLink = "art-inline",
                    ),
                threadId = "chat-a",
                source = ConversationLinkSource("key-1", ConversationAnchor("event-1", 12f)),
                fromPreview = true,
                documentOrigin =
                    ArtifactDocumentChatOrigin(
                        artifactId = "art-inline",
                        revision = "rev-1".encodeUtf8(),
                        openingFocus = "link:inline-chat",
                    ),
            )
        val filteredInMemoryReturn =
            ConversationLinkReturn(
                navigation = WorkspaceNavigation(WorkspaceTarget.Chat("chat-b")),
                threadId = "chat-b",
                source = ConversationLinkSource("key-2", null),
                fromPreview = true,
                documentOrigin =
                    ArtifactDocumentChatOrigin(
                        artifactId = "${ExternalImagePreviewPrefix}temp-1",
                        revision = revision,
                        openingFocus = "link:ignored",
                    ),
            )
        val filteredOversizedFieldsReturn =
            ConversationLinkReturn(
                navigation = WorkspaceNavigation(WorkspaceTarget.Chat("chat-c")),
                threadId = "chat-c",
                source = ConversationLinkSource("key-3", null),
                fromPreview = true,
                documentOrigin =
                    ArtifactDocumentChatOrigin(
                        artifactId = "art-keep",
                        revision = "x".repeat(80).encodeUtf8(),
                        openingFocus = "f".repeat(MAX_SAVED_ARTIFACT_LINK_CHARS + 1),
                    ),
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
                assertEquals(
                    ArtifactDocumentChatOrigin(
                        artifactId = "art-keep",
                        revision = null,
                        openingFocus = null,
                    ),
                    links.value[2].documentOrigin,
                )
            }
        }
    }

    @Test
    fun restoredCreditUsageDropsTheDirectReturnInheritedFromBalance() {
        val usage =
            WorkspaceNavigation(
                target = WorkspaceTarget.Chat("thread"),
                settings = SettingsDestination.CreditUsage,
            )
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
                    ConversationFindVisit(
                            transcript = null,
                            rows = emptyList(),
                            artifactCards = false,
                            restoreActionsFocus = true,
                            threadId = "thread",
                            initialQuery = "query",
                            initialSelection = TextRange(1, 4),
                            initialFirstVisibleItemIndex = 2,
                            initialFirstVisibleItemScrollOffset = 29,
                            initialFocusedResult = "focused",
                            initialOpeningRow = DirectoryOpeningRow(3, 11),
                            initialTarget =
                                ConversationFindTarget("run", "block", true, 6, "image", true),
                            initialFocusOnEntry = true,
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
                host.visit =
                    ConversationFindVisit(
                            transcript = null,
                            rows = emptyList(),
                            artifactCards = false,
                            restoreActionsFocus = false,
                            threadId = "thread",
                            initialQuery = "query",
                            initialTarget =
                                ConversationFindTarget(
                                    id = "run",
                                    markdownBlockPath = "block",
                                    markdownImage = "x".repeat(600),
                                    initiallyPositioned = true,
                                ),
                            initialFocusOnEntry = false,
                        )
                        .also {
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
                    nav.value =
                        WorkspaceNavigation(
                            artifacts =
                                ArtifactsDestination(
                                    sourceId = "source",
                                    searchResultId = unsafeId,
                                ),
                        )
                    host.visit =
                        ConversationFindVisit(
                            transcript = null,
                            rows = emptyList(),
                            artifactCards = false,
                            restoreActionsFocus = false,
                            threadId = "thread",
                            initialQuery = "query",
                            initialFocusOnEntry = false,
                        )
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
            )) {
            assertFalse("Expected $omitted to be omitted", omitted in fields)
        }
    }

    @Test
    fun artifactPageRetainsMetadataAndResolvesPreviewKinds() {
        val imageOpening =
            ArtifactCatalogOpening(
                ArtifactQuery(ArtifactFilter.Images, "diagram"),
                ArtifactPreviewMode.Image,
            )
        val demoQuery = ArtifactQuery(ArtifactFilter.All, "demo")
        fun demoOpening(mode: ArtifactPreviewMode) = ArtifactCatalogOpening(demoQuery, mode)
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
                video.filter = ArtifactFilter.Files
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
                pptx.catalogOpening = demoOpening(ArtifactPreviewMode.Presentation)
            }
            restore { pages ->
                val (video, avatar, presentation, pptx) = pages
                assertEquals(ArtifactFilter.Files, video.filter)
                assertEquals("video", video.selectedId)
                assertEquals("source", video.restoreSourceArtifactId)
                assertEquals("picker", video.pickerArtifactId)
                assertEquals(DirectoryOpeningRow(5, 24), video.openingRow)
                assertEquals(
                    imageOpening.copy(mode = ArtifactPreviewMode.Video),
                    video.catalogOpening,
                )
                assertEquals(demoOpening(ArtifactPreviewMode.Video), avatar.catalogOpening)
                assertEquals(
                    demoOpening(ArtifactPreviewMode.Presentation),
                    presentation.catalogOpening,
                )
                assertEquals(demoOpening(ArtifactPreviewMode.Standard), pptx.catalogOpening)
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
    fun fullConversationAndWorkflowReturnHistoriesFitTheActivityBudget() {
        lateinit var links: MutableState<List<ConversationLinkReturn>>
        lateinit var workflows: MutableState<List<WorkflowChatReturn>>
        compose.setContent {
            val l = rememberConversationLinkReturns()
            val w = rememberWorkflowChatReturns()
            SideEffect {
                links = l
                workflows = w
            }
        }
        compose.runOnIdle {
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
                    ConversationLinkReturn(
                        nav,
                        id,
                        ConversationLinkSource("message:$id", ConversationAnchor(id, 15f)),
                        fromPreview = true,
                    )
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
    fun licenseSearchInputRoundTripsWithinLimitAndDropsOversizedQuery() {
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
    }

    @Test
    fun composerDestinationPanelRoundTripsThroughParcelAndDropsOversizedInput() {
        val raw = "  " + "x".repeat(ProjectNameLimit + 1) + "  "
        withParcel({ rememberComposerDestinationPanel("new:") }) {
            mutate { it.value = ComposerDestinationPanel.Picker }
            restore { panel ->
                assertEquals(ComposerDestinationPanel.Picker, panel.value)
                val editor =
                    ProjectCreationEditor(
                        restoreFocus = false,
                        initialName = raw,
                        initialSelection = TextRange(2, 6),
                    )
                editor.field.submitProjectName()
                panel.value = ComposerDestinationPanel.NewProject(editor)
            }
            restore { panel ->
                val f = (panel.value as ComposerDestinationPanel.NewProject).editor.field
                assertEquals(raw, f.input.text.toString())
                assertEquals(raw.trim(), f.overlongSubmission)
                assertEquals(TextRange(2, 6), f.input.selection)
                assertEquals(TextRange(2, 6), f.focusedSelection)
                val tooLong =
                    ProjectCreationEditor(
                        restoreFocus = false,
                        initialName = "x".repeat(ComposerProjectNameInputLimit + 1),
                    )
                panel.value = ComposerDestinationPanel.NewProject(tooLong)
            }
            restore { assertNull(it.value) }
        }
    }

    @Test
    fun cardsComposedDuringUncommittedSwipesDoNotFillSavedState() {
        var neighbors by mutableStateOf(1..240)
        compose.setContent {
            val positions = rememberForYouCardPositions()
            SideEffect { positions.open("selected") }
            positions.Content("selected") { rememberScrollState() }
            // Batch the adjacent pages that would be composed and discarded across deck refreshes.
            for (page in neighbors) {
                val id = "00000000-0000-4000-8000-${page.toString().padStart(12, '0')}"
                key(id) {
                    positions.Content(id) {
                        rememberScrollState()
                        rememberForYouFocusReturn()
                    }
                }
            }
        }
        compose.runOnIdle { neighbors = IntRange.EMPTY }
        compose.runOnIdle { verifySavedState(compose.activity) }
    }

    @Test
    fun workflowDraftDetourRestoresPromotesAndDropsInMemoryOnlyLinks() {
        val restoration = StateRestorationTester(compose)
        lateinit var navigation: HubArtifactNavigation
        restoration.setContent {
            val state = rememberHubArtifactNavigation { null }
            SideEffect { navigation = state }
        }
        compose.runOnIdle {
            val original = navigation.active
            original.page.filter = ArtifactFilter.Images
            original.page.selectedId = "image"
            navigation.suspendForWorkflowDraft("image")
            assertNotSame(original.previews, navigation.active.previews)
            navigation.active.page.filter = ArtifactFilter.Files
            navigation.active.page.selectedId = "file"
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertTrue(navigation.finishWorkflowDraft(currentId = "file", restore = true))
            assertEquals("image", navigation.active.page.selectedId)
            navigation.suspendForWorkflowDraft("image")
            val current = navigation.active
            current.page.filter = ArtifactFilter.Files
            current.page.selectedId = "file"
            assertTrue(navigation.finishWorkflowDraft(currentId = "file", restore = false))
            assertSame(current, navigation.active)
            assertEquals(ArtifactFilter.Files, current.page.filter)
            navigation.suspendForWorkflowDraft("file")
            assertEquals(null, navigation.active.page.selectedId)
            assertTrue(navigation.finishWorkflowDraft(currentId = null, restore = true))
            assertSame(current, navigation.active)

            navigation.active.page.selectedId = "https://pv-capability-slug.okou.app/"
            navigation.suspendForWorkflowDraft("https://pv-capability-slug.okou.app/")
            verifySavedState(compose.activity)
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertFalse(navigation.finishWorkflowDraft(currentId = null, restore = true))
            assertNull(navigation.active.page.selectedId)
        }
    }

    @Test
    fun retainsPreviewTracksActiveAndSuspendedDetourVisits() {
        lateinit var navigation: HubArtifactNavigation
        compose.setContent {
            val state = rememberHubArtifactNavigation { null }
            SideEffect { navigation = state }
        }
        compose.runOnIdle {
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

            val _ = navigation.finishWorkflowDraft(currentId = "detour-art", restore = true)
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
            if (mounted) {
                state.active.previews.Content("art-1", retain = { retained }) {
                    var count by rememberSaveable { mutableIntStateOf(0) }
                    Button(onClick = { count++ }) { Text("Preview $count") }
                }
            }
        }
        compose.onNodeWithText("Preview 0").performClick()
        compose.onNodeWithText("Preview 1").assertIsDisplayed()

        // Removing state while mounted must not orphan the live provider if the visit stays open.
        compose.runOnIdle { navigation.active.previews.removeState("art-1") }
        compose.runOnIdle { mounted = false }
        compose.runOnIdle { mounted = true }
        compose.onNodeWithText("Preview 1").assertIsDisplayed()

        // Detaching once unretained evicts saved state for future visits.
        compose.runOnIdle {
            retained = false
            mounted = false
        }
        compose.runOnIdle {
            retained = true
            mounted = true
        }
        compose.onNodeWithText("Preview 0").assertIsDisplayed()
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
                                    ConversationLinkSource(
                                        oversizedLinkKey,
                                        ConversationAnchor("event-1", 8f),
                                    ),
                            )
                        returns =
                            listOf(
                                ConversationLinkReturn(
                                    navigation = WorkspaceNavigation(WorkspaceTarget.Chat("c-1")),
                                    threadId = "c-1",
                                    source =
                                        ConversationLinkSource(
                                            oversizedLinkKey,
                                            ConversationAnchor("event-2", 4f),
                                        ),
                                ),
                            )
                    },
                ) {
                    Text("Save oversized keys")
                }
            }
        }
        compose.onNodeWithText("Save oversized keys").performClick()
        compose.runOnIdle { verifySavedState(compose.activity) }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals("ok", searchHost.visit.keyword)
            assertNull(searchHost.visit.pendingAnchor)
            assertNull(searchHost.visit.returnFocus.pending)
            assertEquals("wf-1", observedRoute.id)
            assertNull(observedRoute.triggerSource)
            assertEquals(1, observedReturns.size)
            assertEquals("", observedReturns.single().source.key)
            assertEquals(ConversationAnchor("event-2", 4f), observedReturns.single().source.anchor)
        }
    }

    @Test
    fun handOffComposerTracksTargetThreadInRecentPagesForEviction() {
        val restoration = StateRestorationTester(compose)
        lateinit var uiState: ConversationUiState
        restoration.setContent {
            val state = rememberConversationUiState()
            SideEffect { uiState = state }
        }
        compose.runOnIdle {
            uiState.handOffComposer(source = "new:", threadId = "thread-0")
            assertEquals("composer:new:", uiState.composerKey("thread-0"))
            assertEquals("composer:after-send:thread-0", uiState.composerKey("new:"))
            for (index in 1..SavedStatePolicy.CONVERSATION_STATES) {
                uiState.open("other-$index")
            }
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals("composer:thread-0", uiState.composerKey("thread-0"))
            assertEquals("composer:new:", uiState.composerKey("new:"))
        }
    }

    @Test
    fun localFileSaveTargetRoundTripsBoundedKeyAndDropsOversizedKeyOnSave() {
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

    @Composable
    private fun ThroughParcel(transform: (Any?) -> Any?, content: @Composable () -> Unit) {
        val parent = checkNotNull(LocalSaveableStateRegistry.current)
        val registry =
            remember(parent) {
                object : SaveableStateRegistry by parent {
                    override fun registerProvider(key: String, valueProvider: () -> Any?) =
                        parent.registerProvider(key) { parcelRoundTrip(transform(valueProvider())) }
                }
            }
        CompositionLocalProvider(LocalSaveableStateRegistry provides registry, content = content)
    }

    private fun parcelRoundTrip(value: Any?): Any? {
        val parcel = Parcel.obtain()
        return try {
            parcel.writeValue(value)
            parcel.setDataPosition(0)
            parcel.readValue(javaClass.classLoader)
        } finally {
            parcel.recycle()
        }
    }
}
