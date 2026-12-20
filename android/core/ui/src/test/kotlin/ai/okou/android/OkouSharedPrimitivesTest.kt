package ai.okou.android

import ai.okou.android.core.ui.R as UiR
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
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

    @Test
    fun okouActionButtonDrawsPairedKeyboardFocusOutlinesAndSuppressesPendingRipples() {
        val keyboard =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) = true
            }
        val pending = mutableStateOf(false)
        var primaryClicks = 0
        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides keyboard) {
                OkouTheme(dark = false) {
                    Surface {
                        Column(Modifier.padding(12.dp)) {
                            Box(Modifier.padding(4.dp).testTag("primary_action_host")) {
                                OkouActionButton(
                                    label = if (pending.value) "Saving…" else "Save",
                                    onClick = { primaryClicks++ },
                                    modifier = Modifier.testTag("primary_action_btn"),
                                    enabled = !pending.value,
                                    treatment = OkouActionTreatment.Primary,
                                    layoutLabels = listOf("Save", "Saving…"),
                                    pending = pending.value,
                                )
                            }
                            Box(Modifier.padding(4.dp).testTag("outline_action_host")) {
                                OkouActionButton(
                                    label = "Retry",
                                    onClick = {},
                                    modifier = Modifier.testTag("outline_action_btn"),
                                    treatment = OkouActionTreatment.Outline,
                                )
                            }
                            Box(Modifier.padding(4.dp).testTag("text_action_host")) {
                                OkouActionButton(
                                    label = "Cancel",
                                    onClick = {},
                                    modifier = Modifier.testTag("text_action_btn"),
                                    treatment = OkouActionTreatment.Text,
                                )
                            }
                        }
                    }
                }
            }
        }

        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val expectedTouchMarginPx = with(compose.density) { 4.dp.roundToPx() }

        val outlineHost = compose.onNodeWithTag("outline_action_host")
        val outlineButton = compose.onNodeWithTag("outline_action_btn")
        val outlineHostBefore = outlineHost.captureToImage().toPixelMap()
        val outlineButtonBefore = outlineButton.captureToImage().toPixelMap()
        val outlineTouchMarginPx = (outlineHostBefore.height - outlineButtonBefore.height) / 2
        assertTrue(
            "Outline host (${outlineHostBefore.height}px) should wrap the centered 40dp pill (${outlineButtonBefore.height}px) with a 4dp touch margin",
            outlineTouchMarginPx >= expectedTouchMarginPx,
        )
        outlineButton.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val outlineHostAfter = outlineHost.captureToImage().toPixelMap()
        val outlineButtonAfter = outlineButton.captureToImage().toPixelMap()
        assertTrue(
            "Outline OkouActionButton should draw an onSurface keyboard focus outline",
            hasAddedColorPixels(outlineButtonBefore, outlineButtonAfter, colors.onSurface.toArgb()),
        )
        assertFalse(
            "Outline OkouActionButton focus outline must stay inside its centered 40dp pill",
            hasAddedColorPixelsInMargin(
                outlineHostBefore,
                outlineHostAfter,
                colors.onSurface.toArgb(),
                outlineTouchMarginPx,
            ),
        )

        val textHost = compose.onNodeWithTag("text_action_host")
        val textBefore = textHost.captureToImage().toPixelMap()
        compose
            .onNodeWithTag("text_action_btn")
            .performSemanticsAction(SemanticsActions.RequestFocus)
            .assertIsFocused()
        assertTrue(
            "Text OkouActionButton should draw an onSurface keyboard focus outline",
            hasAddedColorPixels(
                textBefore,
                textHost.captureToImage().toPixelMap(),
                colors.onSurface.toArgb(),
            ),
        )

        val primaryHost = compose.onNodeWithTag("primary_action_host")
        val primaryButton = compose.onNodeWithTag("primary_action_btn")
        val primaryHostBefore = primaryHost.captureToImage().toPixelMap()
        val primaryButtonBefore = primaryButton.captureToImage().toPixelMap()
        val primaryTouchMarginPx = (primaryHostBefore.height - primaryButtonBefore.height) / 2
        assertTrue(
            "Primary host (${primaryHostBefore.height}px) should wrap the centered 40dp pill (${primaryButtonBefore.height}px) with a 4dp touch margin",
            primaryTouchMarginPx >= expectedTouchMarginPx,
        )
        primaryButton.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val enabledPrimaryImage = primaryHost.captureToImage()
        val enabledPrimaryBitmap = enabledPrimaryImage.asAndroidBitmap()
        val enabledPrimaryHostPixels = enabledPrimaryImage.toPixelMap()
        val enabledPrimaryButtonPixels = primaryButton.captureToImage().toPixelMap()
        assertTrue(
            "Enabled Primary OkouActionButton should draw an onPrimary keyboard focus outline",
            hasAddedColorPixels(
                primaryButtonBefore,
                enabledPrimaryButtonPixels,
                colors.onPrimary.toArgb(),
            ),
        )
        assertFalse(
            "Enabled Primary OkouActionButton focus outline must stay inside its centered 40dp pill",
            hasAddedColorPixelsInMargin(
                primaryHostBefore,
                enabledPrimaryHostPixels,
                colors.onPrimary.toArgb(),
                primaryTouchMarginPx,
            ),
        )

        primaryButton.performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle {
            assertEquals(1, primaryClicks)
            pending.value = true
        }
        primaryButton.assertIsFocused().assertIsNotEnabled()
        assertTrue(
            "Pending Primary OkouActionButton should announce its pending label by default",
            SemanticsProperties.LiveRegion in primaryButton.fetchSemanticsNode().config,
        )
        val pendingImage = primaryHost.captureToImage()
        assertTrue(
            "Pending Primary OkouActionButton should retain an onSurface keyboard focus outline",
            hasColorPixels(pendingImage.toPixelMap(), colors.onSurface.toArgb()),
        )
        val pendingBitmap = pendingImage.asAndroidBitmap()
        primaryButton.performMouseInput { moveTo(center) }
        assertTrue(
            "Pending OkouActionButton should suppress hover ripples",
            pendingBitmap.sameAs(primaryHost.captureToImage().asAndroidBitmap()),
        )
        primaryButton.performMouseInput { press() }
        compose.mainClock.advanceTimeBy(150)
        assertTrue(
            "Pending OkouActionButton should suppress press ripples",
            pendingBitmap.sameAs(primaryHost.captureToImage().asAndroidBitmap()),
        )
        primaryButton.performMouseInput {
            release()
            exit()
        }
        primaryButton.performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle {
            assertEquals(1, primaryClicks)
            pending.value = false
        }
        primaryButton.assertIsEnabled().assertIsFocused()
        assertTrue(
            "Returning from pending to enabled should restore the onPrimary focus outline",
            enabledPrimaryBitmap.sameAs(primaryHost.captureToImage().asAndroidBitmap()),
        )
    }

    @Test
    fun settingsSheetBackButtonDrawsKeyboardFocusOutline() {
        val keyboard =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) = true
            }
        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides keyboard) {
                OkouTheme(dark = false) {
                    SettingsSheet(
                        title = "Accounts",
                        onDismiss = {},
                        showBack = true,
                        onBack = {},
                    ) {
                        Text("Body")
                    }
                }
            }
        }

        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val back =
            compose.onNodeWithContentDescription(compose.activity.getString(UiR.string.okou_back))
        back.assertIsDisplayed().assertIsNotFocused()
        val before = back.captureToImage().toPixelMap()
        back.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val after = back.captureToImage().toPixelMap()
        assertTrue(
            "SettingsSheetBackButton should draw a 2dp keyboard focus outline",
            hasAddedColorPixels(before, after, colors.onBackground.toArgb()),
        )
    }

    @Test
    fun okouConfirmationDialogOmitsCancelButtonWhenDismissLabelIsNull() {
        var confirmed = 0
        compose.setContent {
            OkouTheme(dark = false) {
                OkouConfirmationDialog(
                    title = "Update Mac Studio",
                    confirm = "Close",
                    dismissLabel = null,
                    onDismiss = {},
                    onConfirm = { confirmed++ },
                ) {
                    Text("This computer must be online to update remotely.")
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("Update Mac Studio").assertIsDisplayed()
        compose.onNodeWithText("Cancel").assertDoesNotExist()
        compose.onNodeWithText("Close").assertIsDisplayed().performClick()
        assertEquals(1, confirmed)
    }

    @Test
    fun okouFieldCheckboxAndRadioRenderStatesSupportingTextAndDisabledStyle() {
        val checked = mutableStateOf(false)
        val selected = mutableStateOf(0)
        compose.setContent {
            OkouTheme(dark = false) {
                Surface {
                    Column {
                        OkouFieldRadio(
                            label = "Only me",
                            selected = selected.value == 0,
                            enabled = true,
                            modifier = Modifier.testTag("field_radio_0"),
                        ) {
                            selected.value = 0
                        }
                        OkouFieldRadio(
                            label = "Whole organization",
                            selected = selected.value == 1,
                            enabled = true,
                            modifier = Modifier.testTag("field_radio_1"),
                        ) {
                            selected.value = 1
                        }
                        OkouFieldCheckbox(
                            label = "Alice",
                            checked = checked.value,
                            enabled = true,
                            supportingText = "alice@okou.ai",
                            modifier = Modifier.testTag("field_checkbox_enabled"),
                        ) {
                            checked.value = it
                        }
                        OkouFieldCheckbox(
                            label = "Disabled member",
                            checked = false,
                            enabled = false,
                            supportingText = "disabled@okou.ai",
                            modifier = Modifier.testTag("field_checkbox_disabled"),
                        ) {}
                    }
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithTag("field_radio_0").assertIsSelected()
        compose.onNodeWithTag("field_radio_1").assertIsNotSelected().performClick()
        compose.onNodeWithTag("field_radio_1").assertIsSelected()
        compose.onNodeWithTag("field_radio_0").assertIsNotSelected()

        compose.onNodeWithText("alice@okou.ai").assertIsDisplayed()
        compose.onNodeWithTag("field_checkbox_enabled").assertIsOff().performClick()
        compose.onNodeWithTag("field_checkbox_enabled").assertIsOn()

        compose.onNodeWithTag("field_checkbox_disabled").assertIsNotEnabled()
    }

    @Test
    fun okouActionButtonWithLeadingIconRetainsPendingFocusAndSuppressesRipples() {
        val keyboard =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) = true
            }
        val pending = mutableStateOf(false)
        var clicks = 0
        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides keyboard) {
                OkouTheme(dark = false) {
                    Surface {
                        Box(Modifier.padding(8.dp).testTag("icon_action_host")) {
                            OkouActionButton(
                                label = "New",
                                onClick = { clicks++ },
                                modifier = Modifier.testTag("icon_action_btn"),
                                enabled = !pending.value,
                                treatment = OkouActionTreatment.Text,
                                pending = pending.value,
                                announcePending = false,
                                leadingIcon = {
                                    Icon(
                                        painterResource(UiR.drawable.okou_ic_add),
                                        contentDescription = null,
                                        modifier = Modifier.size(ButtonDefaults.IconSize),
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }

        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val host = compose.onNodeWithTag("icon_action_host")
        val button = compose.onNodeWithTag("icon_action_btn")
        val before = host.captureToImage().toPixelMap()
        button.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        assertTrue(
            "Icon OkouActionButton should draw an onSurface keyboard focus outline",
            hasAddedColorPixels(
                before,
                host.captureToImage().toPixelMap(),
                colors.onSurface.toArgb(),
            ),
        )

        button.performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle {
            assertEquals(1, clicks)
            pending.value = true
        }
        button.assertIsFocused().assertIsNotEnabled()
        assertFalse(
            "Pending OkouActionButton with announcePending = false must not attach a live region",
            SemanticsProperties.LiveRegion in button.fetchSemanticsNode().config,
        )
        val pendingImage = host.captureToImage()
        assertTrue(
            "Pending icon OkouActionButton should retain an onSurface keyboard focus outline",
            hasColorPixels(pendingImage.toPixelMap(), colors.onSurface.toArgb()),
        )
        val pendingBitmap = pendingImage.asAndroidBitmap()
        button.performMouseInput { moveTo(center) }
        assertTrue(
            "Pending icon OkouActionButton should suppress hover ripples",
            pendingBitmap.sameAs(host.captureToImage().asAndroidBitmap()),
        )
        button.performMouseInput { press() }
        compose.mainClock.advanceTimeBy(150)
        assertTrue(
            "Pending icon OkouActionButton should suppress press ripples",
            pendingBitmap.sameAs(host.captureToImage().asAndroidBitmap()),
        )
        button.performMouseInput {
            release()
            exit()
        }
        button.performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle { assertEquals(1, clicks) }
    }

    @Test
    fun okouActionButtonAtFullTouchHeightKeepsTwoDpVerticalFocusInset() {
        val keyboard =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) = true
            }
        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides keyboard) {
                OkouTheme(dark = false) {
                    Surface {
                        Box(Modifier.padding(8.dp)) {
                            OkouActionButton(
                                label = "Continue",
                                onClick = {},
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag("full_height_primary_btn"),
                                treatment = OkouActionTreatment.Primary,
                            )
                        }
                    }
                }
            }
        }

        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val button = compose.onNodeWithTag("full_height_primary_btn")
        val before = button.captureToImage().toPixelMap()
        val topBandPx = with(compose.density) { 4.dp.roundToPx() }
        button.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val after = button.captureToImage().toPixelMap()
        assertTrue(
            "48dp-tall Primary OkouActionButton should draw its onPrimary focus outline within the top/bottom 4dp pill edge",
            hasAddedColorPixelsInMargin(before, after, colors.onPrimary.toArgb(), topBandPx),
        )
    }

    @Test
    fun settingsRowClickableClipsPressRippleToRoundedCorners() {
        compose.setContent {
            OkouTheme(dark = false) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.padding(8.dp)) {
                        SettingsRow(
                            title = "Attachment.pdf",
                            leading = {},
                            modifier = Modifier.testTag("clipped_settings_row"),
                            onClick = {},
                        )
                    }
                }
            }
        }

        val row = compose.onNodeWithTag("clipped_settings_row")
        val before = row.captureToImage().toPixelMap()
        val topLeftBefore = before[0, 0].toArgb()
        val topCenterBefore = before[before.width / 2, 2].toArgb()
        row.performMouseInput {
            moveTo(center)
            press()
        }
        compose.mainClock.advanceTimeBy(150)
        val pressed = row.captureToImage().toPixelMap()
        row.performMouseInput { release() }
        assertTrue(
            "SettingsRow press should draw a visible ripple inside its bounds",
            pressed[pressed.width / 2, 2].toArgb() != topCenterBefore,
        )
        assertEquals(
            "SettingsRow press ripple must stay clipped inside its 12dp rounded corners",
            topLeftBefore,
            pressed[0, 0].toArgb(),
        )
    }

    @Test
    fun okouThemeDrawsDefaultKeyboardFocusOutlineForPlainMaterialButton() {
        val keyboard =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) = true
            }
        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides keyboard) {
                OkouTheme(dark = false) {
                    Surface {
                        Box(Modifier.padding(8.dp).testTag("plain_icon_button_host")) {
                            IconButton(
                                onClick = {},
                                modifier = Modifier.testTag("plain_icon_button"),
                            ) {
                                Icon(
                                    painterResource(UiR.drawable.okou_ic_add),
                                    contentDescription = "Add",
                                )
                            }
                        }
                    }
                }
            }
        }

        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val host = compose.onNodeWithTag("plain_icon_button_host")
        val button = compose.onNodeWithTag("plain_icon_button")
        val before = host.captureToImage().toPixelMap()
        button.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        assertTrue(
            "OkouTheme should draw a default onSurface keyboard focus outline on plain Material buttons",
            hasAddedColorPixels(
                before,
                host.captureToImage().toPixelMap(),
                colors.onSurface.toArgb(),
            ),
        )
    }

    private fun hasColorPixels(pixels: PixelMap, targetArgb: Int): Boolean {
        for (x in 0 until pixels.width) {
            for (y in 0 until pixels.height) {
                if (pixels[x, y].toArgb() == targetArgb) return true
            }
        }
        return false
    }

    private fun hasAddedColorPixelsInMargin(
        before: PixelMap,
        after: PixelMap,
        targetArgb: Int,
        marginPx: Int,
    ): Boolean {
        val width = minOf(before.width, after.width)
        val height = minOf(before.height, after.height)
        for (x in 0 until width) {
            for (y in 0 until minOf(marginPx, height)) {
                if (after[x, y].toArgb() == targetArgb && before[x, y].toArgb() != targetArgb) {
                    return true
                }
            }
            for (y in (height - marginPx).coerceAtLeast(0) until height) {
                if (after[x, y].toArgb() == targetArgb && before[x, y].toArgb() != targetArgb) {
                    return true
                }
            }
        }
        return false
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
