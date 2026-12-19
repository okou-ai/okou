package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.state.ChatSearchState
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WorkspaceSearchDirectoryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun compactCardsAboveRecentsKeepTheirBoundsWhenCountsArrive() {
        val search = ChatSearchState()
        var workflowCount by mutableStateOf<Int?>(null)
        var connectedCount by mutableStateOf<Int?>(null)
        val recent =
            ConfirmedChat(
                id = "release",
                title = "Release checklist",
                sortAt = "2026-12-08T00:00:00Z",
                createdAt = "2026-12-08T00:00:00Z",
                updatedAt = "2026-12-08T00:00:00Z",
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
        compose.setContent {
            OkouTheme(false) {
                SearchWithDirectories(
                    search,
                    chats = listOf(recent),
                    workflowCount = workflowCount,
                    connectedCount = connectedCount,
                )
            }
        }
        val workflows = compose.onNodeWithTag("search_directory_Workflows")
        val connectors = compose.onNodeWithTag("search_directory_Connectors")
        val artifacts = compose.onNodeWithTag("search_directory_Artifacts")
        workflows.assertIsDisplayed().assertTextContains("Yours & shared")
        connectors.assertIsDisplayed().assertTextContains("Apps & MCP")
        artifacts.assertIsDisplayed().assertTextContains("Files & sites")
        val cards = listOf(workflows, connectors, artifacts)
        val coldBounds = cards.map { it.getUnclippedBoundsInRoot() }
        assertTrue(coldBounds.all { it.top == coldBounds.first().top })
        assertTrue(coldBounds.zipWithNext().all { (a, b) -> a.right < b.left })
        assertTrue(coldBounds.all { abs(it.width.value - coldBounds.first().width.value) <= 1f })
        val heading = compose.onNodeWithText("Recently opened").assertIsDisplayed()
        val headingBounds = heading.getUnclippedBoundsInRoot()
        assertEquals(8.dp, headingBounds.top - coldBounds.first().bottom)
        compose.onNodeWithText("Release checklist").assertIsDisplayed()

        compose.runOnIdle {
            workflowCount = 1
            connectedCount = 0
        }
        workflows.assertTextContains("1 workflow")
        connectors.assertTextContains("0 connected")
        artifacts.assertTextContains("Files & sites")
        assertEquals(coldBounds, cards.map { it.getUnclippedBoundsInRoot() })
        assertEquals(headingBounds, heading.getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "b+zh+Hans-w320dp-h800dp")
    fun stackedDarkDirectoryRowsAtTwoHundredPercentFitLocalizedText() {
        val fontScale = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            assertEquals(2f, compose.activity.resources.configuration.fontScale, 0f)
            val search = ChatSearchState()
            compose.setContent {
                OkouTheme(true) {
                    Box(Modifier.width(320.dp)) { SearchWithDirectories(search, enabled = false) }
                }
            }
            val categories =
                listOf(
                    Triple("Workflows", "工作流", "个人与共享"),
                    Triple("Connectors", "连接器", "应用与 MCP"),
                    Triple("Artifacts", "成果", "文件与站点"),
                )
            val bounds = categories.map { (name, title, subtitle) ->
                val tag = "search_directory_$name"
                val row = compose.onNodeWithTag(tag).assertIsDisplayed().assertIsNotEnabled()
                for (label in listOf(title, subtitle)) {
                    val layouts = mutableListOf<TextLayoutResult>()
                    val text =
                        compose
                            .onNode(
                                hasText(label) and hasAnyAncestor(hasTestTag(tag)),
                                useUnmergedTree = true,
                            )
                            .assertIsDisplayed()
                    text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                        assertTrue(it(layouts))
                    }
                    val layout = layouts.single()
                    // String text can reconstruct a semantics paragraph wider than its measured
                    // node. Check the actual lines and the visible viewport for clipping.
                    assertFalse("$label overflowed vertically", layout.didOverflowHeight)
                    for (line in 0 until layout.lineCount) {
                        assertFalse("$label was ellipsized", layout.isLineEllipsized(line))
                        assertTrue(
                            "$label extends beyond its measured text bounds",
                            layout.getLineLeft(line) >= -1f &&
                                layout.getLineRight(line) <= layout.size.width + 1f,
                        )
                    }
                    val visible = text.fetchSemanticsNode().boundsInRoot
                    assertEquals(
                        "$label width was clipped",
                        layout.size.width.toFloat(),
                        visible.width,
                        1f,
                    )
                    assertEquals(
                        "$label height was clipped",
                        layout.size.height.toFloat(),
                        visible.height,
                        1f,
                    )
                    assertEquals(
                        label.length,
                        layout.getLineEnd(layout.lineCount - 1, visibleEnd = true),
                    )
                }
                row.getUnclippedBoundsInRoot()
            }
            assertTrue(bounds.all { it.left == 16.dp && it.right == 304.dp })
            assertTrue(bounds.zipWithNext().all { (a, b) -> a.bottom < b.top })
        } finally {
            RuntimeEnvironment.setFontScale(fontScale)
        }
    }

    @Test
    fun cardsUseCategorySelectionAndHideForCommittedQueries() {
        val search = ChatSearchState()
        var artifactsAvailable by mutableStateOf(true)
        val selected = mutableListOf<WorkspaceSearchType>()
        compose.setContent {
            OkouTheme(false) {
                SearchWithDirectories(
                    search,
                    artifactsAvailable = artifactsAvailable,
                    onSelectType = {
                        selected += it
                        true
                    },
                )
            }
        }
        val all = compose.onNodeWithTag("search_type_All")
        val field = compose.onNodeWithTag("chat_search_query")
        for (type in
            listOf(
                WorkspaceSearchType.Workflows,
                WorkspaceSearchType.Connectors,
                WorkspaceSearchType.Artifacts,
            )) {
            val entry = compose.onNodeWithTag("search_directory_${type.name}")
            entry.assertIsDisplayed().performClick()
            compose.onNodeWithTag("search_type_${type.name}").assertIsSelected()
            field.assertIsNotFocused()
            entry.assertDoesNotExist()
            all.performScrollTo().performClick()
            entry.assertIsDisplayed()
        }
        assertEquals(
            listOf(
                WorkspaceSearchType.Workflows,
                WorkspaceSearchType.All,
                WorkspaceSearchType.Connectors,
                WorkspaceSearchType.All,
                WorkspaceSearchType.Artifacts,
                WorkspaceSearchType.All,
            ),
            selected,
        )

        field.performSemanticsAction(SemanticsActions.RequestFocus).performTextInput("release")
        val workflows = compose.onNodeWithTag("search_directory_Workflows")
        workflows.assertDoesNotExist()
        compose.onNodeWithContentDescription("Clear search").performClick()
        workflows.assertIsDisplayed()
        compose.runOnIdle { artifactsAvailable = false }
        compose.onNodeWithTag("search_directory_Artifacts").assertDoesNotExist()
        workflows.assertIsDisplayed()
    }

    @Test
    fun fourDirectoryCardsFormTwoByTwoGridAndKeepBoundsWhenCountsArrive() {
        val search = ChatSearchState()
        var computerCount by mutableStateOf<Int?>(null)
        compose.setContent {
            OkouTheme(false) {
                SearchWithDirectories(
                    search,
                    computersAvailable = true,
                    computerCount = computerCount,
                )
            }
        }
        val workflows = compose.onNodeWithTag("search_directory_Workflows")
        val connectors = compose.onNodeWithTag("search_directory_Connectors")
        val artifacts = compose.onNodeWithTag("search_directory_Artifacts")
        val computers = compose.onNodeWithTag("search_directory_Computers")
        computers.assertIsDisplayed().assertTextContains("Cloud & devices")

        val bounds =
            listOf(workflows, connectors, artifacts, computers).map {
                it.getUnclippedBoundsInRoot()
            }
        assertEquals(bounds[0].top, bounds[1].top)
        assertTrue(bounds[0].right < bounds[1].left)
        assertEquals(bounds[2].top, bounds[3].top)
        assertTrue(bounds[2].right < bounds[3].left)
        assertEquals(8.dp, bounds[2].top - bounds[0].bottom)
        assertTrue(bounds.all { abs(it.width.value - bounds.first().width.value) <= 1f })

        compose.runOnIdle { computerCount = 2 }
        computers.assertTextContains("2 computers")
        assertEquals(
            bounds,
            listOf(workflows, connectors, artifacts, computers).map {
                it.getUnclippedBoundsInRoot()
            },
        )
    }

    @Composable
    private fun SearchWithDirectories(
        search: ChatSearchState,
        chats: List<ConfirmedChat> = emptyList(),
        workflowCount: Int? = null,
        connectedCount: Int? = null,
        computerCount: Int? = null,
        enabled: Boolean = true,
        artifactsAvailable: Boolean = true,
        computersAvailable: Boolean = false,
        onSelectType: (WorkspaceSearchType) -> Boolean = { true },
    ) {
        WorkspaceSearchScreen(
            state = ChatListUiState(confirmedAt = 1, threadsByRecency = chats),
            search = search,
            focusOnEntry = true,
            onFocused = {},
            onClose = {},
            onOpen = {},
            recentlyOpened = chats.map { it.id },
            onOpenWorkflow = {},
            onOpenArtifact = if (artifactsAvailable) { _, _ -> } else null,
            onOpenConnector = {},
            onOpenComputer = if (computersAvailable) { _ -> } else null,
            workflowCount = workflowCount,
            connectedServiceCount = connectedCount,
            computerCount = computerCount,
            typesEnabled = enabled,
            onSelectType = onSelectType,
        )
    }
}
