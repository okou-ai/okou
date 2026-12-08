package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.state.ChatSearchState
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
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
import androidx.compose.ui.unit.Density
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
        val search = ChatSearchState()
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, 2f),
            ) {
                OkouTheme(true) {
                    Box(Modifier.width(320.dp)) { SearchWithDirectories(search, enabled = false) }
                }
            }
        }
        val categories =
            listOf(
                "Workflows" to R.string.chat_search_directory_workflows,
                "Connectors" to R.string.chat_search_directory_connectors,
                "Artifacts" to R.string.chat_search_directory_artifacts,
            )
        val bounds = categories.map { (name, subtitle) ->
            val tag = "search_directory_$name"
            val row = compose.onNodeWithTag(tag).assertIsDisplayed().assertIsNotEnabled()
            val layouts = mutableListOf<TextLayoutResult>()
            compose
                .onNode(
                    hasText(compose.activity.getString(subtitle)) and
                        hasAnyAncestor(hasTestTag(tag)),
                    useUnmergedTree = true,
                )
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertFalse(layouts.single().hasVisualOverflow)
            row.getUnclippedBoundsInRoot()
        }
        assertTrue(bounds.all { it.left == 16.dp && it.right == 304.dp })
        assertTrue(bounds.zipWithNext().all { (a, b) -> a.bottom < b.top })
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

    @Composable
    private fun SearchWithDirectories(
        search: ChatSearchState,
        chats: List<ConfirmedChat> = emptyList(),
        workflowCount: Int? = null,
        connectedCount: Int? = null,
        enabled: Boolean = true,
        artifactsAvailable: Boolean = true,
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
            workflowCount = workflowCount,
            connectedServiceCount = connectedCount,
            typesEnabled = enabled,
            onSelectType = onSelectType,
        )
    }
}
