package ai.okou.android

import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.artifacts.ArtifactCatalogModel
import ai.okou.android.artifacts.ArtifactRowPlaceholder
import ai.okou.android.artifacts.ChatArtifactResources
import ai.okou.android.chat.ConversationUiState
import ai.okou.android.chat.HistoryCheckpoint
import ai.okou.android.chat.HistoryCursor
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.projectHistory
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h440dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WorkspaceToolDirectoryRowTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun narrowRowGrowsForLargeTextAndKeepsItsMediaSpace() {
        val title = "Quarterly planning notes for workspace administrators"
        val description = "Ready for review"
        compose.setContent {
            val density = Density(LocalDensity.current.density, fontScale = 2f)
            CompositionLocalProvider(LocalDensity provides density) {
                OkouTheme(false) {
                    WorkspaceToolDirectoryRow(
                        title = title,
                        selected = true,
                        onClick = {},
                        modifier = Modifier.testTag("directory_row"),
                        leading = {},
                    ) {
                        Text(description)
                    }
                }
            }
        }

        val row =
            compose
                .onNodeWithTag("directory_row")
                .assertIsDisplayed()
                .assertHasClickAction()
                .assertIsSelected()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                .assertTextContains(title)
                .assertTextContains(description)
                .getUnclippedBoundsInRoot()
        val headingNode = compose.onNodeWithText(title, useUnmergedTree = true)
        val supportingNode = compose.onNodeWithText(description, useUnmergedTree = true)
        val heading = headingNode.getUnclippedBoundsInRoot()
        val supporting = supportingNode.getUnclippedBoundsInRoot()
        val headlineLayouts = mutableListOf<TextLayoutResult>()
        val supportingLayouts = mutableListOf<TextLayoutResult>()
        headingNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(headlineLayouts))
        }
        supportingNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(supportingLayouts))
        }

        assertTrue(row.bottom - row.top > 88.dp)
        assertEquals(68.dp, heading.left - row.left)
        assertTrue(heading.top - row.top >= 10.dp)
        assertEquals(heading.bottom, supporting.top)
        assertTrue(supporting.bottom + 10.dp <= row.bottom)
        val headlineStyle = headlineLayouts.single().layoutInput.style
        val supportingStyle = supportingLayouts.single().layoutInput.style
        assertEquals(16.sp, headlineStyle.fontSize)
        assertEquals(24.sp, headlineStyle.lineHeight)
        assertEquals(14.sp, supportingStyle.fontSize)
        assertEquals(20.sp, supportingStyle.lineHeight)
    }

    @Test
    fun segmentedRowsUseSurfaceContainerLowSixteenDpOuterInsetAndTwoDpGap() {
        compose.setContent {
            OkouTheme(false) {
                Column {
                    WorkspaceToolDirectoryRow(
                        title = "First item",
                        selected = false,
                        onClick = {},
                        modifier = Modifier.testTag("segmented_first"),
                        segmented = SegmentedRowPosition(0, 3),
                        leading = {},
                    ) {
                        Text("Resting details")
                    }
                    WorkspaceToolDirectoryRow(
                        title = "Second item",
                        selected = true,
                        onClick = {},
                        modifier = Modifier.testTag("segmented_second"),
                        segmented = SegmentedRowPosition(1, 3),
                        leading = {},
                    ) {
                        Text("Selected details")
                    }
                    WorkspaceToolDirectoryRow(
                        title = "Third item",
                        selected = false,
                        onClick = {},
                        enabled = false,
                        modifier = Modifier.testTag("segmented_third"),
                        segmented = SegmentedRowPosition(2, 3),
                        leading = {},
                    ) {
                        Text("Disabled details")
                    }
                }
            }
        }

        val firstNode = compose.onNodeWithTag("segmented_first").assertIsDisplayed()
        val secondNode =
            compose.onNodeWithTag("segmented_second").assertIsDisplayed().assertIsSelected()
        val thirdNode = compose.onNodeWithTag("segmented_third").assertIsDisplayed()
        val first = firstNode.getUnclippedBoundsInRoot()
        val second = secondNode.getUnclippedBoundsInRoot()
        val third = thirdNode.getUnclippedBoundsInRoot()
        val firstHeading =
            compose.onNodeWithText("First item", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals(16.dp, first.left)
        assertEquals(320.dp - 16.dp, first.right)
        assertEquals(16.dp, second.left)
        assertEquals(2.dp, second.top - first.bottom)
        assertEquals(2.dp, third.top - second.bottom)
        assertEquals(68.dp, firstHeading.left - first.left)

        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        val restingPixels = firstNode.captureToImage().toPixelMap()
        assertEquals(
            colors.surfaceContainerLow.toArgb(),
            restingPixels[restingPixels.width / 2, 2].toArgb(),
        )
        val selectedPixels = secondNode.captureToImage().toPixelMap()
        assertEquals(
            colors.secondaryContainer.toArgb(),
            selectedPixels[selectedPixels.width / 2, 2].toArgb(),
        )
        val disabledPixels = thirdNode.captureToImage().toPixelMap()
        assertEquals(
            colors.surfaceContainerLow.toArgb(),
            disabledPixels[disabledPixels.width / 2, 2].toArgb(),
        )
    }

    @Test
    fun filterRowContentPaddingAlignsFirstChipAtSixteenDpAndScrollsEdgeToEdge() {
        val options = listOf("All", "Files", "Websites", "Images", "Presentations")
        compose.setContent {
            OkouTheme(false) {
                WorkspaceFilterRow(
                    options = options,
                    selected = options.first(),
                    role = Role.RadioButton,
                    label = { it },
                    modifier = Modifier.fillMaxWidth().testTag("filter_strip"),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    optionModifier = { Modifier.testTag("filter_$it") },
                    onSelect = {},
                )
            }
        }

        val strip = compose.onNodeWithTag("filter_strip").getUnclippedBoundsInRoot()
        val first = compose.onNodeWithTag("filter_All").getUnclippedBoundsInRoot()
        assertEquals(0.dp, strip.left)
        assertEquals(320.dp, strip.right)
        assertEquals(16.dp, first.left)

        compose.onNodeWithTag("filter_strip").performTouchInput { swipeLeft() }
        val last = compose.onNodeWithTag("filter_Presentations").getUnclippedBoundsInRoot()
        assertTrue(compose.onNodeWithTag("filter_All").getUnclippedBoundsInRoot().left < 0.dp)
        assertEquals(320.dp - 16.dp, last.right)
    }

    @Test
    fun trailingPlaceholderContinuesSegmentedInnerCornersAndClearShowsKeyboardFocusOutline() {
        val keyboard =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) = inputMode == this.inputMode
            }
        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides keyboard) {
                OkouTheme(false) {
                    Column(Modifier.background(MaterialTheme.colorScheme.background)) {
                        WorkspaceSearchInput(
                            state = remember { TextFieldState("Launch") },
                            label = "Search workspace",
                            onClear = {},
                            leadingAction = { WorkspaceSearchBackButton({}) },
                            containerModifier =
                                Modifier.padding(horizontal = 16.dp).testTag("search_bar"),
                        )
                        WorkspaceToolDirectoryRow(
                            title = "Loaded item",
                            selected = false,
                            onClick = {},
                            modifier = Modifier.testTag("segmented_loaded"),
                            segmented = SegmentedRowPosition(0, 2),
                            topOffset = 8.dp,
                            leading = {},
                        ) {
                            Text("Details")
                        }
                        ArtifactRowPlaceholder(
                            segmented = SegmentedRowPosition(1, 2),
                            chatResources = true,
                        )
                    }
                }
            }
        }

        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        val loadedNode = compose.onNodeWithTag("segmented_loaded").assertIsDisplayed()
        val skeletonNode = compose.onNodeWithTag("artifact_row_skeleton").assertIsDisplayed()
        val loadedBounds = loadedNode.getUnclippedBoundsInRoot()
        val skeletonBounds = skeletonNode.getUnclippedBoundsInRoot()
        assertEquals(2.dp, skeletonBounds.top - loadedBounds.bottom)

        val loadedPixels = loadedNode.captureToImage().toPixelMap()
        val skeletonPixels = skeletonNode.captureToImage().toPixelMap()
        assertEquals(colors.background.toArgb(), loadedPixels[2, 2].toArgb())
        assertEquals(
            colors.surfaceContainerLow.toArgb(),
            loadedPixels[3, loadedPixels.height - 3].toArgb(),
        )
        assertEquals(colors.surfaceContainerLow.toArgb(), skeletonPixels[3, 3].toArgb())
        assertEquals(
            colors.background.toArgb(),
            skeletonPixels[2, skeletonPixels.height - 2].toArgb(),
        )

        val barNode = compose.onNodeWithTag("search_bar").assertIsDisplayed()
        val unfocusedBar = barNode.captureToImage().toPixelMap()
        val clear = compose.onNodeWithContentDescription("Clear search")
        clear.performSemanticsAction(SemanticsActions.RequestFocus)
        clear.assertIsFocused()
        val focusedBar = barNode.captureToImage().toPixelMap()
        val clearCenterX = focusedBar.width - 28
        assertEquals(colors.surfaceContainerHigh.toArgb(), unfocusedBar[clearCenterX, 6].toArgb())
        assertNotEquals(
            colors.surfaceContainerHigh.toArgb(),
            focusedBar[clearCenterX, 6].toArgb(),
        )
    }

    @Test
    fun conversationResourcesKeepLeadingAndInterGroupHeadingSpacing() {
        ChatListApiFixture().use { api ->
            val artifacts = ArtifactApiFixture(api)
            artifacts.removedCatalogIds =
                artifacts.allItems.filterNot { it == artifacts.checklist }.map { it.id }.toSet()
            artifacts.install()
            val respond = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/chat-threads/$CHAT_PERSONAL/relations/children",
                    "/api/chat-threads/$CHAT_PERSONAL/relations/communications" ->
                        MockResponse().setResponseCode(400)
                    else -> respond(request)
                }
            }
            val originRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
            val forwardedPart =
                """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":"Origin chat","runId":"$originRun"}"""
            val launch =
                HistoryEvent.decode(
                    historyEventWire(
                        id = HISTORY_RUN,
                        seq = 1,
                        type = "input.prompt",
                        payload = """{"userMessage":{"version":1,"parts":[$forwardedPart]}}""",
                    ),
                )
            val transcript =
                projectHistory(
                    HistoryCheckpoint(
                        CHAT_PERSONAL,
                        listOf(launch),
                        HistoryCursor(launch.id, launch.seqId),
                    ),
                )
            val store = ViewModelStore()
            try {
                val model = compose.runOnUiThread {
                    ViewModelProvider.create(
                            store,
                            viewModelFactory {
                                initializer {
                                    ArtifactCatalogModel(api.service.artifacts) {
                                        throw AssertionError(it)
                                    }
                                }
                            },
                        )[ArtifactCatalogModel::class]
                }
                compose.setContent {
                    OkouTheme(false) {
                        ChatArtifactResources(
                            model = model,
                            threadId = CHAT_PERSONAL,
                            wide = false,
                            onClose = {},
                            history =
                                ConversationUiState(
                                    transcript = transcript,
                                    phase = HistoryPhase.Ready,
                                ),
                            resourceFocusKey = null,
                            availableRelatedChats = mapOf(CHAT_IN_PROJECT to "Origin chat"),
                            threads = emptyList(),
                            onSource = {},
                            onResourceFocusTaken = {},
                            onOpenLink = { _, _ -> },
                            onOpenWorkflow = null,
                        )
                    }
                }

                val failureLabel = "Couldn’t load related chats"
                compose.waitUntilExactlyOneExists(hasText(failureLabel), 8_000)
                compose.waitUntilExactlyOneExists(hasText(artifacts.checklist.title), 8_000)

                val list = compose.onNodeWithTag("chat_resources_list")
                val leadingHeading =
                    compose
                        .onNodeWithText("Artifacts")
                        .assertIsDisplayed()
                        .getUnclippedBoundsInRoot()
                val artifactRow =
                    compose
                        .onNode(hasText(artifacts.checklist.title) and hasClickAction())
                        .assertIsDisplayed()
                        .getUnclippedBoundsInRoot()
                val relatedHeading =
                    compose
                        .onNodeWithText("Related chats")
                        .assertIsDisplayed()
                        .getUnclippedBoundsInRoot()
                assertEquals(8.dp, leadingHeading.top - list.getUnclippedBoundsInRoot().top)
                assertEquals(8.dp, artifactRow.top - leadingHeading.bottom)
                assertEquals(12.dp, relatedHeading.top - artifactRow.bottom)

                list.performScrollToNode(hasText(failureLabel))
                val forwardedBounds =
                    compose
                        .onNode(hasText("Origin chat") and hasClickAction())
                        .assertIsDisplayed()
                        .getUnclippedBoundsInRoot()
                val failureBounds =
                    compose
                        .onNodeWithText(failureLabel)
                        .assertIsDisplayed()
                        .getUnclippedBoundsInRoot()
                assertEquals(12.dp, failureBounds.top - forwardedBounds.bottom)
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }
}
