package ai.okou.android.state

import ai.okou.android.TestOkouApplication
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
import android.os.Bundle
import android.os.Parcel
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.setTextAndSelectAll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun navigationAndReturnRecordsRoundTripNestedFieldsThroughParcel() {
        val nav =
            WorkspaceNavigation(
                target = WorkspaceTarget.Chat("thread"),
                settings = SettingsDestination.Account,
                search = SearchRoute.OpenBeforeLink,
                artifacts =
                    ArtifactsDestination("source", "result", ArtifactPreviewMode.Presentation),
                chatResourcesId = "resources",
                chatArtifactLink = "https://example.com/" + "x".repeat(520),
                chatArtifactFocusKey = "artifact:result",
                searchMessageAnchor = SearchMessageAnchor(41, 3..7),
                forYouReturnThread = "feed-thread",
                settingsReturnDirectly = true,
                creditUsageFromBalance = true,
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
            }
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
        withParcel({ rememberConversationFindHost() to rememberConversationCodeVisit() }) {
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
    fun artifactPageRetainsAllMetadataAndUsesTheResolvedPreviewKind() {
        val opening =
            ArtifactCatalogOpening(
                ArtifactQuery(ArtifactFilter.Images, "diagram"),
                ArtifactPreviewMode.Image,
            )
        withParcel({ rememberArtifactPageState { ArtifactKind.Video } }) {
            mutate { page ->
                page.filter = ArtifactFilter.Files
                page.selectedId = "video"
                page.restoreSourceArtifactId = "source"
                page.pickerArtifactId = "picker"
                page.openingRow = DirectoryOpeningRow(5, 24)
                page.catalogOpening = opening
            }
            restore { p ->
                assertEquals(ArtifactFilter.Files, p.filter)
                assertEquals("video", p.selectedId)
                assertEquals("source", p.restoreSourceArtifactId)
                assertEquals("picker", p.pickerArtifactId)
                assertEquals(DirectoryOpeningRow(5, 24), p.openingRow)
                assertEquals(opening.copy(mode = ArtifactPreviewMode.Video), p.catalogOpening)
            }
        }
    }

    @Test
    fun artifactPageResolvesAvatarAsVideoAndSeparatesHostedFromFilePresentations() {
        val query = ArtifactQuery(ArtifactFilter.All, "demo")
        fun open(mode: ArtifactPreviewMode) = ArtifactCatalogOpening(query, mode)
        withParcel({
            Triple(
                rememberArtifactPageState { ArtifactKind.Avatar },
                rememberArtifactPageState { ArtifactKind.Presentation },
                rememberArtifactPageState { ArtifactKind.PresentationFile },
            )
        }) {
            mutate { (avatar, presentation, pptx) ->
                avatar.selectedId = "avatar-1"
                avatar.catalogOpening = ArtifactCatalogOpening(query)
                presentation.selectedId = "slides-1"
                presentation.catalogOpening = ArtifactCatalogOpening(query)
                pptx.selectedId = "pptx-1"
                pptx.catalogOpening = open(ArtifactPreviewMode.Presentation)
            }
            restore { (avatar, presentation, pptx) ->
                assertEquals(open(ArtifactPreviewMode.Video), avatar.catalogOpening)
                assertEquals(open(ArtifactPreviewMode.Presentation), presentation.catalogOpening)
                assertEquals(open(ArtifactPreviewMode.Standard), pptx.catalogOpening)
            }
        }
    }

    @Test
    fun legacyBooleanSavedBundlesRestorePreviewModes() {
        val query = ArtifactQuery(ArtifactFilter.All, "demo")
        var legacySuffix: String? = null
        var transformedNav = false
        var transformedPage = false
        fun rewrite(saved: Map<*, *>): Map<Any?, Any?> {
            val copy = HashMap<Any?, Any?>(saved)
            val suffix = legacySuffix
            if (copy["hasArtifacts"] == true) {
                copy.remove("artifactOpening")
                if (suffix != null) copy["artifactIs$suffix"] = true
                transformedNav = true
            }
            if (copy["openingFilter"] != null) {
                copy.remove("openingMode")
                if (suffix != null) copy["opening$suffix"] = true
                transformedPage = true
            }
            return copy
        }
        withParcel(
            { rememberWorkspaceNavigation() to rememberArtifactPageState() },
            transform = { saved ->
                when (saved) {
                    is Map<*, *> -> rewrite(saved)
                    is MutableState<*> ->
                        (saved.value as? Map<*, *>)?.let { mutableStateOf(rewrite(it)) } ?: saved
                    else -> saved
                }
            },
        ) {
            val cases =
                listOf(
                    "Image" to ArtifactPreviewMode.Image,
                    "Video" to ArtifactPreviewMode.Video,
                    "Pdf" to ArtifactPreviewMode.Pdf,
                    "Presentation" to ArtifactPreviewMode.Presentation,
                    null to ArtifactPreviewMode.Standard,
                )
            for ((suffix, expected) in cases) {
                mutate { (workspace, page) ->
                    legacySuffix = suffix
                    transformedNav = false
                    transformedPage = false
                    workspace.value =
                        WorkspaceNavigation(artifacts = ArtifactsDestination("source", "result"))
                    page.selectedId = "result"
                    page.catalogOpening = ArtifactCatalogOpening(query)
                }
                restore { (workspace, page) ->
                    val label = expected.name
                    assertTrue("$label: nav", transformedNav)
                    assertTrue("$label: page", transformedPage)
                    assertEquals(label, expected, workspace.value.artifacts?.searchResultMode)
                    assertEquals(label, expected, page.catalogOpening?.mode)
                }
            }
        }
    }

    @Test
    fun imageViewerStateRoundTripsViewpointAndRestoresLegacyBundles() {
        val expected = ArtifactImageViewpoint(2.5f, 0.4f, 0.6f)
        var current: ArtifactImageViewpoint? = expected
        var overrideSaved: List<Any>? = null
        withParcel(
            { rememberArtifactImageViewerState { current } },
            transform = { overrideSaved ?: it },
        ) {
            restore { assertEquals(expected, it.pendingViewpoint) }
            fun check(label: String, saved: List<Any>?, want: ArtifactImageViewpoint?) {
                mutate { v ->
                    current = null
                    v.pendingViewpoint = null
                    overrideSaved = saved
                }
                restore { assertEquals(label, want, it.pendingViewpoint) }
            }
            check(
                "legacy 4-tuple",
                listOf(true, expected.scale, expected.centerX, expected.centerY),
                expected,
            )
            check("truncated legacy", listOf(true), null)
            check("wrong order", listOf(1.5f, 10f, 20f, true), null)
            check("null viewpoint", null, null)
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
            val saved = Bundle()
            InstrumentationRegistry.getInstrumentation()
                .callActivityOnSaveInstanceState(compose.activity, saved)
            SavedStatePolicy.verify(saved)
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
        compose.runOnIdle {
            val saved = Bundle()
            InstrumentationRegistry.getInstrumentation()
                .callActivityOnSaveInstanceState(compose.activity, saved)
            SavedStatePolicy.verify(saved)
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
