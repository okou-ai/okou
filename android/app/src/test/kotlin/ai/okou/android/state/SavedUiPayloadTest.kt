package ai.okou.android.state

import ai.okou.android.CommittedSearchInput
import ai.okou.android.TestOkouApplication
import ai.okou.android.artifacts.ArtifactFilter
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactPreviewMode
import ai.okou.android.artifacts.ArtifactQuery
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
import android.os.Bundle
import android.os.Parcel
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.text.input.setTextAndSelectAll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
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

    @Test
    fun externalResultsFollowTheLiveDraftWhenConfirmationComesAfterRecreation() {
        lateinit var selection: MutableState<AttachmentPickerSelection?>
        lateinit var camera: MutableState<PendingCameraCapture?>
        fun attach() {
            compose.activityRule.scenario.onActivity { activity ->
                activity.setContent {
                    val pickerState = rememberAttachmentPickerSelection()
                    val cameraState = rememberPendingCameraCapture()
                    SideEffect {
                        selection = pickerState
                        camera = cameraState
                    }
                }
            }
        }
        val followUp = FollowUpDraft("new:project")
        val draft = DraftInput("new:", "new:project").apply { bind(null, followUp) }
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
        val restoration = StateRestorationTester(compose)
        lateinit var selection: MutableState<AttachmentPickerSelection?>
        lateinit var camera: MutableState<PendingCameraCapture?>
        restoration.setContent {
            ThroughParcel {
                selection = rememberAttachmentPickerSelection()
                camera = rememberPendingCameraCapture()
            }
        }
        val followUp = FollowUpDraft("new:project")
        val draft = DraftInput("new:", "new:project").apply { bind(null, followUp) }
        compose.runOnIdle {
            selection.value = AttachmentPickerSelection(draft, null)
            camera.value = PendingCameraCapture("workspace", draft, "photo", "image.jpg", true)
            followUp.moveTo("created")
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            val file = checkNotNull(selection.value)
            val photo = checkNotNull(camera.value)
            for (restored in listOf(file.draft, photo.draft)) {
                assertNotSame(draft, restored)
                assertEquals("thread:created", restored.key)
                assertEquals("new:project", restored.source)
            }
            assertNull(file.replacing)
            assertTrue(photo.captured)
        }
    }

    @Test
    fun navigationAndReturnRecordsRoundTripNestedFieldsThroughParcel() {
        val navigation =
            WorkspaceNavigation(
                target = WorkspaceTarget.Chat("thread"),
                settings = SettingsDestination.Account,
                search = SearchRoute.OpenBeforeLink,
                artifacts =
                    ArtifactsDestination(
                        sourceId = "source",
                        searchResultId = "result",
                        searchResultMode = ArtifactPreviewMode.Presentation,
                    ),
                chatResourcesId = "resources",
                chatArtifactLink = "https://example.com/" + "x".repeat(520),
                chatArtifactFocusKey = "artifact:result",
                searchMessageAnchor = SearchMessageAnchor(41, 3..7),
                forYouReturnThread = "feed-thread",
                settingsReturnDirectly = true,
            )
        val expected = navigation.copy(chatArtifactLink = RetainedExternalImagePreview)
        val source = ConversationLinkSource("message", ConversationAnchor("anchor", 17.5f))
        val route =
            WorkflowsRoute(
                mode = WorkflowsMode.Directory,
                id = "workflow",
                tab = WorkflowTab.Automations,
                scope = WorkflowScope.Shared,
                draftReturn = WorkflowDraftReturn(WorkflowDraftAction.Use, true),
                sourceReturnRow = "workflow:row",
                triggerSource = source,
            )
        val link = ConversationLinkReturn(navigation, "linked", source, fromPreview = true)
        val restoration = StateRestorationTester(compose)
        lateinit var set: () -> Unit
        lateinit var verify: () -> Unit
        restoration.setContent {
            ThroughParcel {
                val workspace = rememberWorkspaceNavigation()
                val links = rememberConversationLinkReturns()
                val workflows = rememberWorkflowChatReturns()
                SideEffect {
                    set = {
                        workspace.value = navigation
                        links.value = listOf(link)
                        workflows.value = listOf(WorkflowChatReturn(navigation, route))
                    }
                    verify = {
                        assertEquals(expected, workspace.value)
                        assertEquals(listOf(link.copy(navigation = expected)), links.value)
                        assertEquals(listOf(WorkflowChatReturn(expected, route)), workflows.value)
                    }
                }
            }
        }
        compose.runOnIdle { set() }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { verify() }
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
        val restoration = StateRestorationTester(compose)
        lateinit var host: ConversationFindHost
        lateinit var codeState: MutableState<ConversationCodeVisit?>
        restoration.setContent {
            ThroughParcel {
                val find = rememberConversationFindHost()
                val reader = rememberConversationCodeVisit()
                SideEffect {
                    host = find
                    codeState = reader
                }
            }
        }
        compose.runOnIdle {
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
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals(code, codeState.value)
            val find = checkNotNull(host.visit)
            assertEquals("thread", find.threadId)
            assertEquals("query", find.input.text.toString())
            assertEquals(TextRange(1, 4), find.input.selection)
            assertEquals(2, find.position.firstVisibleItemIndex)
            assertEquals(29, find.position.firstVisibleItemScrollOffset)
            assertEquals("focused", find.focusedResult)
            assertEquals(DirectoryOpeningRow(3, 11), find.openingRow)
            assertTrue(find.restoreActionsFocus)
            assertTrue(find.focusOnEntry)
            assertTrue(find.needsSnapshot)
            val focus = checkNotNull(find.returnFocus.pending)
            assertEquals("return", focus.rowKey)
            assertEquals(InputMode.Keyboard, focus.inputMode)
            assertEquals(7, focus.previousIndex)
            assertEquals(13, focus.rowOffset)
            val target = checkNotNull(find.target)
            assertEquals("run", target.id)
            assertEquals("block", target.markdownBlockPath)
            assertTrue(target.isRun)
            assertEquals(6, target.bodyIndex)
            assertEquals("image", target.markdownImage)
            assertTrue(target.positioned)
        }
    }

    @Test
    fun artifactPageRetainsAllMetadataAndUsesTheResolvedPreviewKind() {
        val restoration = StateRestorationTester(compose)
        lateinit var page: ArtifactPageState
        restoration.setContent {
            ThroughParcel {
                val state = rememberArtifactPageState { ArtifactKind.Video }
                SideEffect { page = state }
            }
        }
        val opening =
            ArtifactCatalogOpening(
                ArtifactQuery(ArtifactFilter.Images, "diagram"),
                ArtifactPreviewMode.Image,
            )
        compose.runOnIdle {
            page.filter = ArtifactFilter.Files
            page.selectedId = "video"
            page.restoreSourceArtifactId = "source"
            page.pickerArtifactId = "picker"
            page.openingRow = DirectoryOpeningRow(5, 24)
            page.catalogOpening = opening
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals(ArtifactFilter.Files, page.filter)
            assertEquals("video", page.selectedId)
            assertEquals("source", page.restoreSourceArtifactId)
            assertEquals("picker", page.pickerArtifactId)
            assertEquals(DirectoryOpeningRow(5, 24), page.openingRow)
            assertEquals(opening.copy(mode = ArtifactPreviewMode.Video), page.catalogOpening)
        }
    }

    @Test
    fun artifactPageResolvesAvatarAsVideoAndSeparatesHostedFromFilePresentations() {
        val restoration = StateRestorationTester(compose)
        lateinit var avatarPage: ArtifactPageState
        lateinit var presentationPage: ArtifactPageState
        lateinit var pptxFilePage: ArtifactPageState
        restoration.setContent {
            ThroughParcel {
                val avatar = rememberArtifactPageState { ArtifactKind.Avatar }
                val presentation = rememberArtifactPageState { ArtifactKind.Presentation }
                val pptxFile = rememberArtifactPageState { ArtifactKind.PresentationFile }
                SideEffect {
                    avatarPage = avatar
                    presentationPage = presentation
                    pptxFilePage = pptxFile
                }
            }
        }
        val query = ArtifactQuery(ArtifactFilter.All, "demo")
        compose.runOnIdle {
            avatarPage.selectedId = "avatar-1"
            avatarPage.catalogOpening = ArtifactCatalogOpening(query)
            presentationPage.selectedId = "slides-1"
            presentationPage.catalogOpening = ArtifactCatalogOpening(query)
            pptxFilePage.selectedId = "pptx-1"
            pptxFilePage.catalogOpening =
                ArtifactCatalogOpening(query, ArtifactPreviewMode.Presentation)
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals(
                ArtifactCatalogOpening(query, ArtifactPreviewMode.Video),
                avatarPage.catalogOpening,
            )
            assertEquals(
                ArtifactCatalogOpening(query, ArtifactPreviewMode.Presentation),
                presentationPage.catalogOpening,
            )
            assertEquals(
                ArtifactCatalogOpening(query, ArtifactPreviewMode.Standard),
                pptxFilePage.catalogOpening,
            )
        }
    }

    @Test
    fun legacyBooleanSavedBundlesRestorePreviewModes() {
        val restoration = StateRestorationTester(compose)
        val query = ArtifactQuery(ArtifactFilter.All, "demo")
        lateinit var workspace: MutableState<WorkspaceNavigation>
        lateinit var page: ArtifactPageState
        var legacyNavKey: String? = null
        var legacyPageKey: String? = null
        var transformedNav = false
        var transformedPage = false
        fun rewriteLegacyMap(saved: Map<*, *>): Map<Any?, Any?> {
            val copy = HashMap<Any?, Any?>(saved)
            if (copy["hasArtifacts"] == true) {
                copy.remove("artifactOpening")
                legacyNavKey?.let { copy[it] = true }
                transformedNav = true
            }
            if (copy["openingFilter"] != null) {
                copy.remove("openingMode")
                legacyPageKey?.let { copy[it] = true }
                transformedPage = true
            }
            return copy
        }
        restoration.setContent {
            ThroughParcel(
                transform = { saved ->
                    val rawMap =
                        when (saved) {
                            is Map<*, *> -> saved
                            is MutableState<*> -> saved.value as? Map<*, *>
                            else -> null
                        }
                    when {
                        rawMap == null -> saved
                        saved is MutableState<*> -> mutableStateOf(rewriteLegacyMap(rawMap))
                        else -> rewriteLegacyMap(rawMap)
                    }
                },
            ) {
                val nav = rememberWorkspaceNavigation()
                val artifactPage = rememberArtifactPageState()
                SideEffect {
                    workspace = nav
                    page = artifactPage
                }
            }
        }
        val cases =
            listOf(
                Triple("artifactIsImage", "openingImage", ArtifactPreviewMode.Image),
                Triple("artifactIsVideo", "openingVideo", ArtifactPreviewMode.Video),
                Triple("artifactIsPdf", "openingPdf", ArtifactPreviewMode.Pdf),
                Triple(
                    "artifactIsPresentation",
                    "openingPresentation",
                    ArtifactPreviewMode.Presentation,
                ),
                Triple(null, null, ArtifactPreviewMode.Standard),
            )
        for ((navKey, pageKey, expected) in cases) {
            compose.runOnIdle {
                legacyNavKey = navKey
                legacyPageKey = pageKey
                transformedNav = false
                transformedPage = false
                workspace.value =
                    WorkspaceNavigation(
                        artifacts =
                            ArtifactsDestination(sourceId = "source", searchResultId = "result"),
                    )
                page.selectedId = "result"
                page.catalogOpening = ArtifactCatalogOpening(query)
            }
            restoration.emulateSavedInstanceStateRestore()
            compose.runOnIdle {
                assertTrue(transformedNav)
                assertTrue(transformedPage)
                assertEquals(expected, workspace.value.artifacts?.searchResultMode)
                assertEquals(expected, page.catalogOpening?.mode)
            }
        }
    }

    @Test
    fun imageViewerStateRoundTripsViewpointAndRestoresLegacyBundles() {
        val restoration = StateRestorationTester(compose)
        val expected = ArtifactImageViewpoint(2.5f, 0.4f, 0.6f)
        lateinit var viewer: ArtifactImageViewerState
        var current: ArtifactImageViewpoint? = expected
        var overrideSaved: List<Any>? = null
        restoration.setContent {
            ThroughParcel(transform = { saved -> overrideSaved ?: saved }) {
                val state = rememberArtifactImageViewerState { current }
                SideEffect { viewer = state }
            }
        }

        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertEquals(expected, viewer.pendingViewpoint) }

        compose.runOnIdle {
            current = null
            viewer.pendingViewpoint = null
            overrideSaved = listOf(true, expected.scale, expected.centerX, expected.centerY)
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertEquals(expected, viewer.pendingViewpoint) }

        compose.runOnIdle {
            viewer.pendingViewpoint = null
            overrideSaved = listOf(true)
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertNull(viewer.pendingViewpoint) }

        compose.runOnIdle {
            viewer.pendingViewpoint = null
            overrideSaved = listOf(1.5f, 10f, 20f, true)
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertNull(viewer.pendingViewpoint) }

        compose.runOnIdle {
            viewer.pendingViewpoint = null
            overrideSaved = null
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertNull(viewer.pendingViewpoint) }
    }

    @Test
    fun fullConversationAndWorkflowReturnHistoriesFitTheActivityBudget() {
        lateinit var links: MutableState<List<ConversationLinkReturn>>
        lateinit var workflows: MutableState<List<WorkflowChatReturn>>
        compose.setContent {
            val linkReturns = rememberConversationLinkReturns()
            val workflowReturns = rememberWorkflowChatReturns()
            SideEffect {
                links = linkReturns
                workflows = workflowReturns
            }
        }
        compose.runOnIdle {
            val visits =
                List(16) { index ->
                    val id = "10000000-0000-4000-8000-" + index.toString().padStart(12, '0')
                    val navigation =
                        WorkspaceNavigation(
                            target = WorkspaceTarget.Chat(id),
                            chatResourcesId = id,
                            chatArtifactLink = "https://api.okou.ai/artifacts/$id",
                            chatArtifactFocusKey = "artifact:$id",
                            searchMessageAnchor = SearchMessageAnchor(23, 1..8),
                        )
                    val source = ConversationLinkSource("message:$id", ConversationAnchor(id, 15f))
                    ConversationLinkReturn(navigation, id, source, fromPreview = true)
                }
            links.value = visits
            workflows.value = visits.map { visit ->
                WorkflowChatReturn(
                    visit.navigation,
                    WorkflowsRoute(
                        mode = WorkflowsMode.Chat,
                        id = visit.threadId,
                        triggerSource = visit.source,
                    ),
                )
            }
            val saved = Bundle()
            InstrumentationRegistry.getInstrumentation()
                .callActivityOnSaveInstanceState(compose.activity, saved)
            SavedStatePolicy.verify(saved)
        }
    }

    @Test
    fun licenseSearchInputRoundTripsWithinLimitAndDropsOversizedQuery() {
        val restoration = StateRestorationTester(compose)
        lateinit var search: CommittedSearchInput
        restoration.setContent {
            ThroughParcel {
                val input = rememberLicenseSearchInput()
                SideEffect { search = input }
            }
        }
        compose.runOnIdle {
            search.state.edit {
                replace(0, length, "commonmark")
                selection = TextRange(2, 6)
            }
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals("commonmark", search.state.text.toString())
            assertEquals("commonmark", search.committedText)
            assertEquals(TextRange(2, 6), search.state.selection)
            search.state.setTextAndSelectAll("x".repeat(300))
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals("", search.state.text.toString())
            assertEquals("", search.committedText)
        }
    }

    @Test
    fun composerDestinationPanelRoundTripsThroughParcelAndDropsOversizedInput() {
        val restoration = StateRestorationTester(compose)
        lateinit var panel: MutableState<ComposerDestinationPanel?>
        restoration.setContent {
            ThroughParcel {
                val state = rememberComposerDestinationPanel("new:")
                SideEffect { panel = state }
            }
        }
        compose.runOnIdle { panel.value = ComposerDestinationPanel.Picker }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals(ComposerDestinationPanel.Picker, panel.value)
            val raw = "  " + "x".repeat(ProjectNameLimit + 1) + "  "
            val editor =
                ProjectCreationEditor(
                    restoreFocus = false,
                    initialName = raw,
                    initialSelection = TextRange(2, 6),
                )
            editor.field.submitProjectName()
            panel.value = ComposerDestinationPanel.NewProject(editor)
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            val restored = panel.value as ComposerDestinationPanel.NewProject
            val expected = "  " + "x".repeat(ProjectNameLimit + 1) + "  "
            assertEquals(expected, restored.editor.field.input.text.toString())
            assertEquals(TextRange(2, 6), restored.editor.field.input.selection)
            assertEquals(TextRange(2, 6), restored.editor.field.focusedSelection)
            assertEquals(expected.trim(), restored.editor.field.overlongSubmission)

            panel.value =
                ComposerDestinationPanel.NewProject(
                    ProjectCreationEditor(
                        restoreFocus = false,
                        initialName = "x".repeat(ComposerProjectNameInputLimit + 1),
                    ),
                )
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertNull(panel.value) }
    }

    @Composable
    private fun ThroughParcel(
        transform: (Any?) -> Any? = { it },
        content: @Composable () -> Unit,
    ) {
        val parent = checkNotNull(LocalSaveableStateRegistry.current)
        val registry =
            remember(parent) {
                object : SaveableStateRegistry by parent {
                    override fun registerProvider(
                        key: String,
                        valueProvider: () -> Any?,
                    ): SaveableStateRegistry.Entry =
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
