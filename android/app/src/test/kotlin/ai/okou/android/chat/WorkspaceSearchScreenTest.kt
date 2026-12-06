package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.artifacts.ArtifactKind
import ai.okou.android.resolvePalette
import ai.okou.android.state.ChatSearchState
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeMark
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
class WorkspaceSearchScreenTest {
    private val animationScale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = animationScale.floatValue
        }
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun focusedSearchUsesTheSameMaterialSurfaceAndBounds() {
        val search = ChatSearchState(TextFieldValue("Launch"))
        var closed = false
        compose.setContent {
            OkouTheme(false) {
                WorkspaceSearchScreen(
                    state = ChatListUiState(confirmedAt = 1),
                    search = search,
                    widthDp = 400,
                    listWidth = null,
                    focusOnEntry = false,
                    onFocused = {},
                    onClose = { closed = true },
                    onOpen = {},
                )
            }
        }

        val bar = compose.onNodeWithTag("chat_search_bar")
        val barBounds = bar.getUnclippedBoundsInRoot()
        assertEquals(16.dp, barBounds.left)
        assertEquals(400.dp - 16.dp, barBounds.right)
        assertEquals(56.dp, barBounds.bottom - barBounds.top)
        val field = compose.onNodeWithTag("chat_search_query")
        val bounds = field.getUnclippedBoundsInRoot()
        assertEquals(56.dp, bounds.bottom - bounds.top)
        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        fun assertSurface() {
            val pixels = field.captureToImage().toPixelMap()
            assertEquals(colors.surfaceContainerHigh.toArgb(), pixels[pixels.width / 2, 0].toArgb())
        }
        assertSurface()

        field.performSemanticsAction(SemanticsActions.RequestFocus)
        field.assertIsFocused()
        assertEquals(bounds, field.getUnclippedBoundsInRoot())
        assertEquals(barBounds, bar.getUnclippedBoundsInRoot())
        assertSurface()

        val back = compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        val backBounds = back.getUnclippedBoundsInRoot()
        assertTrue(backBounds.left >= barBounds.left && backBounds.right <= bounds.left)
        back.performClick()
        assertTrue(closed)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun messageMatchStaysVisibleInTwoLinesAtLargeFontScale() {
        val keyword = "发布排期图"
        val content = "背景".repeat(15) + keyword + "已更新"
        val start = content.indexOf(keyword)
        val hit = SearchMessageHit("chat", 23L, content, listOf(start until start + keyword.length))
        val search = ChatSearchState(TextFieldValue(keyword), type = WorkspaceSearchType.Messages)
        val chat =
            ConfirmedChat(
                id = "chat",
                title = "Release checklist",
                sortAt = "2026-11-26T00:00:00Z",
                createdAt = "2026-11-26T00:00:00Z",
                updatedAt = "2026-11-26T00:00:00Z",
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, 2f),
            ) {
                OkouTheme(false) {
                    Box(Modifier.width(288.dp)) {
                        WorkspaceSearchScreen(
                            state =
                                ChatListUiState(confirmedAt = 1, threadsByRecency = listOf(chat)),
                            search = search,
                            widthDp = 288,
                            listWidth = null,
                            focusOnEntry = false,
                            onFocused = {},
                            onClose = {},
                            onOpen = {},
                            remote = WorkspaceSearchResults(keyword, SearchRead.Ready(listOf(hit))),
                        )
                    }
                }
            }
        }

        assertVisibleExcerptMatch(keyword)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun workflowPurposeMatchStaysVisibleInAllAndWorkflowsAtLargeFontScale() {
        val keyword = "发布排期图"
        val search = ChatSearchState(TextFieldValue(keyword))
        val lateMatch =
            SearchWorkflowHit(
                id = "release-review",
                name = "release-review",
                displayName = "上线复核",
                description = "背景".repeat(30) + keyword + "已更新",
                canUse = true,
            )
        val ordinaryPurpose = "汇总上线待办"
        val titleMatch =
            SearchWorkflowHit(
                id = "release-plan",
                name = "release-plan",
                displayName = keyword,
                description = ordinaryPurpose,
                canUse = true,
            )
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, 2f),
            ) {
                OkouTheme(false) {
                    Box(Modifier.width(288.dp)) {
                        WorkspaceSearchScreen(
                            state = ChatListUiState(confirmedAt = 1),
                            search = search,
                            widthDp = 288,
                            listWidth = null,
                            focusOnEntry = false,
                            onFocused = {},
                            onClose = {},
                            onOpen = {},
                            workflowResults = SearchRead.Ready(listOf(lateMatch, titleMatch)),
                            onOpenWorkflow = {},
                        )
                    }
                }
            }
        }

        assertVisibleExcerptMatch(keyword, contains = "已更新")
        compose.onNodeWithText(ordinaryPurpose, useUnmergedTree = true).assertIsDisplayed()

        compose
            .onNodeWithTag("search_type_Workflows")
            .performScrollTo()
            .performClick()
            .assertIsSelected()
        compose.onNodeWithTag("chat_search_query").assertTextContains(keyword)
        assertVisibleExcerptMatch(keyword, contains = "已更新")
        compose.onNodeWithText(ordinaryPurpose, useUnmergedTree = true).assertIsDisplayed()
    }

    private fun assertVisibleExcerptMatch(keyword: String, contains: String = keyword) {
        val excerpt =
            compose.onNode(
                hasText(contains, substring = true) and
                    hasAnyAncestor(hasTestTag("chat_search_results")),
                useUnmergedTree = true,
            )
        val layouts = mutableListOf<TextLayoutResult>()
        excerpt.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val text = layout.layoutInput.text
        val match = text.text.indexOf(keyword)
        assertTrue(layout.lineCount in 1..2)
        assertTrue(
            "Expected the keyword in the visible excerpt",
            match >= 0 &&
                match + keyword.length <=
                    layout.getLineEnd(layout.lineCount - 1, visibleEnd = true),
        )
        assertEquals(14.sp, layout.layoutInput.style.fontSize)
        assertEquals(20.sp, layout.layoutInput.style.lineHeight)
        val style = text.spanStyles.single()
        assertEquals(match, style.start)
        assertEquals(match + keyword.length, style.end)
        assertEquals(FontWeight.Bold, style.item.fontWeight)
        assertEquals(
            resolvePalette(UserPreferencesColorTheme.DEFAULT, false).onSurface,
            style.item.color,
        )
    }

    @Test
    fun aLateResultDoesNotTakeFocusFromTheSearchField() {
        val search =
            ChatSearchState(TextFieldValue("Release"), type = WorkspaceSearchType.Artifacts)
        val hit = SearchArtifactHit("report", "Release report", ArtifactKind.File)
        var artifacts by mutableStateOf<SearchRead<SearchArtifactHit>>(SearchRead.Loading)
        search.returnToResult("artifact:report", InputMode.Touch)
        compose.setContent {
            OkouTheme(false) {
                WorkspaceSearchScreen(
                    state = ChatListUiState(confirmedAt = 1),
                    search = search,
                    widthDp = 400,
                    listWidth = null,
                    focusOnEntry = false,
                    onFocused = {},
                    onClose = {},
                    onOpen = {},
                    remote = WorkspaceSearchResults("Release", artifacts = artifacts),
                    onOpenArtifact = { _, _ -> },
                )
            }
        }

        val input = compose.onNodeWithTag("chat_search_query")
        compose.runOnIdle { checkNotNull(search.returnFocus.pending) }
        input.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        compose.runOnIdle { artifacts = SearchRead.Ready(listOf(hit)) }

        compose.onNodeWithText(hit.title).assertIsDisplayed()
        input.assertIsFocused()
    }

    @Test
    fun returningToADelayedArtifactRestoresItsFocusAndOffset() {
        val search =
            ChatSearchState(TextFieldValue("Release"), type = WorkspaceSearchType.Artifacts)
        val hits =
            (1..22).map {
                SearchArtifactHit("artifact-$it", "Release brief $it", ArtifactKind.File)
            }
        val opened = hits[8]
        var artifacts by mutableStateOf<SearchRead<SearchArtifactHit>>(SearchRead.Ready(hits))
        var previewOpen by mutableStateOf(false)
        compose.setContent {
            OkouTheme(false) {
                if (!previewOpen) {
                    WorkspaceSearchScreen(
                        state = ChatListUiState(confirmedAt = 1),
                        search = search,
                        widthDp = 400,
                        listWidth = null,
                        focusOnEntry = false,
                        onFocused = {},
                        onClose = {},
                        onOpen = {},
                        remote = WorkspaceSearchResults("Release", artifacts = artifacts),
                        onOpenArtifact = { _, _ -> previewOpen = true },
                    )
                }
            }
        }

        compose.runOnIdle { search.position.requestScrollToItem(8, scrollOffset = 16) }
        val row = compose.onNodeWithText(opened.title).assertIsDisplayed()
        val originalBounds = row.getUnclippedBoundsInRoot()
        row.performClick()
        compose.runOnIdle {
            artifacts = SearchRead.Loading
            previewOpen = false
        }
        row.assertDoesNotExist()
        compose.runOnIdle { artifacts = SearchRead.Ready(hits) }

        row.assertIsDisplayed().assertIsFocused()
        assertEquals(originalBounds, row.getUnclippedBoundsInRoot())
    }

    @Test
    fun returningFromARemovedArtifactFocusesTheNearestArtifactResult() {
        val search =
            ChatSearchState(TextFieldValue("Release"), type = WorkspaceSearchType.Artifacts)
        val first = SearchArtifactHit("plan", "Release plan", ArtifactKind.File)
        val opened = SearchArtifactHit("report", "Release report", ArtifactKind.File)
        val next = SearchArtifactHit("website", "Release website", ArtifactKind.Website)
        var artifacts by mutableStateOf(listOf(first, opened, next))
        var previewOpen by mutableStateOf(false)
        compose.setContent {
            OkouTheme(false) {
                WorkspaceSearchScreen(
                    state = ChatListUiState(confirmedAt = 1),
                    search = search,
                    widthDp = 400,
                    listWidth = null,
                    focusOnEntry = false,
                    onFocused = {},
                    onClose = {},
                    onOpen = {},
                    remote =
                        WorkspaceSearchResults("Release", artifacts = SearchRead.Ready(artifacts)),
                    restoreResultFocus = !previewOpen,
                    onOpenArtifact = { _, _ -> previewOpen = true },
                )
            }
        }

        compose.onNodeWithText(opened.title).performClick()
        compose.runOnIdle {
            artifacts = listOf(first, next)
            previewOpen = false
        }

        compose.onNodeWithText(opened.title).assertDoesNotExist()
        compose.onNodeWithText(next.title).assertIsDisplayed().assertIsFocused()
        compose.onNodeWithTag("chat_search_query").assertTextContains("Release")
    }

    @Test
    fun artifactPageFailureScrollsWithTheResultsAndDoesNotMoveRowsDuringRetry() {
        val search =
            ChatSearchState(TextFieldValue("Release"), type = WorkspaceSearchType.Artifacts)
        val firstPage =
            (1..8).map {
                SearchArtifactHit("artifact-$it", "Release brief $it", ArtifactKind.File)
            }
        var remote by
            mutableStateOf(
                WorkspaceSearchResults(
                    "Release",
                    artifacts = SearchRead.Ready(firstPage, "next"),
                    artifactPaging = ArtifactSearchPaging.Loading,
                ),
            )
        compose.setContent {
            OkouTheme(false) {
                Box(Modifier.width(400.dp).height(320.dp)) {
                    WorkspaceSearchScreen(
                        state = ChatListUiState(confirmedAt = 1),
                        search = search,
                        widthDp = 400,
                        listWidth = null,
                        focusOnEntry = false,
                        onFocused = {},
                        onClose = {},
                        onOpen = {},
                        remote = remote,
                        onOpenArtifact = { _, _ -> },
                    )
                }
            }
        }

        val results = compose.onNodeWithTag("chat_search_results")
        val lastResult = compose.onNodeWithText(firstPage.last().title)
        val lastResultIndex = firstPage.size // Results follow the group heading.
        val tailIndex = lastResultIndex + 1
        results.performScrollToIndex(lastResultIndex)
        val originalBounds = lastResult.getUnclippedBoundsInRoot()
        compose.runOnIdle { remote = remote.copy(artifactPaging = ArtifactSearchPaging.Failed) }
        assertEquals(originalBounds, lastResult.getUnclippedBoundsInRoot())
        compose
            .onNodeWithText("Some search results are temporarily unavailable")
            .assertDoesNotExist()

        val failureLabel = "Temporarily unable to load more"
        val footer = compose.onNodeWithText(failureLabel)
        results.performScrollToIndex(tailIndex)
        footer.assert(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
        )
        assertEquals(
            12.dp,
            footer.getUnclippedBoundsInRoot().top - lastResult.getUnclippedBoundsInRoot().bottom,
        )

        results.performScrollToIndex(0)
        footer.assertDoesNotExist()
        results.performScrollToIndex(tailIndex)
        val lastResultAtTail = lastResult.getUnclippedBoundsInRoot()
        val footerAtTail = footer.getUnclippedBoundsInRoot()
        compose.runOnIdle { remote = remote.copy(artifactPaging = ArtifactSearchPaging.Retrying) }
        assertEquals(lastResultAtTail, lastResult.getUnclippedBoundsInRoot())
        assertEquals(footerAtTail, footer.getUnclippedBoundsInRoot())

        val newRow = SearchArtifactHit("next-artifact", "Release notes", ArtifactKind.File)
        compose.runOnIdle {
            remote =
                remote.copy(
                    artifacts = SearchRead.Ready(firstPage + newRow),
                    artifactPaging = ArtifactSearchPaging.Idle,
                )
        }
        footer.assertDoesNotExist()
        assertEquals(lastResultAtTail, lastResult.getUnclippedBoundsInRoot())
        results.performScrollToIndex(tailIndex)
        compose.onNodeWithText(newRow.title).assertIsDisplayed()
    }

    @Test
    fun artifactPaginationUsesItsOriginalDeadlineWhenSearchRemounts() {
        animationScale.floatValue = 0f
        val search =
            ChatSearchState(TextFieldValue("Release"), type = WorkspaceSearchType.Artifacts)
        val clock = TestTimeSource()
        val hit = SearchArtifactHit("artifact", "Release brief", ArtifactKind.File)
        val remote =
            WorkspaceSearchResults(
                "Release",
                artifacts = SearchRead.Ready(listOf(hit), "next"),
                artifactPaging = ArtifactSearchPaging.Loading,
                artifactPageStartedAt = clock.markNow(),
            )
        var showingSearch by mutableStateOf(true)
        clock += 160.milliseconds
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OkouTheme(false) {
                if (showingSearch) {
                    WorkspaceSearchScreen(
                        state = ChatListUiState(confirmedAt = 1),
                        search = search,
                        widthDp = 400,
                        listWidth = null,
                        focusOnEntry = false,
                        onFocused = {},
                        onClose = {},
                        onOpen = {},
                        remote = remote,
                        onOpenArtifact = { _, _ -> },
                    )
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        val progress = compose.onNodeWithContentDescription("Searching…")
        val row = compose.onNodeWithText(hit.title)
        row.assertIsDisplayed()
        progress.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(128)
        progress.assertIsDisplayed()

        compose.runOnIdle {
            showingSearch = false
            Snapshot.sendApplyNotifications()
        }
        compose.mainClock.advanceTimeByFrame()
        row.assertDoesNotExist()
        compose.runOnIdle {
            clock += 128.milliseconds
            showingSearch = true
            Snapshot.sendApplyNotifications()
        }
        compose.mainClock.advanceTimeByFrame()
        row.assertIsDisplayed()
        progress.assertIsDisplayed()
    }

    @Test
    fun shortcutsKeepTheKeywordAndMoveFocusToTheDestinationFilter() {
        val search = ChatSearchState(TextFieldValue("Launch"))
        val artifacts =
            List(5) { SearchArtifactHit("file-$it", "Launch file $it", ArtifactKind.File) }
        compose.setContent {
            OkouTheme(false) {
                Box(Modifier.width(280.dp)) {
                    val keyword = search.keyword
                    WorkspaceSearchScreen(
                        state = ChatListUiState(confirmedAt = 1),
                        search = search,
                        widthDp = 1000,
                        listWidth = 320,
                        focusOnEntry = false,
                        onFocused = {},
                        onClose = {},
                        onOpen = {},
                        remote =
                            WorkspaceSearchResults(
                                keyword,
                                messages = SearchRead.Ready(emptyList()),
                                artifacts =
                                    SearchRead.Ready(
                                        artifacts.filter { it.title.contains(keyword) },
                                    ),
                            ),
                        onOpenArtifact = { _, _ -> },
                    )
                }
            }
        }

        val all = compose.onNodeWithTag("search_type_All")
        val artifactTab = compose.onNodeWithTag("search_type_Artifacts")
        val query = compose.onNodeWithTag("chat_search_query")
        assertTrue(artifactTab.getUnclippedBoundsInRoot().right > 264.dp)
        val row = compose.onNode(hasText("Launch file 2") and hasClickAction()).assertIsDisplayed()
        val title = compose.onNodeWithText("Launch file 2", useUnmergedTree = true)
        assertEquals(all.getUnclippedBoundsInRoot().left, row.getUnclippedBoundsInRoot().left)
        assertEquals(
            all.getUnclippedBoundsInRoot().left + 16.dp,
            title.getUnclippedBoundsInRoot().left,
        )
        compose.onNodeWithText("Launch file 3").assertDoesNotExist()
        val viewAll = compose.onNodeWithContentDescription("View all Artifacts")
        val actionBounds = viewAll.getUnclippedBoundsInRoot()
        val resultsBounds = compose.onNodeWithTag("chat_search_results").getUnclippedBoundsInRoot()
        assertEquals(4.dp, resultsBounds.right - actionBounds.right)
        assertTrue(actionBounds.bottom - actionBounds.top >= 48.dp)
        assertTrue(actionBounds.right - actionBounds.left >= 48.dp)
        fun assertDefaultActionTypography(label: String) {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(label, useUnmergedTree = true).performSemanticsAction(
                SemanticsActions.GetTextLayoutResult,
            ) {
                it(layouts)
            }
            val style = layouts.single().layoutInput.style
            assertEquals(
                resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false).primary,
                style.color,
            )
            assertEquals(14.sp, style.fontSize)
            assertEquals(20.sp, style.lineHeight)
            assertEquals(FontWeight.Medium, style.fontWeight)
        }
        assertDefaultActionTypography("View all")
        viewAll.performClick()
        query.assertTextContains("Launch")
        artifactTab.assertIsSelected().assertIsFocused()
        assertTrue(artifactTab.getUnclippedBoundsInRoot().right <= 264.dp)
        compose.onNodeWithText("Launch file 4").assertIsDisplayed()

        compose.runOnIdle { search.edit(TextFieldValue("Missing")) }
        compose.onNodeWithText("No matching artifacts").assertIsDisplayed()
        assertDefaultActionTypography("Search all types")
        val recover = compose.onNode(hasText("Search all types") and hasClickAction())
        val recoveryBounds = recover.getUnclippedBoundsInRoot()
        assertTrue(recoveryBounds.bottom - recoveryBounds.top >= 48.dp)
        assertTrue(recoveryBounds.right - recoveryBounds.left >= 48.dp)
        recover.performClick()
        query.assertTextContains("Missing")
        all.assertIsSelected().assertIsFocused()
        assertEquals(16.dp, all.getUnclippedBoundsInRoot().left)
        compose.onNodeWithText("No matching results").assertIsDisplayed()
    }

    @Test
    fun aKeyboardFocusedFilterStaysVisibleWhenThePaneNarrows() {
        val search = ChatSearchState()
        var width by mutableStateOf(280.dp)
        compose.setContent {
            OkouTheme(false) {
                Box(Modifier.width(width)) {
                    WorkspaceSearchScreen(
                        state = ChatListUiState(confirmedAt = 1),
                        search = search,
                        widthDp = 1000,
                        listWidth = 320,
                        focusOnEntry = false,
                        onFocused = {},
                        onClose = {},
                        onOpen = {},
                    )
                }
            }
        }

        val all = compose.onNodeWithTag("search_type_All")
        val artifactTab = compose.onNodeWithTag("search_type_Artifacts")
        all.performSemanticsAction(SemanticsActions.RequestFocus)
        artifactTab.performSemanticsAction(SemanticsActions.RequestFocus)
        artifactTab.assertIsFocused()
        assertTrue(artifactTab.getUnclippedBoundsInRoot().right <= 264.dp)
        compose.runOnIdle { width = 256.dp }
        all.assertIsSelected()
        artifactTab.assertIsFocused()
        assertTrue(artifactTab.getUnclippedBoundsInRoot().right <= 240.dp)

        all.performSemanticsAction(SemanticsActions.RequestFocus)
        val workflowTab = compose.onNodeWithTag("search_type_Workflows")
        workflowTab.performSemanticsAction(SemanticsActions.RequestFocus)
        workflowTab.assertIsFocused()
        val end = workflowTab.getUnclippedBoundsInRoot().right
        assertTrue("The focused filter ends inside the fade at $end", end <= 240.dp)
    }

    @Test
    fun groupSpacingDependsOnTheDisplayedGroups() {
        val search = ChatSearchState(TextFieldValue("Launch"))
        val date = "2026-11-13T00:00:00Z"
        val chat =
            ConfirmedChat(
                id = "chat",
                title = "Launch plan",
                sortAt = date,
                createdAt = date,
                updatedAt = date,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
        var chats by mutableStateOf(emptyList<ConfirmedChat>())
        compose.setContent {
            OkouTheme(false) {
                WorkspaceSearchScreen(
                    state = ChatListUiState(confirmedAt = 1, threadsByRecency = chats),
                    search = search,
                    widthDp = 400,
                    listWidth = null,
                    focusOnEntry = false,
                    onFocused = {},
                    onClose = {},
                    onOpen = {},
                    remote =
                        WorkspaceSearchResults(
                            "Launch",
                            messages = SearchRead.Ready(emptyList()),
                            artifacts =
                                SearchRead.Ready(
                                    listOf(
                                        SearchArtifactHit(
                                            "file",
                                            "Launch brief",
                                            ArtifactKind.File,
                                        ),
                                    ),
                                ),
                        ),
                    onOpenArtifact = { _, _ -> },
                )
            }
        }

        val results = hasAnyAncestor(hasTestTag("chat_search_results"))
        val firstArtifactHeading = compose.onNode(hasText("Artifacts") and results)
        val firstHeadingBounds = firstArtifactHeading.getUnclippedBoundsInRoot()
        val resultsTop = compose.onNodeWithTag("chat_search_results").getUnclippedBoundsInRoot().top
        val filterTouchBottom =
            with(compose.density) {
                compose
                    .onNodeWithTag("search_type_All")
                    .fetchSemanticsNode()
                    .touchBoundsInRoot
                    .bottom
                    .toDp()
            }
        assertEquals(filterTouchBottom, resultsTop)
        assertEquals(8.dp, firstHeadingBounds.top - resultsTop)

        compose.runOnIdle { chats = listOf(chat) }
        val firstChatHeading = compose.onNode(hasText("Chats") and results)
        assertEquals(firstHeadingBounds.top, firstChatHeading.getUnclippedBoundsInRoot().top)
        val chatRow =
            compose.onNode(hasText("Launch plan") and hasClickAction()).getUnclippedBoundsInRoot()
        val chatTitle =
            compose.onNodeWithText("Launch plan", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals(56.dp, chatRow.bottom - chatRow.top)
        assertEquals(16.dp, chatTitle.left - chatRow.left)
        assertEquals(chatRow.left, firstChatHeading.getUnclippedBoundsInRoot().left)
        assertEquals(8.dp, chatRow.top - firstChatHeading.getUnclippedBoundsInRoot().bottom)
        assertEquals(
            16.dp,
            compose.onNodeWithTag("chat_search_results").getUnclippedBoundsInRoot().right -
                firstChatHeading.getUnclippedBoundsInRoot().right,
        )
        assertEquals(12.dp, firstArtifactHeading.getUnclippedBoundsInRoot().top - chatRow.bottom)
        val artifact =
            compose.onNode(hasText("Launch brief") and hasClickAction()).getUnclippedBoundsInRoot()
        assertTrue(artifact.bottom - artifact.top >= 72.dp)
    }

    @Test
    fun unavailableResultsReplaceTheSkeletonAndPreserveSearchConditions() {
        val search = ChatSearchState(TextFieldValue("Missing"))
        var chats by mutableStateOf(ChatListUiState(listPhase = ChatReadPhase.Loading))
        var remote by
            mutableStateOf(
                WorkspaceSearchResults(
                    "Missing",
                    messages = SearchRead.Failed,
                    artifacts = SearchRead.Failed,
                ),
            )
        var workflows by mutableStateOf<SearchRead<SearchWorkflowHit>>(SearchRead.Failed)
        compose.setContent {
            OkouTheme(false) {
                WorkspaceSearchScreen(
                    state = chats,
                    search = search,
                    widthDp = 400,
                    listWidth = null,
                    focusOnEntry = false,
                    onFocused = {},
                    onClose = {},
                    onOpen = {},
                    remote = remote,
                    workflowResults = workflows,
                    onOpenWorkflow = {},
                    onOpenArtifact = { _, _ -> },
                )
            }
        }

        val failure = compose.onNodeWithText("Temporarily unable to load")
        val partial = compose.onNodeWithTag("chat_search_feedback")
        val all = compose.onNodeWithTag("search_type_All")
        val query = compose.onNodeWithTag("chat_search_query")
        compose.mainClock.advanceTimeBy(280)
        compose.onNodeWithContentDescription("Loading chats…").assertIsDisplayed()
        failure.assertDoesNotExist()

        compose.runOnIdle {
            chats = ChatListUiState(listReadFailure = ChatListReadFailure.NeedsRetry)
        }
        failure.assertIsDisplayed()
        compose.onNodeWithContentDescription("Loading chats…").assertDoesNotExist()
        partial.assertDoesNotExist()

        compose.runOnIdle { chats = ChatListUiState(confirmedAt = 1) }
        failure.assertIsDisplayed()
        compose.onNodeWithText("No matching results").assertDoesNotExist()
        all.assertIsSelected()
        query.assertTextContains("Missing")

        compose.runOnIdle {
            chats = chats.copy(listReadFailure = ChatListReadFailure.NeedsRetry)
        }
        compose.onNodeWithTag("search_type_Chats").performClick()
        compose.onNodeWithText("No matching chats").assertDoesNotExist()
        partial.assertDoesNotExist()
        compose.runOnIdle {
            chats = chats.copy(listReadFailure = null)
            remote =
                WorkspaceSearchResults(
                    "Missing",
                    messages = SearchRead.Ready(emptyList()),
                    artifacts = SearchRead.Ready(emptyList()),
                )
        }
        compose.onNodeWithText("No matching chats").assertIsDisplayed()
        partial.assertDoesNotExist()
        compose.runOnIdle { workflows = SearchRead.Ready(emptyList()) }
        all.performClick()
        compose.onNodeWithText("No matching results").assertIsDisplayed()
        query.assertTextContains("Missing")

        val emptyMessages = compose.onNodeWithText("No matching messages")
        val emptyArt = compose.onNodeWithTag("content-empty-illustration")
        val skeleton = compose.onNodeWithContentDescription("Searching…")
        compose.runOnIdle {
            remote =
                remote.copy(
                    messages = SearchRead.Ready(emptyList(), refresh = SearchRefresh.Scheduled),
                )
        }
        compose.onNodeWithTag("search_type_Messages").performClick()
        compose.mainClock.advanceTimeBy(320)
        emptyMessages.assertDoesNotExist()
        emptyArt.assertDoesNotExist()
        skeleton.assertDoesNotExist()
        compose.runOnIdle {
            remote =
                remote.copy(
                    messages = SearchRead.Ready(emptyList(), refresh = SearchRefresh.Reading),
                )
        }
        emptyMessages.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(280)
        skeleton.assertIsDisplayed()
        compose.runOnIdle {
            remote =
                remote.copy(
                    messages = SearchRead.Ready(emptyList(), refresh = SearchRefresh.Failed),
                )
        }
        emptyMessages.assertDoesNotExist()
        failure.assertIsDisplayed()
        partial.assertDoesNotExist()
        skeleton.assertDoesNotExist()

        compose.onNodeWithTag("search_type_Chats").performClick()
        partial.assertDoesNotExist()
        compose.onNodeWithTag("search_type_Messages").performClick()
        failure.assertIsDisplayed()

        compose.runOnIdle { remote = remote.copy(messages = SearchRead.Ready(emptyList())) }
        emptyMessages.assertIsDisplayed()
        emptyArt.assertIsDisplayed()
        partial.assertDoesNotExist()
        compose.runOnIdle {
            remote =
                remote.copy(
                    messages = SearchRead.Ready(emptyList(), refresh = SearchRefresh.Reading),
                )
        }
        compose.mainClock.advanceTimeBy(280)
        emptyMessages.assertIsDisplayed()
        emptyArt.assertIsDisplayed()
        failure.assertDoesNotExist()
        compose.runOnIdle {
            remote =
                remote.copy(
                    messages = SearchRead.Ready(emptyList(), refresh = SearchRefresh.Failed),
                )
        }
        emptyMessages.assertDoesNotExist()
        emptyArt.assertDoesNotExist()
        failure.assertIsDisplayed()
        partial.assertDoesNotExist()
        skeleton.assertDoesNotExist()
        compose.onNodeWithTag("search_type_Messages").assertIsSelected()
        query.assertTextContains("Missing")

        compose.runOnIdle { remote = remote.copy(messages = SearchRead.Ready(emptyList())) }
        emptyMessages.assertIsDisplayed()
        failure.assertDoesNotExist()
        compose.runOnIdle { remote = remote.copy(messages = SearchRead.AccessLost) }
        emptyMessages.assertDoesNotExist()
        partial.assertDoesNotExist()
    }

    @Test
    fun coldRemoteReadSkipsFeedbackWhenTheResponseIsFast() {
        val readClock = TestTimeSource()
        val origin = readClock.markNow()
        val search =
            ChatSearchState(
                TextFieldValue("Launch"),
                type = WorkspaceSearchType.Messages,
                uptimeMillis = { origin.elapsedNow().inWholeMilliseconds },
            )
        var startedAt by mutableStateOf<TimeMark?>(null)
        var messages by mutableStateOf<SearchRead<SearchMessageHit>>(SearchRead.Scheduled)
        compose.setContent {
            OkouTheme(false) {
                WorkspaceSearchScreen(
                    state = ChatListUiState(confirmedAt = 1),
                    search = search,
                    widthDp = 400,
                    listWidth = null,
                    focusOnEntry = false,
                    onFocused = {},
                    onClose = {},
                    onOpen = {},
                    remote =
                        WorkspaceSearchResults(
                            search.keyword,
                            messages,
                            messagesReadStartedAt = startedAt,
                        ),
                )
            }
        }

        val skeleton = compose.onNodeWithContentDescription("Searching…")
        val empty = compose.onNodeWithText("No matching messages")
        compose.mainClock.advanceTimeBy(320)
        skeleton.assertDoesNotExist()
        empty.assertDoesNotExist()

        compose.runOnIdle {
            startedAt = readClock.markNow()
            messages = SearchRead.Loading
        }
        compose.mainClock.advanceTimeBy(96)
        skeleton.assertDoesNotExist()
        compose.runOnIdle {
            messages = SearchRead.Ready(emptyList())
            startedAt = null
        }
        empty.assertIsDisplayed()
        compose.mainClock.advanceTimeBy(280)
        skeleton.assertDoesNotExist()

        compose.runOnIdle {
            search.edit(TextFieldValue("Later"))
            readClock += 300.milliseconds
            startedAt = readClock.markNow()
            messages = SearchRead.Loading
        }
        skeleton.assertDoesNotExist()
        empty.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(280)
        skeleton.assertIsDisplayed()
    }

    @Test
    fun aLateMountKeepsTheDeadlineAndATypeChangeRestartsFeedbackForAnActiveRead() {
        animationScale.floatValue = 0f
        val readClock = TestTimeSource()
        val startedAt = readClock.markNow()
        val search =
            ChatSearchState(
                TextFieldValue("Launch"),
                type = WorkspaceSearchType.Messages,
                uptimeMillis = { startedAt.elapsedNow().inWholeMilliseconds },
            )
        val date = "2026-11-30T00:00:00Z"
        val chat =
            ConfirmedChat(
                id = "chat",
                title = "Launch plan",
                sortAt = date,
                createdAt = date,
                updatedAt = date,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
        var remote by
            mutableStateOf(
                WorkspaceSearchResults(
                    "Launch",
                    messages = SearchRead.Retrying,
                    messagesReadStartedAt = startedAt,
                ),
            )
        readClock += 260.milliseconds
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OkouTheme(false) {
                WorkspaceSearchScreen(
                    state = ChatListUiState(confirmedAt = 1, threadsByRecency = listOf(chat)),
                    search = search,
                    widthDp = 400,
                    listWidth = null,
                    focusOnEntry = false,
                    onFocused = {},
                    onClose = {},
                    onOpen = {},
                    remote = remote,
                )
            }
        }
        compose.mainClock.advanceTimeByFrame()
        val feedback = compose.onNodeWithContentDescription("Searching…")
        feedback.assertIsDisplayed()

        compose.runOnIdle {
            search.selectType(WorkspaceSearchType.All)
            Snapshot.sendApplyNotifications()
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("search_type_All").assertIsSelected()
        feedback.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(192)
        compose.onNodeWithText("Launch plan").assertIsDisplayed()
        feedback.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(128)
        feedback.assertIsDisplayed()

        val all = compose.onNodeWithTag("search_type_All")
        val chats = compose.onNodeWithTag("search_type_Chats")
        val selectAll =
            checkNotNull(all.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        val selectChats =
            checkNotNull(chats.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnIdle {
            readClock += 320.milliseconds
            // Dispatch both actions before the results have another frame.
            assertTrue(selectChats())
            assertTrue(selectAll())
            Snapshot.sendApplyNotifications()
        }
        compose.mainClock.advanceTimeByFrame()
        all.assertIsSelected()
        compose.onNodeWithText("Launch plan").assertIsDisplayed()
        feedback.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(192)
        feedback.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(128)
        feedback.assertIsDisplayed()

        compose.runOnIdle {
            readClock += 320.milliseconds
            search.edit(TextFieldValue("Replacement"))
            remote =
                WorkspaceSearchResults(
                    "Replacement",
                    messages = SearchRead.Loading,
                    messagesReadStartedAt = readClock.markNow(),
                )
            Snapshot.sendApplyNotifications()
        }
        compose.mainClock.advanceTimeByFrame()
        feedback.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(320)
        feedback.assertIsDisplayed()
    }

    @Test
    fun chatListRetryProgressWaitsAfterAFilterChangeWithLocalMatches() {
        val search = ChatSearchState(TextFieldValue("Launch"), uptimeMillis = { 0L })
        val date = "2026-11-30T00:00:00Z"
        val chat =
            ConfirmedChat(
                id = "chat",
                title = "Launch plan",
                sortAt = date,
                createdAt = date,
                updatedAt = date,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
        val list =
            ChatListUiState(
                confirmedAt = 1,
                threadsByRecency = listOf(chat),
                listReadFailure = ChatListReadFailure.Retrying,
                listRetryProgressVisible = true,
            )
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OkouTheme(false) {
                WorkspaceSearchScreen(
                    state = list,
                    search = search,
                    widthDp = 400,
                    listWidth = null,
                    focusOnEntry = false,
                    onFocused = {},
                    onClose = {},
                    onOpen = {},
                )
            }
        }
        compose.mainClock.advanceTimeByFrame()
        val progress = compose.onNodeWithContentDescription("Searching…")
        val row = compose.onNodeWithText("Launch plan")
        row.assertIsDisplayed()
        progress.assertIsDisplayed()

        compose.runOnIdle { search.selectType(WorkspaceSearchType.Chats) }
        compose.mainClock.advanceTimeByFrame()
        row.assertIsDisplayed()
        progress.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(192)
        progress.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(96)
        progress.assertIsDisplayed()
    }

    @Test
    fun theSkeletonStaysVisibleWhileResolvingChatsForMessageHits() {
        val search = ChatSearchState(TextFieldValue("Launch"), type = WorkspaceSearchType.Messages)
        val readClock = TestTimeSource()
        val hit = SearchMessageHit("chat", 23L, "Launch brief is ready", listOf(0..5))
        var chats by mutableStateOf(ChatListUiState(confirmedAt = 1))
        var remote by
            mutableStateOf(
                WorkspaceSearchResults(
                    search.keyword,
                    SearchRead.Loading,
                    messagesReadStartedAt = readClock.markNow(),
                ),
            )
        readClock += 260.milliseconds
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OkouTheme(false) {
                WorkspaceSearchScreen(
                    state = chats,
                    search = search,
                    widthDp = 400,
                    listWidth = null,
                    focusOnEntry = false,
                    onFocused = {},
                    onClose = {},
                    onOpen = {},
                    remote = remote,
                    resolveMessageChats = { awaitCancellation() },
                )
            }
        }
        compose.mainClock.advanceTimeByFrame()
        val skeleton = compose.onNodeWithContentDescription("Searching…")
        skeleton.assertIsDisplayed()

        compose.runOnIdle {
            remote =
                remote.copy(messages = SearchRead.Ready(listOf(hit)), messagesReadStartedAt = null)
        }
        compose.mainClock.advanceTimeByFrame()
        skeleton.assertIsDisplayed()

        compose.runOnIdle {
            chats =
                chats.copy(
                    listPhase = ChatReadPhase.Loading,
                    listSkeletonStartedAt = readClock.markNow(),
                )
        }
        compose.mainClock.advanceTimeByFrame()
        skeleton.assertIsDisplayed()

        val date = "2026-11-30T00:00:00Z"
        val chat =
            ConfirmedChat(
                id = hit.threadId,
                title = "Launch plan",
                sortAt = date,
                createdAt = date,
                updatedAt = date,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
        compose.runOnIdle {
            chats = ChatListUiState(confirmedAt = 2, threadsByRecency = listOf(chat))
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText(hit.content, useUnmergedTree = true).assertIsDisplayed()
        skeleton.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h400dp")
    fun emptySearchKeepsItsRecoveryActionWhenOnlyTextFits() {
        val search = ChatSearchState(TextFieldValue("Launch"), type = WorkspaceSearchType.Messages)
        var height by mutableStateOf(400.dp)
        var fontScale by mutableFloatStateOf(1f)
        compose.setContent {
            OkouTheme(false) {
                CompositionLocalProvider(
                    LocalDensity provides Density(LocalDensity.current.density, fontScale),
                ) {
                    Box(Modifier.height(height)) {
                        WorkspaceSearchScreen(
                            state = ChatListUiState(confirmedAt = 1),
                            search = search,
                            widthDp = 320,
                            listWidth = null,
                            focusOnEntry = false,
                            onFocused = {},
                            onClose = {},
                            onOpen = {},
                            remote =
                                WorkspaceSearchResults(
                                    "Launch",
                                    messages = SearchRead.Ready(emptyList()),
                                ),
                        )
                    }
                }
            }
        }

        val art = compose.onNodeWithTag("content-empty-illustration")
        val compact = art.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(91f, (compact.bottom - compact.top).value, 1f)

        compose.runOnIdle {
            height = 200.dp
            fontScale = 2f
        }
        art.assertDoesNotExist()
        compose.onNodeWithTag("chat_search_query").assertTextContains("Launch")
        val results = compose.onNodeWithTag("chat_search_results")
        val label = compose.onNodeWithText("No matching messages")
        results.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 160f) }
        val recover = compose.onNodeWithText("Search all types")
        recover.assertIsDisplayed()
        assertTrue(
            recover.getUnclippedBoundsInRoot().bottom <= results.getUnclippedBoundsInRoot().bottom,
        )
        assertTrue(label.getUnclippedBoundsInRoot().left < recover.getUnclippedBoundsInRoot().right)
        recover.performClick()
        compose.onNodeWithTag("search_type_All").assertIsSelected()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h400dp")
    fun unavailableStatusCanWrapAndScrollInAShortViewportAtLargeFontScale() {
        val search = ChatSearchState(TextFieldValue("Launch"), type = WorkspaceSearchType.Messages)
        var height by mutableStateOf(360.dp)
        compose.setContent {
            OkouTheme(false) {
                CompositionLocalProvider(
                    LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f),
                ) {
                    Box(Modifier.height(height)) {
                        WorkspaceSearchScreen(
                            state = ChatListUiState(),
                            search = search,
                            widthDp = 320,
                            listWidth = null,
                            focusOnEntry = false,
                            onFocused = {},
                            onClose = {},
                            onOpen = {},
                            remote = WorkspaceSearchResults("Launch", messages = SearchRead.Failed),
                        )
                    }
                }
            }
        }

        val label = compose.onNodeWithText("Temporarily unable to load").assertIsDisplayed()
        val fullLabelHeight = label.getUnclippedBoundsInRoot().let { it.bottom - it.top }
        compose.runOnIdle { height = 160.dp }

        val results = compose.onNodeWithTag("chat_search_results")
        val shortLabel = label.getUnclippedBoundsInRoot()
        assertEquals(fullLabelHeight, shortLabel.bottom - shortLabel.top)
        val viewportBottom = results.getUnclippedBoundsInRoot().bottom
        assertTrue(shortLabel.bottom > viewportBottom)
        results.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 160f) }
        assertTrue(label.getUnclippedBoundsInRoot().bottom < viewportBottom)
    }

    @Test
    fun partialFailureOverlaysResultsOnceAndWaitsForPendingSources() {
        val date = "2026-11-13T00:00:00Z"
        val chat =
            ConfirmedChat(
                id = "chat",
                title = "Launch plan",
                sortAt = date,
                createdAt = date,
                updatedAt = date,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
        val search = ChatSearchState(TextFieldValue("Launch"))
        var visible by mutableStateOf(true)
        var messages by mutableStateOf<SearchRead<SearchMessageHit>>(SearchRead.Scheduled)
        var artifacts by mutableStateOf<SearchRead<SearchArtifactHit>>(SearchRead.Failed)
        compose.setContent {
            OkouTheme(false) {
                if (visible) {
                    WorkspaceSearchScreen(
                        state = ChatListUiState(confirmedAt = 1, threadsByRecency = listOf(chat)),
                        search = search,
                        widthDp = 400,
                        listWidth = null,
                        focusOnEntry = false,
                        onFocused = {},
                        onClose = {},
                        onOpen = {},
                        remote = WorkspaceSearchResults("Launch", messages, artifacts),
                        workflowResults = SearchRead.Ready(emptyList()),
                        onOpenWorkflow = {},
                        onOpenArtifact = { _, _ -> },
                    )
                }
            }
        }

        val partial = compose.onNodeWithText("Some search results are temporarily unavailable")
        val progress = compose.onNodeWithContentDescription("Searching…")
        val row = compose.onNodeWithText("Launch plan")
        val rowBounds = row.getUnclippedBoundsInRoot()
        val viewport = compose.onNodeWithTag("chat_search_results")
        val viewportBounds = viewport.getUnclippedBoundsInRoot()
        compose.mainClock.advanceTimeBy(320)
        progress.assertDoesNotExist()
        partial.assertDoesNotExist()
        compose.runOnIdle { messages = SearchRead.Loading }
        progress.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(160)
        progress.assertDoesNotExist()
        compose.runOnIdle { messages = SearchRead.Retrying }
        compose.mainClock.advanceTimeBy(160)
        progress.assertIsDisplayed()
        partial.assertDoesNotExist()

        compose.runOnIdle {
            messages = SearchRead.Failed
            artifacts = SearchRead.Scheduled
        }
        progress.assertIsDisplayed()
        partial.assertDoesNotExist()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                artifacts = SearchRead.Failed
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(48)
            progress.assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        partial.assertIsDisplayed()
        assertEquals(rowBounds, row.getUnclippedBoundsInRoot())
        assertEquals(viewportBounds, viewport.getUnclippedBoundsInRoot())
        assertTrue(partial.getUnclippedBoundsInRoot().top > rowBounds.bottom)
        compose.onNodeWithTag("search_type_All").assertIsSelected()
        compose.onNodeWithTag("chat_search_query").assertTextContains("Launch")

        compose.mainClock.advanceTimeBy(5_300)
        partial.assertDoesNotExist()
        compose.runOnIdle { visible = false }
        compose.onNodeWithTag("chat_search").assertDoesNotExist()
        compose.runOnIdle { visible = true }
        row.assertIsDisplayed()
        partial.assertDoesNotExist()

        compose.runOnIdle {
            messages = SearchRead.Ready(emptyList())
            artifacts = SearchRead.Ready(emptyList())
        }
        partial.assertDoesNotExist()
        compose.runOnIdle { artifacts = SearchRead.Failed }
        partial.assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun searchProgressKeepsItsPaletteColorsAndSemanticsWithReducedMotion() {
        val search = ChatSearchState(TextFieldValue("Launch"))
        var dark by mutableStateOf(false)
        compose.runOnIdle { animationScale.floatValue = 0f }
        compose.setContent {
            OkouTheme(
                dark = dark,
                palette =
                    if (dark) UserPreferencesColorTheme.BLUE_HORIZON
                    else UserPreferencesColorTheme.DEFAULT,
            ) {
                WorkspaceSearchScreen(
                    state = ChatListUiState(confirmedAt = 1),
                    search = search,
                    widthDp = 400,
                    listWidth = null,
                    focusOnEntry = false,
                    onFocused = {},
                    onClose = {},
                    onOpen = {},
                    remote =
                        WorkspaceSearchResults(
                            "Launch",
                            messages = SearchRead.Retrying,
                            artifacts =
                                SearchRead.Ready(
                                    listOf(
                                        SearchArtifactHit(
                                            "file",
                                            "Launch brief",
                                            ArtifactKind.File,
                                        ),
                                    ),
                                ),
                        ),
                    onOpenArtifact = { _, _ -> },
                )
            }
        }

        val progress = compose.onNodeWithContentDescription("Searching…")
        compose.mainClock.advanceTimeBy(280)
        progress.assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.ProgressBarRangeInfo,
                ProgressBarRangeInfo.Indeterminate,
            ),
        )
        val bounds = progress.getUnclippedBoundsInRoot()
        assertEquals(4.dp, bounds.bottom - bounds.top)

        fun colors(): List<Int> {
            val pixels = progress.captureToImage().toPixelMap()
            val centerY = pixels.height / 2
            return listOf(
                pixels[pixels.width / 8, centerY].toArgb(),
                pixels[pixels.width * 7 / 8, centerY].toArgb(),
            )
        }
        fun assertColors(palette: UserPreferencesColorTheme, dark: Boolean) {
            val (active, track) = colors()
            val expected = resolvePalette(palette, dark)
            assertEquals(expected.primary.toArgb(), active)
            val expectedTrack = expected.secondaryContainer.toArgb()
            // Allow one sRGB level for the native compositor's 8-bit rounding.
            for (shift in listOf(16, 8, 0)) {
                val expected = (expectedTrack shr shift) and 0xFF
                val actual = (track shr shift) and 0xFF
                assertTrue(
                    "Track channel at $shift: expected $expected, got $actual",
                    abs(expected - actual) <= 1,
                )
            }
        }
        assertColors(UserPreferencesColorTheme.DEFAULT, dark = false)
        val light = colors()
        compose.mainClock.advanceTimeBy(600)
        assertEquals(light, colors())
        compose.runOnIdle { dark = true }
        assertColors(UserPreferencesColorTheme.BLUE_HORIZON, dark = true)
        assertEquals(bounds, progress.getUnclippedBoundsInRoot())
    }
}
