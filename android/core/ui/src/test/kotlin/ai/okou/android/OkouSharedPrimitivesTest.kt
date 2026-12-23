package ai.okou.android

import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.LocalChatCardActions
import ai.okou.android.designsystem.components.listsandrows.OkouCheckRow
import ai.okou.android.designsystem.foundations.OkouLightColors
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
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
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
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
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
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
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
class OkouSharedPrimitivesTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun okouSegmentedItemAppliesPaddingSemanticsAndDisabledState() {
        var clicks = 0
        val selected = mutableStateOf(false)
        compose.setContent {
            OkouTheme(dark = false) {
                Surface {
                    Column {
                        OkouSegmentedItem(
                            position = SegmentedRowPosition(0, 3),
                            onClick = { clicks++ },
                            modifier = Modifier.testTag("padded_first"),
                        ) {
                            Text("First")
                        }
                        OkouSegmentedItem(
                            position = SegmentedRowPosition(1, 3),
                            modifier = Modifier.testTag("padded_readonly"),
                        ) {
                            Text("Read-only")
                        }
                        OkouSegmentedItem(
                            position = SegmentedRowPosition(2, 3),
                            onClick = {},
                            selected = selected.value,
                            modifier = Modifier.testTag("selectable_row"),
                        ) {
                            Text("Selectable")
                        }
                        OkouSegmentedItem(
                            position = SegmentedRowPosition(0, 1),
                            applyRowPadding = false,
                            modifier = Modifier.testTag("unpadded_readonly"),
                        ) {
                            Text("Container padded")
                        }
                        OkouSegmentedItem(
                            position = SegmentedRowPosition(0, 1),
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

        val first = compose.onNodeWithTag("padded_first")
        val second = compose.onNodeWithTag("padded_readonly")
        val unpadded = compose.onNodeWithTag("unpadded_readonly")

        first.performClick()
        assertEquals(1, clicks)
        assertFalse(SemanticsProperties.Selected in first.fetchSemanticsNode().config)
        second.assertHasNoClickAction()
        unpadded.assertHasNoClickAction()

        val firstBounds = first.getUnclippedBoundsInRoot()
        val secondBounds = second.getUnclippedBoundsInRoot()
        val unpaddedBounds = unpadded.getUnclippedBoundsInRoot()
        assertEquals(16.dp, firstBounds.left)
        assertEquals(16.dp, secondBounds.left)
        assertEquals(ListItemDefaults.SegmentedGap, secondBounds.top - firstBounds.bottom)
        assertEquals(0.dp, unpaddedBounds.left)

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
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun okouSkeletonPrimitivesUseTheSkeletonGreyAndReserveLineHeight() {
        val expected = OkouLightColors.tokens.skeleton
        // Hold the clock so the shared shimmer band has not reached the sampled pixel.
        compose.mainClock.autoAdvance = false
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
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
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
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun okouFilterChipPairsFocusOutlineWithSelectionAndReservesMultiSelectSlot() {
        val keyboard = keyboardInputModeManager()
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
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun okouActionButtonDrawsPairedKeyboardFocusOutlinesAndSuppressesPendingRipples() {
        val keyboard = keyboardInputModeManager(acceptAllRequests = true)
        val pending = mutableStateOf(false)
        var primaryClicks = 0
        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides keyboard) {
                OkouTheme(dark = false) {
                    Surface {
                        Column(Modifier.padding(12.dp)) {
                            Box(Modifier.testTag("primary_action_host").padding(4.dp)) {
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
                            Box(Modifier.testTag("outline_action_host").padding(4.dp)) {
                                OkouActionButton(
                                    label = "Retry",
                                    onClick = {},
                                    modifier = Modifier.testTag("outline_action_btn"),
                                    treatment = OkouActionTreatment.Outline,
                                )
                            }
                            Box(Modifier.testTag("text_action_host").padding(4.dp)) {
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
        // The compact button is drawn at the full 48 dp touch target (iOS 44 pt); each host adds a
        // 4 dp margin around it, where no focus outline may be drawn.
        val expectedMarginPx = with(compose.density) { 4.dp.roundToPx() }

        val outlineHost = compose.onNodeWithTag("outline_action_host")
        val outlineButton = compose.onNodeWithTag("outline_action_btn")
        val outlineHostBefore = outlineHost.captureToImage().toPixelMap()
        val outlineButtonBefore = outlineButton.captureToImage().toPixelMap()
        val outlineMarginPx = (outlineHostBefore.height - outlineButtonBefore.height) / 2
        assertTrue(
            "Outline host (${outlineHostBefore.height}px) should wrap the centered 48dp button (${outlineButtonBefore.height}px) with a 4dp margin",
            outlineMarginPx >= expectedMarginPx,
        )
        outlineButton.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val outlineHostAfter = outlineHost.captureToImage().toPixelMap()
        val outlineButtonAfter = outlineButton.captureToImage().toPixelMap()
        assertTrue(
            "Outline OkouActionButton should draw an onSurface keyboard focus outline",
            hasAddedColorPixels(outlineButtonBefore, outlineButtonAfter, colors.onSurface.toArgb()),
        )
        assertFalse(
            "Outline OkouActionButton focus outline must stay inside its 48dp button",
            hasAddedColorPixelsInMargin(
                outlineHostBefore,
                outlineHostAfter,
                colors.onSurface.toArgb(),
                outlineMarginPx,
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
        val primaryMarginPx = (primaryHostBefore.height - primaryButtonBefore.height) / 2
        assertTrue(
            "Primary host (${primaryHostBefore.height}px) should wrap the centered 48dp button (${primaryButtonBefore.height}px) with a 4dp margin",
            primaryMarginPx >= expectedMarginPx,
        )
        primaryButton.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val enabledPrimaryImage = primaryHost.captureToImage()
        val enabledPrimaryBitmap = enabledPrimaryImage.asAndroidBitmap()
        val enabledPrimaryHostPixels = enabledPrimaryImage.toPixelMap()
        val enabledPrimaryButtonPixels = primaryButton.captureToImage().toPixelMap()
        assertTrue(
            "Enabled Primary OkouActionButton should draw its ink-label keyboard focus outline",
            hasAddedColorPixels(
                primaryButtonBefore,
                enabledPrimaryButtonPixels,
                OkouLightColors.onPrimaryAction.toArgb(),
            ),
        )
        assertFalse(
            "Enabled Primary OkouActionButton focus outline must stay inside its 48dp button",
            hasAddedColorPixelsInMargin(
                primaryHostBefore,
                enabledPrimaryHostPixels,
                OkouLightColors.onPrimaryAction.toArgb(),
                primaryMarginPx,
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
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun settingsSheetBackButtonDrawsKeyboardFocusOutline() {
        val keyboard = keyboardInputModeManager(acceptAllRequests = true)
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
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun okouActionButtonWithLeadingIconRetainsPendingFocusAndSuppressesRipples() {
        val keyboard = keyboardInputModeManager(acceptAllRequests = true)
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
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun okouActionButtonInACardRowTakesCardMetricsAndKeepsPendingFocus() {
        val keyboard = keyboardInputModeManager(acceptAllRequests = true)
        val pending = mutableStateOf(false)
        var clicks = 0
        compose.setContent {
            CompositionLocalProvider(
                LocalInputModeManager provides keyboard,
                LocalChatCardActions provides true,
            ) {
                OkouTheme(dark = false) {
                    Surface {
                        Box(Modifier.testTag("card_action_host").padding(8.dp)) {
                            OkouActionButton(
                                label = "Allow",
                                onClick = { clicks++ },
                                modifier = Modifier.testTag("card_action_btn"),
                                enabled = !pending.value,
                                pending = pending.value,
                            )
                        }
                    }
                }
            }
        }

        val host = compose.onNodeWithTag("card_action_host")
        val button = compose.onNodeWithTag("card_action_btn")
        assertEquals(
            "A card action is iOS ChatCardButtonStyle's 44dp control",
            44f,
            button.getUnclippedBoundsInRoot().let { it.bottom - it.top }.value,
            0.5f,
        )
        val before = host.captureToImage().toPixelMap()
        button.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        assertTrue(
            "A card's primary action should draw its ink-label keyboard focus outline",
            hasAddedColorPixels(
                before,
                host.captureToImage().toPixelMap(),
                OkouLightColors.onPrimaryAction.toArgb(),
            ),
        )

        button.performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle {
            assertEquals(1, clicks)
            pending.value = true
        }
        button.assertIsFocused().assertIsNotEnabled()
        assertTrue(
            "A pending card action announces its progress",
            SemanticsProperties.LiveRegion in button.fetchSemanticsNode().config,
        )
        val pendingBitmap = host.captureToImage().asAndroidBitmap()
        button.performMouseInput {
            moveTo(center)
            press()
        }
        compose.mainClock.advanceTimeBy(150)
        assertTrue(
            "A pending card action should suppress hover and press ripples",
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
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun okouActionButtonAtFullTouchHeightKeepsTwoDpVerticalFocusInset() {
        val keyboard = keyboardInputModeManager(acceptAllRequests = true)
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
            "48dp-tall Primary OkouActionButton should draw its ink-label focus outline within the top/bottom 4dp pill edge",
            hasAddedColorPixelsInMargin(
                before,
                after,
                OkouLightColors.onPrimaryAction.toArgb(),
                topBandPx,
            ),
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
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
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun okouThemeDrawsDefaultKeyboardFocusOutlineForPlainMaterialButton() {
        val keyboard = keyboardInputModeManager(acceptAllRequests = true)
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

    private val defaultColors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
    private val rowSurface = defaultColors.surfaceContainerLow
    private val disabledContent = defaultColors.onSurface.copy(alpha = 0.38f)

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    // Lucide's 2-unit stroke is under two pixels at mdpi, too thin to hold a solid pixel.
    @Config(qualifiers = "+xxhdpi")
    fun disabledSettingsRowCompositesEverySlotOnceInBothLayouts() {
        val stacked = mutableStateOf(false)
        var clicks = 0
        renderRowSurface {
            SettingsRow(
                "Image model",
                leading = { ColorSlot("leading") },
                modifier = Modifier.testTag("row"),
                value = "Confirmed model",
                onClick = { clicks++ },
                enabled = false,
                valueLeading = { ColorSlot("value icon") },
                supportingText = "Image generation is off",
                valueBelowTitle = stacked.value,
            )
        }
        val row = compose.onNodeWithTag("row").assertIsNotEnabled()
        row.performTouchInput { click() }
        assertEquals(0, clicks)
        for (valueBelowTitle in listOf(false, true)) {
            compose.runOnIdle { stacked.value = valueBelowTitle }
            assertTextColor(
                disabledContent,
                "Image model",
                "Confirmed model",
                "Image generation is off",
            )
            assertSlotColor("leading", disabledContent.compositeOver(rowSurface))
            assertSlotColor("value icon", disabledContent.compositeOver(rowSurface))
            assertTrailingColor(row, disabledContent.compositeOver(rowSurface))
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun disabledSwitchRowUsesTheSameContentColorAndKeepsItsConfirmedState() {
        val checked = mutableStateOf<Boolean?>(true)
        renderRowSurface {
            SettingsSwitchRow(
                "Image generation",
                leading = { ColorSlot("switch icon") },
                checked = checked.value,
                onCheckedChange = null,
                supportingText = "Tool availability",
            )
        }
        val row = compose.onNodeWithText("Image generation")
        row.assertIsNotEnabled().assertIsOn()
        assertTextColor(disabledContent, "Image generation", "Tool availability")
        assertSlotColor("switch icon", disabledContent.compositeOver(rowSurface))
        compose.runOnIdle { checked.value = null }
        row.assertIsNotEnabled().assertHasNoClickAction()
        assertTextColor(disabledContent, "Image generation", "Tool availability")
        assertSlotColor("switch icon", disabledContent.compositeOver(rowSurface))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun disabledCheckRowRetainsSelectionAndDimsEverySlotWithoutAFill() {
        val selected = mutableStateOf(false)
        val enabled = mutableStateOf(true)
        var clicks = 0
        renderRowSurface {
            OkouCheckRow(
                "Model option",
                selected = selected.value,
                onClick = { clicks++ },
                modifier = Modifier.testTag("radio"),
                leading = { ColorSlot("radio icon") },
                detail = "Restricted for this plan",
                enabled = enabled.value,
            )
        }
        // As on iOS the row has no fill: the checkmark alone carries the choice, and the graphic
        // and
        // title stay in the text colour.
        val row = compose.onNodeWithTag("radio").assertIsEnabled().assertIsNotSelected()
        assertTextColor(defaultColors.onSurface, "Model option")
        assertSlotColor("radio icon", defaultColors.onSurface)
        assertNoTrailingMark(row)
        assertRowSurface(row, rowSurface)

        compose.runOnIdle { selected.value = true }
        row.assertIsEnabled().assertIsSelected()
        assertTextColor(defaultColors.onSurface, "Model option")
        assertSlotColor("radio icon", defaultColors.onSurface)
        assertTrailingColor(row, defaultColors.onSurface)
        assertRowSurface(row, rowSurface)

        compose.runOnIdle { enabled.value = false }
        row.assertIsNotEnabled().assertIsSelected()
        row.performTouchInput { click() }
        assertEquals(0, clicks)
        assertTextColor(disabledContent, "Model option", "Restricted for this plan")
        assertSlotColor("radio icon", disabledContent.compositeOver(rowSurface))
        assertTrailingColor(row, disabledContent.compositeOver(rowSurface))
        assertRowSurface(row, rowSurface)

        compose.runOnIdle { selected.value = false }
        row.assertIsNotEnabled().assertIsNotSelected()
        assertTextColor(disabledContent, "Model option", "Restricted for this plan")
        assertSlotColor("radio icon", disabledContent.compositeOver(rowSurface))
        assertNoTrailingMark(row)
        assertRowSurface(row, rowSurface)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun choiceKeepsTheTextColourWhenSelectedAndDimsEverySlotWhenDisabled() {
        val enabled = mutableStateOf(true)
        renderRowSurface {
            Column {
                SettingsChoiceRow(
                    "Current setting",
                    selected = true,
                    enabled = enabled.value,
                    onClick = {},
                    modifier = Modifier.testTag("check"),
                    leading = { ColorSlot("check icon") },
                    trailing = { Text("Details", color = it) },
                )
                SettingsChoiceRow(
                    "Custom indicator",
                    selected = true,
                    enabled = enabled.value,
                    onClick = {},
                    selectionIndicator = { ColorSlot("custom mark", it) },
                )
            }
        }
        // As on iOS a chosen row has no fill: the checkmark alone carries the choice.
        val row = compose.onNodeWithTag("check").assertIsSelected().assertIsEnabled()
        assertTextColor(defaultColors.onSurface, "Current setting", "Details", "Custom indicator")
        assertSlotColor("check icon", defaultColors.onSurface)
        assertSlotColor("custom mark", defaultColors.onSurface)
        assertTrailingColor(row, defaultColors.onSurface)
        assertRowSurface(row, rowSurface)
        compose.runOnIdle { enabled.value = false }
        row.assertIsSelected().assertIsNotEnabled()
        assertTextColor(disabledContent, "Current setting", "Details", "Custom indicator")
        val expected = disabledContent.compositeOver(rowSurface)
        assertTrailingColor(row, expected)
        assertSlotColor("check icon", expected)
        assertSlotColor("custom mark", expected)
        assertRowSurface(row, rowSurface)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun settingsSectionLeadingSlotUsesOnSurfaceVariantAndMergesIntoOneHeading() {
        renderRowSurface {
            SettingsSection("ChatGPT", leading = { ColorSlot("section icon") }) {
                Text("Account row")
            }
        }
        assertSlotColor("section icon", defaultColors.onSurfaceVariant)
        compose
            .onNode(isHeading() and hasText("ChatGPT"))
            .assertIsDisplayed()
            .assertTextEquals("ChatGPT")
        compose.onAllNodes(isHeading()).assertCountEquals(1)
    }

    private fun renderRowSurface(content: @Composable () -> Unit) {
        compose.setContent {
            OkouTheme(dark = false) { Surface(color = rowSurface, content = content) }
        }
    }

    @Composable
    private fun ColorSlot(tag: String, color: Color = LocalContentColor.current) {
        Box(Modifier.size(20.dp).background(color).testTag(tag))
    }

    private fun assertTextColor(expected: Color, vararg texts: String) {
        for (text in texts) {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(text, useUnmergedTree = true).performSemanticsAction(
                SemanticsActions.GetTextLayoutResult,
            ) {
                assertTrue(it(layouts))
            }
            assertEquals(text, expected, layouts.single().layoutInput.style.color)
        }
    }

    private fun assertSlotColor(tag: String, expected: Color) {
        val pixels =
            compose.onNodeWithTag(tag, useUnmergedTree = true).captureToImage().toPixelMap()
        assertTrue(tag, matchesColor(pixels[pixels.width / 2, pixels.height / 2], expected))
    }

    private fun assertTrailingColor(row: SemanticsNodeInteraction, expected: Color) {
        val pixels = row.captureToImage().toPixelMap()
        val slotWidth = with(compose.density) { 40.dp.roundToPx() }
        val markerPresent =
            (pixels.width - slotWidth until pixels.width).any { x ->
                (0 until pixels.height).any { y -> matchesColor(pixels[x, y], expected) }
            }
        assertTrue("Expected trailing marker with $expected", markerPresent)
    }

    private fun assertNoTrailingMark(row: SemanticsNodeInteraction) {
        val pixels = row.captureToImage().toPixelMap()
        val slotWidth = with(compose.density) { 40.dp.roundToPx() }
        for (x in pixels.width - slotWidth until pixels.width) {
            for (y in 0 until pixels.height) assertEquals(rowSurface, pixels[x, y])
        }
    }

    private fun assertRowSurface(row: SemanticsNodeInteraction, expected: Color) {
        val pixels = row.captureToImage().toPixelMap()
        assertEquals(expected, pixels[pixels.width / 2, 2])
    }

    private fun matchesColor(actual: Color, expected: Color): Boolean =
        abs(expected.red - actual.red) <= 1.5f / 255 &&
            abs(expected.green - actual.green) <= 1.5f / 255 &&
            abs(expected.blue - actual.blue) <= 1.5f / 255
}
