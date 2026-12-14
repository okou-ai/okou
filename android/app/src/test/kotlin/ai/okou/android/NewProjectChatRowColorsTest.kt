package ai.okou.android

import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatListScreen
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.ProjectListUiState
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val ACTION_COLOR_DATE = "2026-12-06T00:00:00.000Z"
private const val ACTION_COLOR_PROJECT = "33333333-3333-4333-8333-333333333333"
private const val ACTION_COLOR_CHAT_A = "11111111-1111-4111-8111-111111111111"
private const val ACTION_COLOR_CHAT_B = "22222222-2222-4222-8222-222222222222"

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp-mdpi",
    application = TestOkouApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class NewProjectChatRowColorsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun enabledRowUsesPrimaryContentAndHoverWithOnSurfaceKeyboardFocusInBothModes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val dark = mutableStateOf(false)
            val uiState = mutableStateOf(projectList())
            render(uiState, dark = dark, newChatEnabled = mutableStateOf(true))

            val action = compose.onNodeWithText("New chat in this Project")
            val label = compose.onNodeWithText("New chat in this Project", useUnmergedTree = true)
            for (isDark in listOf(false, true)) {
                compose.runOnIdle { dark.value = isDark }
                val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = isDark)
                action.assertIsDisplayed().assertIsEnabled()
                assertEquals(colors.primary, textColor(label))

                val rowPixels = action.captureToImage().toPixelMap()
                val iconRegion = iconBoundsInRow(action, label)
                assertTrue(
                    "Expected primary icon pixels in dark=$isDark",
                    rowPixels.hasColorIn(iconRegion, colors.primary),
                )
                assertFalse(
                    "Unexpected supporting-color icon pixels in dark=$isDark",
                    rowPixels.hasColorIn(iconRegion, colors.onSurfaceVariant),
                )

                action.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                assertFocusOutline(action, colors.surface, colors.onSurface)

                val primaryHover = colors.primary.copy(alpha = 0.08f).compositeOver(colors.surface)
                action.performMouseInput { moveTo(center) }
                assertFocusOutline(action, primaryHover, colors.onSurface)
                action.performMouseInput { exit() }
            }
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun disabledRowUsesListItemDisabledContentColorInBothModes() {
        val dark = mutableStateOf(false)
        val uiState = mutableStateOf(projectList())
        val clicks = mutableListOf<String?>()
        render(
            uiState,
            dark = dark,
            newChatEnabled = mutableStateOf(false),
            newChat = { clicks += it },
        )

        val action = compose.onNodeWithText("New chat in this Project")
        val label = compose.onNodeWithText("New chat in this Project", useUnmergedTree = true)
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = isDark)
            val disabled = colors.onSurface.copy(alpha = 0.38f)
            val disabledOnSurface = disabled.compositeOver(colors.surface)

            compose.onNodeWithText("No chats in this Project.").assertIsDisplayed()
            action.assertIsDisplayed().assertIsNotEnabled()
            action.performTouchInput { click() }
            assertTrue(clicks.isEmpty())
            assertEquals(disabled, textColor(label))

            val rowPixels = action.captureToImage().toPixelMap()
            val iconRegion = iconBoundsInRow(action, label)
            assertTrue(
                "Expected disabled icon pixels in dark=$isDark",
                rowPixels.hasColorIn(iconRegion, disabledOnSurface),
            )
            assertFalse(
                "Unexpected primary icon pixels when disabled in dark=$isDark",
                rowPixels.hasColorIn(iconRegion, colors.primary),
            )
            assertFalse(
                "Unexpected full-opacity onSurface icon pixels when disabled in dark=$isDark",
                rowPixels.hasColorIn(iconRegion, colors.onSurface),
            )
        }
    }

    @Test
    fun swipeHandoffPreviewMatchesSettledRowColorsWhenEnabledAndDisabled() {
        assertSwipeHandoffPreviewColor(newChatEnabled = true)
        compose.activityRule.scenario.recreate()
        assertSwipeHandoffPreviewColor(newChatEnabled = false)
    }

    private fun assertSwipeHandoffPreviewColor(newChatEnabled: Boolean) {
        val child = chat(ACTION_COLOR_CHAT_A, "Child").copy(projectId = ACTION_COLOR_PROJECT)
        val following = chat(ACTION_COLOR_CHAT_B, "Next")
        val uiState = mutableStateOf(projectList(child, following))
        val enabledState = mutableStateOf(newChatEnabled)
        var archived = false
        render(
            uiState,
            dark = mutableStateOf(false),
            newChatEnabled = enabledState,
            performRowAction = { id, action ->
                assertEquals(ACTION_COLOR_CHAT_A, id)
                assertEquals(ChatRowAction.Archive, action)
                archived = true
                uiState.value =
                    uiState.value.copy(threads = listOf(child.copy(archived = true), following))
                true
            },
        )
        val list = compose.onNodeWithTag("chat_list")
        val listBounds = list.getUnclippedBoundsInRoot()
        val slotBounds =
            compose.onNodeWithTag("chat_$ACTION_COLOR_CHAT_A").getUnclippedBoundsInRoot()
        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        val disabledOnSurface = colors.onSurface.copy(alpha = 0.38f).compositeOver(colors.surface)

        compose.mainClock.autoAdvance = false
        var lastPreviewPixels: PixelMap? = null
        try {
            compose.onNodeWithTag("chat_$ACTION_COLOR_CHAT_A").performTouchInput {
                swipe(center, center - Offset(96.dp.toPx(), 0f))
            }
            assertTrue("Expected swipe gesture to commit Archive action", archived)
            // Step across the Short4 (200ms) handoff and inspect the last frame before the
            // interactive row replaces the inert preview, after Short3 (150ms) has faded ChatRow
            // out completely and brought replacingChat to full opacity.
            repeat(25) {
                compose.mainClock.advanceTimeByFrame()
                if (
                    compose
                        .onAllNodesWithText("New chat in this Project")
                        .fetchSemanticsNodes()
                        .isEmpty()
                ) {
                    lastPreviewPixels = list.captureToImage().toPixelMap()
                }
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }

        val previewPixels =
            checkNotNull(lastPreviewPixels) { "Expected a pre-settlement swipe-handoff preview" }
        val slotRegion =
            IntBounds(
                left = (slotBounds.left - listBounds.left).value.roundToInt() + 10,
                top = (slotBounds.top - listBounds.top).value.roundToInt() + 4,
                right = (slotBounds.right - listBounds.left).value.roundToInt() - 10,
                bottom = (slotBounds.bottom - listBounds.top).value.roundToInt() - 4,
            )
        if (newChatEnabled) {
            assertTrue(
                "Expected primary pixels in enabled swipe-handoff preview",
                previewPixels.hasColorIn(slotRegion, colors.primary),
            )
            assertFalse(
                "Unexpected neutral onSurfaceVariant pixels in enabled swipe-handoff preview",
                previewPixels.hasColorIn(slotRegion, colors.onSurfaceVariant),
            )
        } else {
            assertTrue(
                "Expected disabled content pixels in disabled swipe-handoff preview",
                previewPixels.hasColorIn(slotRegion, disabledOnSurface),
            )
            assertFalse(
                "Unexpected primary pixels in disabled swipe-handoff preview",
                previewPixels.hasColorIn(slotRegion, colors.primary),
            )
            assertFalse(
                "Unexpected full-opacity onSurface pixels in disabled swipe-handoff preview",
                previewPixels.hasColorIn(slotRegion, colors.onSurface),
            )
        }

        val settled = compose.onNodeWithText("New chat in this Project").assertIsDisplayed()
        if (newChatEnabled) settled.assertIsEnabled() else settled.assertIsNotEnabled()
    }

    private fun render(
        uiState: State<ChatListUiState>,
        dark: State<Boolean>,
        newChatEnabled: State<Boolean>,
        newChat: (String?) -> Unit = {},
        performRowAction: (String, ChatRowAction) -> Boolean = { _, _ -> false },
    ) {
        compose.setContent {
            OkouTheme(dark = dark.value) {
                val listState = rememberLazyListState()
                val undoReturnFocus = remember { DirectoryReturnFocus() }
                ChatListScreen(
                    state = uiState.value,
                    composer = null,
                    open = {},
                    provisionalChats = uiState.value.acceptedNewChats,
                    openProvisional = {},
                    performRowAction = performRowAction,
                    requestMove = {},
                    moveFocus = null,
                    onMoveFocusFinished = {},
                    renameThread = { _, _ -> },
                    renameProject = { _, _ -> },
                    setProjectArchived = { _, _ -> false },
                    stepProject = { _, _ -> false },
                    renameFocus = null,
                    onRenameFocusFinished = {},
                    requestDeleteProject = {},
                    confirmingProjectDelete = null,
                    projectExpansion = null,
                    listState = listState,
                    undoReturnFocus = undoReturnFocus,
                    newChat = newChat,
                    showInbox = {},
                    selectedChatId = null,
                    wide = false,
                    newChatEnabled = newChatEnabled.value,
                    chatActionsEnabled = true,
                    cachedRowsOpen = false,
                    startupSyncPending = false,
                    startupPending = false,
                    startupRecovery = null,
                    expandProjects = setOf(ACTION_COLOR_PROJECT),
                    feedback = {},
                )
            }
        }
    }

    private fun projectList(vararg threads: ConfirmedChat) =
        ChatListUiState(
            filter = ChatListFilter.Inbox,
            threads = threads.toList(),
            confirmedAt = 100L,
            source = ChatListSource.Network,
            projectList =
                ProjectListUiState(
                    rows =
                        listOf(
                            ConfirmedProject(
                                ACTION_COLOR_PROJECT,
                                "Research",
                                ACTION_COLOR_DATE,
                                ACTION_COLOR_DATE,
                            ),
                        ),
                    phase = ChatReadPhase.Ready,
                    source = ChatListSource.Network,
                    hasArchiveMetadata = true,
                ),
        )

    private fun chat(id: String, title: String) =
        ConfirmedChat(
            id = id,
            projectId = null,
            title = title,
            createdAt = ACTION_COLOR_DATE,
            updatedAt = ACTION_COLOR_DATE,
            sortAt = ACTION_COLOR_DATE,
            pinnedAt = null,
            archived = false,
            renamedAt = null,
            pinOrder = null,
        )

    private fun textColor(node: SemanticsNodeInteraction): Color {
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        return layouts.single().layoutInput.style.color
    }

    private fun iconBoundsInRow(
        row: SemanticsNodeInteraction,
        label: SemanticsNodeInteraction,
    ): IntBounds {
        val rowBounds = row.getUnclippedBoundsInRoot()
        val labelBounds = label.getUnclippedBoundsInRoot()
        return IntBounds(
            left = 0,
            top = 0,
            right = (labelBounds.left - rowBounds.left).value.roundToInt(),
            bottom = (rowBounds.bottom - rowBounds.top).value.roundToInt(),
        )
    }

    private fun assertFocusOutline(row: SemanticsNodeInteraction, surface: Color, outline: Color) {
        val pixels = row.captureToImage().toPixelMap()
        val x = pixels.width / 2
        assertSameColor(pixels[x, 0], surface)
        assertSameColor(pixels[x, 2], surface)
        assertSameColor(pixels[x, 3], outline)
        assertSameColor(pixels[x, 4], outline)
        assertSameColor(pixels[x, 5], surface)
    }

    private fun assertSameColor(actual: Color, expected: Color) {
        assertTrue(
            "Pixel expected $expected but was $actual",
            isSameColor(actual, expected),
        )
    }

    private fun PixelMap.hasColorIn(bounds: IntBounds, expected: Color): Boolean {
        val xStart = bounds.left.coerceIn(0, width - 1)
        val xEnd = bounds.right.coerceIn(0, width)
        val yStart = bounds.top.coerceIn(0, height - 1)
        val yEnd = bounds.bottom.coerceIn(0, height)
        for (y in yStart until yEnd) {
            for (x in xStart until xEnd) {
                if (isSameColor(this[x, y], expected)) return true
            }
        }
        return false
    }

    private fun isSameColor(actual: Color, expected: Color): Boolean =
        abs(expected.red - actual.red) <= 1.01f / 255 &&
            abs(expected.green - actual.green) <= 1.01f / 255 &&
            abs(expected.blue - actual.blue) <= 1.01f / 255

    private data class IntBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)
}
