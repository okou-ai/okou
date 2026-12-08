package ai.okou.android.state

import ai.okou.android.TestOkouApplication
import ai.okou.android.artifacts.ArtifactFilter
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.artifacts.ArtifactQuery
import ai.okou.android.chat.ConversationAnchor
import ai.okou.android.chat.ConversationCodeTarget
import ai.okou.android.chat.ConversationCodeVisit
import ai.okou.android.chat.ConversationFindTarget
import ai.okou.android.chat.ConversationFindVisit
import ai.okou.android.chat.ConversationLinkSource
import ai.okou.android.chat.SearchMessageAnchor
import ai.okou.android.chat.WorkspaceSearchType
import android.os.Bundle
import android.os.Parcel
import androidx.activity.ComponentActivity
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
    fun navigationAndReturnRecordsRoundTripNestedFieldsThroughParcel() {
        val navigation =
            WorkspaceNavigation(
                target = WorkspaceTarget.Chat("thread"),
                settings = SettingsDestination.Account,
                search = SearchRoute.OpenBeforeLink,
                artifacts = ArtifactsDestination("source", "result", true, true),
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
        val opening = ArtifactCatalogOpening(ArtifactQuery(ArtifactFilter.Images, "diagram"), true)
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
            assertEquals(opening.copy(isImage = false, isVideo = true), page.catalogOpening)
        }
    }

    @Test
    fun olderPositionalNavigationAndWorkflowCanRestoreInsideReturnRecords() {
        val navigation = arrayListOf("chat", "thread", true, "Open", true, "source")
        val route = arrayListOf("Directory", "workflow", "Automations", "Private", "Create", "true")
        val expected =
            WorkspaceNavigation(
                target = WorkspaceTarget.Chat("thread"),
                settings = SettingsDestination.Overview,
                search = SearchRoute.Open,
                artifacts = ArtifactsDestination(sourceId = "source"),
            )
        lateinit var checkRestored: () -> Unit
        compose.setContent {
            WithLegacyState(mutableStateOf(arrayListOf(arrayListOf(navigation, route)))) {
                val workflows = rememberWorkflowChatReturns()
                WithLegacyState(
                    mutableStateOf(
                        arrayListOf(arrayListOf(navigation, "linked", "key", "event", 3f)),
                    ),
                ) {
                    val links = rememberConversationLinkReturns()
                    SideEffect {
                        checkRestored = {
                            assertEquals(
                                listOf(
                                    WorkflowChatReturn(
                                        expected,
                                        WorkflowsRoute(
                                            mode = WorkflowsMode.Directory,
                                            id = "workflow",
                                            tab = WorkflowTab.Automations,
                                            scope = WorkflowScope.Private,
                                            draftReturn =
                                                WorkflowDraftReturn(
                                                    WorkflowDraftAction.Create,
                                                    true,
                                                ),
                                        ),
                                    ),
                                ),
                                workflows.value,
                            )
                            assertEquals(
                                listOf(
                                    ConversationLinkReturn(
                                        expected,
                                        "linked",
                                        ConversationLinkSource(
                                            "key",
                                            ConversationAnchor("event", 3f),
                                        ),
                                    ),
                                ),
                                links.value,
                            )
                        }
                    }
                }
            }
        }
        compose.runOnIdle { checkRestored() }
    }

    @Test
    fun legacyTypeOnlySearchAndArtifactSlotsRetainTheirDefaults() {
        lateinit var checkRestored: () -> Unit
        compose.setContent {
            WithLegacyState(arrayListOf("", 0, 0, "", 0, "Artifacts")) {
                val search = rememberChatSearchState()
                WithLegacyState(
                    arrayListOf(
                        "Files",
                        "selected",
                        "retired-row",
                        true,
                        "picker",
                        3,
                        "Images",
                        "query",
                        true,
                    ),
                ) {
                    val page = rememberArtifactPageState()
                    SideEffect {
                        checkRestored = {
                            assertEquals(WorkspaceSearchType.Artifacts, search.type)
                            assertEquals("", search.input.text.toString())
                            assertEquals(ArtifactFilter.Files, page.filter)
                            assertEquals("selected", page.selectedId)
                            assertEquals(null, page.restoreSourceArtifactId)
                            assertEquals("picker", page.pickerArtifactId)
                            assertEquals(DirectoryOpeningRow(3, null), page.openingRow)
                            assertEquals(
                                ArtifactCatalogOpening(
                                    ArtifactQuery(ArtifactFilter.Images, "query"),
                                    true,
                                ),
                                page.catalogOpening,
                            )
                        }
                    }
                }
            }
        }
        compose.runOnIdle { checkRestored() }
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

    @Composable
    private fun WithLegacyState(value: Any, content: @Composable () -> Unit) {
        val registry = remember {
            object : SaveableStateRegistry by SaveableStateRegistry(null, { true }) {
                private var restored: Any? = value

                override fun consumeRestored(key: String): Any? = restored.also { restored = null }
            }
        }
        CompositionLocalProvider(LocalSaveableStateRegistry provides registry, content = content)
    }

    @Composable
    private fun ThroughParcel(content: @Composable () -> Unit) {
        val parent = checkNotNull(LocalSaveableStateRegistry.current)
        val registry =
            remember(parent) {
                object : SaveableStateRegistry by parent {
                    override fun registerProvider(
                        key: String,
                        valueProvider: () -> Any?,
                    ): SaveableStateRegistry.Entry =
                        parent.registerProvider(key) { parcelRoundTrip(valueProvider()) }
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
