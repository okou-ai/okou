package ai.okou.android

import ai.okou.android.core.ui.R as UiR
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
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
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OkouSharedPrimitivesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun okouSegmentedItemAppliesRowPaddingByDefaultAndAllowsContainerOptOut() {
        var clicks = 0
        compose.setContent {
            OkouTheme(dark = false) {
                Surface {
                    Column {
                        OkouSegmentedItem(
                            position = SegmentedRowPosition(0, 2),
                            onClick = { clicks++ },
                            modifier = Modifier.testTag("padded_first"),
                        ) {
                            Text("First")
                        }
                        OkouSegmentedItem(
                            position = SegmentedRowPosition(1, 2),
                            modifier = Modifier.testTag("padded_readonly"),
                        ) {
                            Text("Read-only")
                        }
                        OkouSegmentedItem(
                            position = SegmentedRowPosition(0, 1),
                            applyRowPadding = false,
                            modifier = Modifier.testTag("unpadded_readonly"),
                        ) {
                            Text("Container padded")
                        }
                    }
                }
            }
        }

        val first = compose.onNodeWithTag("padded_first")
        val second = compose.onNodeWithTag("padded_readonly")
        val unpadded = compose.onNodeWithTag("unpadded_readonly")

        first.performClick()
        assertEquals(1, clicks)
        second.assertHasNoClickAction()
        unpadded.assertHasNoClickAction()

        val firstBounds = first.getUnclippedBoundsInRoot()
        val secondBounds = second.getUnclippedBoundsInRoot()
        val unpaddedBounds = unpadded.getUnclippedBoundsInRoot()
        assertEquals(16.dp, firstBounds.left)
        assertEquals(16.dp, secondBounds.left)
        assertEquals(ListItemDefaults.SegmentedGap, secondBounds.top - firstBounds.bottom)
        assertEquals(0.dp, unpaddedBounds.left)
    }

    @Test
    fun okouSegmentedItemPreservesNavigationVsSelectableSemanticsAndDisabledState() {
        val selected = mutableStateOf(false)
        compose.setContent {
            OkouTheme(dark = false) {
                Surface {
                    Column {
                        OkouSegmentedItem(
                            position = SegmentedRowPosition(0, 3),
                            onClick = {},
                            modifier = Modifier.testTag("nav_row"),
                        ) {
                            Text("Navigation")
                        }
                        OkouSegmentedItem(
                            position = SegmentedRowPosition(1, 3),
                            onClick = {},
                            selected = selected.value,
                            modifier = Modifier.testTag("selectable_row"),
                        ) {
                            Text("Selectable")
                        }
                        OkouSegmentedItem(
                            position = SegmentedRowPosition(2, 3),
                            onClick = {},
                            enabled = false,
                            modifier = Modifier.testTag("disabled_row"),
                        ) {
                            Text("Disabled")
                        }
                    }
                }
            }
        }

        val navConfig = compose.onNodeWithTag("nav_row").fetchSemanticsNode().config
        assertFalse(SemanticsProperties.Selected in navConfig)

        val selectable = compose.onNodeWithTag("selectable_row")
        selectable.assertIsNotSelected()
        compose.runOnIdle { selected.value = true }
        selectable.assertIsSelected()

        compose.onNodeWithTag("disabled_row").assertIsNotEnabled()
    }

    @Test
    fun paneReadFeedbackHostOrdersNoticesAndAppliesSurfaceModifier() {
        val announcements = PaneReadAnnouncements()
        val older = PaneReadNotice(1, UiR.string.browser_unavailable)
        val newer = PaneReadNotice(2, UiR.string.chat_rename_save_failed)
        val notices = mutableStateOf(listOf(newer, older))
        compose.setContent {
            OkouTheme(dark = false) {
                PaneReadFeedbackHost(
                    notices = notices.value,
                    announcements = announcements,
                    surfaceModifier = Modifier.testTag("shared_read_feedback"),
                )
            }
        }

        val firstText = compose.activity.getString(older.message)
        val secondText = compose.activity.getString(newer.message)
        compose.onNodeWithTag("shared_read_feedback").assertIsDisplayed()
        compose.onNodeWithText(firstText).assertIsDisplayed()
        compose.onNodeWithText(secondText).assertDoesNotExist()

        compose.mainClock.advanceTimeBy(5_300)
        compose.onNodeWithText(secondText).assertIsDisplayed()

        compose.runOnIdle { notices.value = emptyList() }
        compose.onNodeWithText(secondText).assertDoesNotExist()
    }

    @Test
    fun okouSkeletonPrimitivesUseSurfaceContainerHighAndReserveLineHeight() {
        val expected = resolvePalette(OkouColorPalette.DEFAULT, dark = false).surfaceContainerHigh
        compose.setContent {
            OkouTheme(dark = false) {
                val measurer = rememberTextMeasurer()
                Surface {
                    Column {
                        OkouSkeletonBlock(Modifier.width(120.dp).height(16.dp).testTag("block"))
                        Box(Modifier.width(200.dp).testTag("line_slot")) {
                            OkouSkeletonLine(MaterialTheme.typography.headlineSmall.lineHeight)
                        }
                        Box(Modifier.width(200.dp).testTag("measured_slot")) {
                            OkouMeasuredSkeletonLine(0.5f, measurer)
                        }
                    }
                }
            }
        }

        val pixels = compose.onNodeWithTag("block").captureToImage().toPixelMap()
        assertEquals(expected, pixels[pixels.width / 2, pixels.height / 2])

        val slotBounds = compose.onNodeWithTag("line_slot").getUnclippedBoundsInRoot()
        assertTrue(slotBounds.bottom - slotBounds.top >= 30.dp)

        val measuredBounds = compose.onNodeWithTag("measured_slot").getUnclippedBoundsInRoot()
        assertTrue(measuredBounds.bottom - measuredBounds.top >= 14.dp)
    }

    @Test
    fun okouLinearProgressIndicatorReducedMotionHasDefaultHeightAndDrawsIndicator() {
        var expectedTrack = Color.Unspecified
        var expectedIndicator = Color.Unspecified
        compose.setContent {
            OkouTheme(dark = false) {
                expectedTrack = ProgressIndicatorDefaults.linearTrackColor
                expectedIndicator = ProgressIndicatorDefaults.linearColor
                Surface {
                    Column(Modifier.width(200.dp)) {
                        OkouLinearProgressIndicator(
                            Modifier.fillMaxWidth().testTag("default_bar"),
                            reducedMotion = true,
                        )
                        OkouLinearProgressIndicator(
                            Modifier.fillMaxWidth().height(2.dp).testTag("thin_bar"),
                            reducedMotion = true,
                        )
                    }
                }
            }
        }

        val defaultBar = compose.onNodeWithTag("default_bar")
        val defaultBounds = defaultBar.getUnclippedBoundsInRoot()
        assertEquals(4.dp, defaultBounds.bottom - defaultBounds.top)

        val thinBounds = compose.onNodeWithTag("thin_bar").getUnclippedBoundsInRoot()
        assertEquals(2.dp, thinBounds.bottom - thinBounds.top)

        val pixels = defaultBar.captureToImage().toPixelMap()
        val midY = pixels.height / 2
        assertEquals(expectedIndicator, pixels[pixels.width * 15 / 100, midY])
        assertEquals(expectedTrack, pixels[pixels.width * 60 / 100, midY])
    }

    @Test
    fun okouFilterChipPairsFocusOutlineWithSelectionAndReservesMultiSelectSlot() {
        val keyboard =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) = inputMode == this.inputMode
            }
        val multiSelected = mutableStateOf(false)
        var multiClicks = 0
        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides keyboard) {
                OkouTheme(dark = false) {
                    Surface {
                        Column {
                            Box(Modifier.padding(4.dp).testTag("unselected_chip_host")) {
                                OkouFilterChip(
                                    selected = false,
                                    onClick = {},
                                    label = { Text("Filter") },
                                    modifier = Modifier.testTag("single_chip"),
                                )
                            }
                            Box(Modifier.padding(4.dp).testTag("selected_chip_host")) {
                                OkouFilterChip(
                                    selected = true,
                                    onClick = {},
                                    label = { Text("Active") },
                                    modifier = Modifier.testTag("selected_chip"),
                                )
                            }
                            OkouFilterChip(
                                selected = multiSelected.value,
                                onClick = {
                                    multiClicks++
                                    multiSelected.value = !multiSelected.value
                                },
                                label = { Text("Filter") },
                                modifier = Modifier.testTag("multi_chip"),
                                multiSelect = true,
                            )
                            OkouFilterChip(
                                selected = false,
                                onClick = {},
                                label = { Text("Disabled") },
                                modifier = Modifier.testTag("disabled_chip"),
                                enabled = false,
                            )
                        }
                    }
                }
            }
        }

        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val unselectedHost = compose.onNodeWithTag("unselected_chip_host")
        val unselectedBefore = unselectedHost.captureToImage().toPixelMap()
        val singleChip = compose.onNodeWithTag("single_chip")
        singleChip.performSemanticsAction(SemanticsActions.RequestFocus)
        singleChip.assertIsFocused()
        val unselectedAfter = unselectedHost.captureToImage().toPixelMap()
        assertTrue(
            "Unselected OkouFilterChip should draw an onSurface keyboard focus outline",
            hasAddedColorPixels(unselectedBefore, unselectedAfter, colors.onSurface.toArgb()),
        )

        val selectedHost = compose.onNodeWithTag("selected_chip_host")
        val selectedBefore = selectedHost.captureToImage().toPixelMap()
        val selectedChip = compose.onNodeWithTag("selected_chip")
        selectedChip.performSemanticsAction(SemanticsActions.RequestFocus)
        selectedChip.assertIsFocused()
        val selectedAfter = selectedHost.captureToImage().toPixelMap()
        assertTrue(
            "Selected OkouFilterChip should draw an onSecondaryContainer keyboard focus outline",
            hasAddedColorPixels(
                selectedBefore,
                selectedAfter,
                colors.onSecondaryContainer.toArgb(),
            ),
        )

        val singleBounds = singleChip.getUnclippedBoundsInRoot()
        val multiChip = compose.onNodeWithTag("multi_chip")
        multiChip.assertIsNotSelected()
        val multiUnselectedBounds = multiChip.getUnclippedBoundsInRoot()
        assertTrue(
            "multiSelect OkouFilterChip should reserve leading icon space while unselected",
            multiUnselectedBounds.right - multiUnselectedBounds.left >
                singleBounds.right - singleBounds.left,
        )

        multiChip.performClick()
        assertEquals(1, multiClicks)
        multiChip.assertIsSelected()
        val multiSelectedBounds = multiChip.getUnclippedBoundsInRoot()
        assertEquals(
            multiUnselectedBounds.right - multiUnselectedBounds.left,
            multiSelectedBounds.right - multiSelectedBounds.left,
        )

        compose.onNodeWithTag("disabled_chip").assertIsNotEnabled()
    }

    private fun hasAddedColorPixels(
        before: PixelMap,
        after: PixelMap,
        targetArgb: Int,
    ): Boolean {
        for (x in 0 until minOf(before.width, after.width)) {
            for (y in 0 until minOf(before.height, after.height)) {
                if (after[x, y].toArgb() == targetArgb && before[x, y].toArgb() != targetArgb) {
                    return true
                }
            }
        }
        return false
    }
}
