package ai.okou.android

import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.LocalChatCardActions
import ai.okou.android.designsystem.components.listsandrows.OkouCheckRow
import ai.okou.android.designsystem.foundations.OkouLightColors
import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsNodeInteraction as Node
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
class OkouSharedPrimitivesTest : CoreUiActivityFixture() {

    @Test
    fun segmentedRowsDistinguishActionsReadOnlyAndDisabledChoices() {
        var clicks = 0
        val selected = mutableStateOf(false)
        renderThemed {
            Column {
                OkouSegmentedItem(
                    position = SegmentedRowPosition(0, 3),
                    onClick = { clicks++ },
                    modifier = Modifier.testTag("padded_first"),
                ) {
                    Text("First")
                }
                OkouSegmentedItem(SegmentedRowPosition(1, 3), Modifier.testTag("padded_readonly")) {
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
                    onClick = {},
                    enabled = false,
                    modifier = Modifier.testTag("disabled_row"),
                ) {
                    Text("Disabled")
                }
            }
        }
        val first = tag("padded_first")
        val second = tag("padded_readonly")
        first.performClick()
        assertEquals(1, clicks)
        assertFalse(SemanticsProperties.Selected in first.fetchSemanticsNode().config)
        second.assertHasNoClickAction()
        val selectable = tag("selectable_row")
        selectable.assertIsNotSelected()
        compose.runOnIdle { selected.value = true }
        selectable.assertIsSelected()
        tag("disabled_row").assertIsNotEnabled()
    }

    @Test
    fun paneReadFeedbackHostOrdersNoticesAndAppliesSurfaceModifier() {
        val announcements = PaneReadAnnouncements()
        val older = PaneReadNotice(1, UiR.string.browser_unavailable)
        val newer = PaneReadNotice(2, UiR.string.chat_rename_save_failed)
        val notices = mutableStateOf(listOf(newer, older))
        renderThemed(surfaceColor = null) {
            PaneReadFeedbackHost(
                notices = notices.value,
                announcements = announcements,
                surfaceModifier = Modifier.testTag("shared_read_feedback"),
            )
        }
        val firstText = compose.activity.getString(older.message)
        val secondText = compose.activity.getString(newer.message)
        tag("shared_read_feedback").assertIsDisplayed()
        text(firstText).assertIsDisplayed()
        text(secondText).assertDoesNotExist()
        compose.mainClock.advanceTimeBy(5_300)
        text(secondText).assertIsDisplayed()
        compose.runOnIdle { notices.value = emptyList() }
        text(secondText).assertDoesNotExist()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun indeterminateProgressIndicatorsPauseBelowStartedAndResume() {
        val maxState = mutableStateOf(Lifecycle.State.RESUMED)
        val scale = mutableFloatStateOf(1f)
        var expectedTrack = Color.Unspecified
        var expectedIndicator = Color.Unspecified
        compose.withManualClock {
            renderThemed {
                expectedTrack = ProgressIndicatorDefaults.linearTrackColor
                expectedIndicator = ProgressIndicatorDefaults.linearColor
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    ScopedEntryLifecycleOwner(maxState.value) {
                        Column(Modifier.width(200.dp)) {
                            OkouCircularProgressIndicator(Modifier.testTag("lifecycle_circular"))
                            OkouLinearProgressIndicator(
                                Modifier.fillMaxWidth().testTag("lifecycle_linear"),
                            )
                        }
                    }
                }
            }
            compose.drawFrame()
            compose.mainClock.advanceTimeBy(352)
            val circular = tag("lifecycle_circular")
            val linear = tag("lifecycle_linear")
            fun assertMotion(animated: Boolean) {
                val circularBefore = circular.captureToImage().asAndroidBitmap()
                val image = linear.captureToImage()
                val linearBefore = image.asAndroidBitmap()
                if (!animated) {
                    val pixels = image.toPixelMap()
                    val midY = pixels.height / 2
                    assertEquals(expectedIndicator, pixels[pixels.width * 15 / 100, midY])
                    assertEquals(expectedTrack, pixels[pixels.width * 60 / 100, midY])
                }
                compose.mainClock.advanceTimeBy(if (animated) 200 else 400)
                val state = maxState.value
                fun checkIndicator(label: String, before: Bitmap, after: Bitmap) =
                    assertEquals("$label animation at $state", animated, !before.sameAs(after))
                checkIndicator(
                    "Circular",
                    circularBefore,
                    circular.captureToImage().asAndroidBitmap(),
                )
                checkIndicator("Linear", linearBefore, linear.captureToImage().asAndroidBitmap())
            }

            assertMotion(animated = true)

            // Back-stacked destinations drop to CREATED while the host Activity stays RESUMED.
            compose.runOnIdle { maxState.value = Lifecycle.State.CREATED }
            compose.drawFrames(2)
            assertMotion(animated = false)

            // Visible underlays move to STARTED and resume animating.
            compose.runOnIdle { maxState.value = Lifecycle.State.STARTED }
            compose.drawFrame()
            compose.mainClock.advanceTimeBy(352)
            assertMotion(animated = true)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun okouFilterChipPairsFocusOutlineWithSelectionAndReservesMultiSelectSlot() {
        val multiSelected = mutableStateOf(false)
        var multiClicks = 0
        renderThemed(keyboard = true, acceptAllRequests = false) {
            Column {
                FocusHost("unselected_chip_host") {
                    OkouFilterChip(
                        selected = false,
                        onClick = {},
                        label = { Text("Filter") },
                        modifier = Modifier.testTag("single_chip"),
                    )
                }
                FocusHost("selected_chip_host") {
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
        assertDrawsFocusOutline("single_chip", "unselected_chip_host", defaultColors.onSurface)
        assertDrawsFocusOutline(
            "selected_chip",
            "selected_chip_host",
            defaultColors.onSecondaryContainer,
        )
        val singleBounds = tag("single_chip").bounds()
        val multiChip = tag("multi_chip")
        multiChip.assertIsNotSelected()
        val multiUnselectedBounds = multiChip.bounds()
        val message =
            "multiSelect OkouFilterChip should reserve leading icon space while unselected"
        assertTrue(message, multiUnselectedBounds.width > singleBounds.width)
        multiChip.performClick()
        assertEquals(1, multiClicks)
        multiChip.assertIsSelected()
        assertEquals(multiUnselectedBounds.width, multiChip.bounds().width)
        tag("disabled_chip").assertIsNotEnabled()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun okouActionButtonDrawsPairedKeyboardFocusOutlinesAndSuppressesPendingRipples() {
        val pending = mutableStateOf(false)
        val announcePending = mutableStateOf(true)
        var primaryClicks = 0
        renderThemed(keyboard = true) {
            Column(Modifier.padding(12.dp)) {
                FocusHost("primary_action_host") {
                    OkouActionButton(
                        label = if (pending.value) "Saving…" else "Save",
                        onClick = { primaryClicks++ },
                        modifier = Modifier.testTag("primary_action_btn"),
                        enabled = !pending.value,
                        treatment = OkouActionTreatment.Primary,
                        layoutLabels = listOf("Save", "Saving…"),
                        pending = pending.value,
                        announcePending = announcePending.value,
                    )
                }
                FocusHost("outline_action_host") {
                    OkouActionButton(
                        label = "Retry",
                        onClick = {},
                        modifier = Modifier.testTag("outline_action_btn"),
                        treatment = OkouActionTreatment.Outline,
                    )
                }
                FocusHost("text_action_host") {
                    OkouActionButton(
                        label = "Cancel",
                        onClick = {},
                        modifier = Modifier.testTag("text_action_btn"),
                        treatment = OkouActionTreatment.Text,
                    )
                }
            }
        }
        assertPillFocusOutline("outline_action_btn", "outline_action_host", defaultColors.onSurface)
        assertDrawsFocusOutline("text_action_btn", "text_action_host", defaultColors.onSurface)
        val primaryHost = tag("primary_action_host")
        val primaryButton = tag("primary_action_btn")
        val enabledPrimaryBitmap =
            assertPillFocusOutline(
                "primary_action_btn",
                "primary_action_host",
                OkouLightColors.onPrimaryAction,
            )
        primaryButton.performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle {
            assertEquals(1, primaryClicks)
            pending.value = true
        }
        assertPendingFocusAndNoRipples(primaryHost, primaryButton) { primaryClicks }
        compose.runOnIdle { announcePending.value = false }
        assertFalse(
            "Pending Primary OkouActionButton with announcePending=false should omit live region",
            SemanticsProperties.LiveRegion in primaryButton.fetchSemanticsNode().config,
        )
        compose.runOnIdle { pending.value = false }
        primaryButton.assertIsEnabled().assertIsFocused()
        assertTrue(
            "Returning from pending to enabled should restore the onPrimary focus outline",
            enabledPrimaryBitmap.sameAs(primaryHost.captureToImage().asAndroidBitmap()),
        )
    }

    @Test
    fun okouConfirmationDialogOmitsCancelButtonWhenDismissLabelIsNull() {
        var confirmed = 0
        renderThemed(surfaceColor = null) {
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
        compose.waitForIdle()
        text("Update Mac Studio").assertIsDisplayed()
        text("Cancel").assertDoesNotExist()
        text("Close").assertIsDisplayed().performClick()
        assertEquals(1, confirmed)
    }

    @Test
    fun fieldChoicesExposeSelectionSupportingTextAndDisabledState() {
        val checked = mutableStateOf(false)
        val selected = mutableStateOf(0)
        renderThemed {
            Column {
                listOf("Only me", "Whole organization").forEachIndexed { index, label ->
                    OkouFieldRadio(
                        label = label,
                        selected = selected.value == index,
                        enabled = true,
                        modifier = Modifier.testTag("field_radio_$index"),
                    ) {
                        selected.value = index
                    }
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
        compose.waitForIdle()
        tag("field_radio_0").assertIsSelected()
        tag("field_radio_1").assertIsNotSelected().performClick()
        tag("field_radio_1").assertIsSelected()
        tag("field_radio_0").assertIsNotSelected()
        text("alice@okou.ai").assertIsDisplayed()
        tag("field_checkbox_enabled").assertIsOff().performClick()
        tag("field_checkbox_enabled").assertIsOn()
        tag("field_checkbox_disabled").assertIsNotEnabled()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun settingsRowClickableClipsPressRippleToRoundedCorners() {
        renderThemed(surfaceColor = defaultColors.background) {
            Box(Modifier.padding(8.dp)) {
                SettingsRow(
                    title = "Attachment.pdf",
                    leading = {},
                    modifier = Modifier.testTag("clipped_settings_row"),
                    onClick = {},
                )
            }
        }
        val row = tag("clipped_settings_row")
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
        val diagnostic = "SettingsRow press should draw a visible ripple inside its bounds"
        assertTrue(diagnostic, pressed[pressed.width / 2, 2].toArgb() != topCenterBefore)
        val message = "SettingsRow press ripple must stay clipped inside its 12dp rounded corners"
        assertEquals(message, topLeftBefore, pressed[0, 0].toArgb())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun okouThemeDrawsDefaultKeyboardFocusOutlineForPlainMaterialButton() {
        renderThemed(keyboard = true) {
            FocusHost("plain_icon_button_host", padding = 8.dp) {
                IconButton(onClick = {}, modifier = Modifier.testTag("plain_icon_button")) {
                    Icon(painterResource(UiR.drawable.okou_ic_add), contentDescription = "Add")
                }
            }
        }
        assertDrawsFocusOutline(
            "plain_icon_button",
            "plain_icon_button_host",
            defaultColors.onSurface,
        )
    }

    private fun tag(value: String) = compose.onNodeWithTag(value)

    private fun text(value: String, unmerged: Boolean = false) =
        compose.onNodeWithText(value, useUnmergedTree = unmerged)

    private fun renderThemed(
        keyboard: Boolean = false,
        acceptAllRequests: Boolean = true,
        surfaceColor: Color? = Color.Unspecified,
        content: @Composable () -> Unit,
    ) {
        val mode = if (keyboard) keyboardInputModeManager(acceptAllRequests) else null
        compose.setContent {
            CompositionLocalProvider(
                LocalInputModeManager provides (mode ?: LocalInputModeManager.current),
            ) {
                OkouTheme(dark = false) {
                    when (surfaceColor) {
                        null -> content()
                        Color.Unspecified -> Surface(content = content)
                        else -> Surface(color = surfaceColor, content = content)
                    }
                }
            }
        }
    }

    @Composable
    private fun FocusHost(tag: String, padding: Dp = 4.dp, content: @Composable () -> Unit) {
        // The host captures the ground around its control, so an outline that spills out shows.
        Box(Modifier.testTag(tag).padding(padding)) { content() }
    }

    private fun assertDrawsFocusOutline(targetTag: String, captureTag: String, color: Color) {
        val captureNode = tag(captureTag)
        val before = captureNode.captureToImage().toPixelMap()
        tag(targetTag).performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        assertTrue(
            "$targetTag should draw $color keyboard focus outline",
            hasColorPixels(captureNode.captureToImage().toPixelMap(), color.toArgb(), before),
        )
    }

    private fun assertPillFocusOutline(buttonTag: String, hostTag: String, color: Color): Bitmap {
        val host = tag(hostTag)
        val button = tag(buttonTag)
        val expectedTouchMarginPx = with(compose.density) { 4.dp.roundToPx() }
        val hostBefore = host.captureToImage().toPixelMap()
        val buttonBefore = button.captureToImage().toPixelMap()
        val touchMarginPx = (hostBefore.height - buttonBefore.height) / 2
        val message =
            "$buttonTag host (${hostBefore.height}px) should wrap the centered 48dp button (${buttonBefore.height}px) with a 4dp touch margin"
        assertTrue(message, touchMarginPx >= expectedTouchMarginPx)
        button.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val hostImage = host.captureToImage()
        assertTrue(
            "$buttonTag should draw a keyboard focus outline",
            hasColorPixels(button.captureToImage().toPixelMap(), color.toArgb(), buttonBefore),
        )
        assertFalse(
            "$buttonTag focus outline must stay inside its centered 48dp button",
            hasColorPixels(hostImage.toPixelMap(), color.toArgb(), hostBefore, touchMarginPx),
        )
        return hostImage.asAndroidBitmap()
    }

    private fun assertPendingFocusAndNoRipples(host: Node, button: Node, clicks: () -> Int) {
        val initialClicks = clicks()
        button.assertIsFocused().assertIsNotEnabled()
        val diagnostic = "Pending Primary OkouActionButton should announce via live region"
        assertTrue(diagnostic, SemanticsProperties.LiveRegion in button.fetchSemanticsNode().config)
        val pendingImage = host.captureToImage()
        assertTrue(
            "Pending Primary OkouActionButton should retain an onSurface keyboard focus outline",
            hasColorPixels(pendingImage.toPixelMap(), defaultColors.onSurface.toArgb()),
        )
        val pendingBitmap = pendingImage.asAndroidBitmap()
        button.performMouseInput { moveTo(center) }
        val message = "Pending Primary OkouActionButton should suppress hover ripples"
        assertTrue(message, pendingBitmap.sameAs(host.captureToImage().asAndroidBitmap()))
        button.performMouseInput { press() }
        compose.mainClock.advanceTimeBy(150)
        val failureMessage = "Pending Primary OkouActionButton should suppress press ripples"
        assertTrue(failureMessage, pendingBitmap.sameAs(host.captureToImage().asAndroidBitmap()))
        button.performMouseInput {
            release()
            exit()
        }
        button.performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle { assertEquals(initialClicks, clicks()) }
    }

    private fun hasColorPixels(
        after: PixelMap,
        targetArgb: Int,
        before: PixelMap? = null,
        marginPx: Int? = null,
    ): Boolean {
        val width = if (before != null) minOf(before.width, after.width) else after.width
        val height = if (before != null) minOf(before.height, after.height) else after.height
        for (x in 0 until width) {
            for (y in 0 until height) {
                if (marginPx != null && y >= marginPx && y < height - marginPx) continue
                val matchesTarget = after[x, y].toArgb() == targetArgb
                if (matchesTarget && before?.get(x, y)?.toArgb() != targetArgb) return true
            }
        }
        return false
    }

    private val defaultColors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
    private val rowSurface = defaultColors.surfaceContainerLow
    private val disabledContent = defaultColors.onSurface.copy(alpha = 0.38f)

    @Test
    fun disabledSettingsRowKeepsItsValueInBothLayoutsAndIgnoresTaps() {
        val stacked = mutableStateOf(false)
        var clicks = 0
        renderThemed(surfaceColor = rowSurface) {
            SettingsRow(
                "Image model",
                leading = null,
                modifier = Modifier.testTag("row"),
                value = "Confirmed model",
                onClick = { clicks++ },
                enabled = false,
                supportingText = "Image generation is off",
                valueBelowTitle = stacked.value,
            )
        }
        val row = tag("row").assertIsNotEnabled()
        row.performTouchInput { click() }
        assertEquals(0, clicks)
        for (valueBelowTitle in listOf(false, true)) {
            compose.runOnIdle { stacked.value = valueBelowTitle }
            text("Confirmed model", unmerged = true).assertIsDisplayed()
            text("Image generation is off", unmerged = true).assertIsDisplayed()
        }
    }

    @Test
    fun disabledSwitchShowsTheConfirmedChoiceAndCannotToggleWhileLoading() {
        val checked = mutableStateOf<Boolean?>(true)
        renderThemed(surfaceColor = rowSurface) {
            SettingsSwitchRow(
                "Image generation",
                leading = null,
                checked = checked.value,
                onCheckedChange = null,
                supportingText = "Tool availability",
            )
        }
        val row = text("Image generation")
        row.assertIsNotEnabled().assertIsOn()
        compose.runOnIdle { checked.value = null }
        row.assertIsNotEnabled().assertHasNoClickAction()
    }

    @Test
    fun settingsSectionMergesIntoOneHeading() {
        renderThemed(surfaceColor = rowSurface) {
            SettingsSection(
                "ChatGPT",
                leading = {
                    Icon(painterResource(UiR.drawable.okou_ic_add), contentDescription = null)
                },
            ) {
                Text("Account row")
            }
        }
        compose
            .onNode(isHeading() and hasText("ChatGPT"))
            .assertIsDisplayed()
            .assertTextEquals("ChatGPT")
        compose.onAllNodes(isHeading()).assertCountEquals(1)
    }

    private fun assertTextColor(expected: Color, vararg texts: String) {
        for (value in texts) {
            val layouts = mutableListOf<TextLayoutResult>()
            text(value, unmerged = true).performSemanticsAction(
                SemanticsActions.GetTextLayoutResult,
            ) {
                assertTrue(it(layouts))
            }
            assertEquals(value, expected, layouts.single().layoutInput.style.color)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun okouActionButtonInACardRowTakesCardMetricsAndKeepsPendingFocus() {
        val pending = mutableStateOf(false)
        var clicks = 0
        renderThemed(keyboard = true) {
            CompositionLocalProvider(LocalChatCardActions provides true) {
                FocusHost("card_action_host", padding = 8.dp) {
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
        val host = tag("card_action_host")
        val button = tag("card_action_btn")
        val message = "A card action is iOS ChatCardButtonStyle's 44dp control"
        assertEquals(message, 44f, button.bounds().height.value, 0.5f)
        assertDrawsFocusOutline(
            "card_action_btn",
            "card_action_host",
            OkouLightColors.onPrimaryAction,
        )
        button.performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle {
            assertEquals(1, clicks)
            pending.value = true
        }
        assertPendingFocusAndNoRipples(host, button) { clicks }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun disabledCheckRowKeepsTheCheckmarkUntilSelectionChanges() {
        val selected = mutableStateOf(false)
        val enabled = mutableStateOf(true)
        var clicks = 0
        renderThemed(surfaceColor = rowSurface) {
            OkouCheckRow(
                "Model option",
                selected = selected.value,
                onClick = { clicks++ },
                modifier = Modifier.testTag("radio"),
                detail = "Restricted for this plan",
                enabled = enabled.value,
            )
        }
        val row = tag("radio").assertIsEnabled().assertIsNotSelected()
        // The trailing check is the only visible selection cue, even for a restricted model.
        fun hasCheckmark(): Boolean {
            val pixels = row.captureToImage().toPixelMap()
            val start = pixels.width - with(compose.density) { 40.dp.roundToPx() }
            val ground = pixels[start, pixels.height / 2]
            return (start until pixels.width).any { x ->
                (pixels.height / 4 until pixels.height * 3 / 4).any { y ->
                    !isRgbClose(pixels[x, y], ground, 0.04f)
                }
            }
        }
        assertTextColor(defaultColors.onSurface, "Model option")
        compose.runOnIdle { selected.value = true }
        row.assertIsEnabled().assertIsSelected()
        assertTrue("Selected option should show a check", hasCheckmark())
        compose.runOnIdle { enabled.value = false }
        row.assertIsNotEnabled().assertIsSelected()
        assertTrue("Restricted option lost its check", hasCheckmark())
        row.performTouchInput { click() }
        assertEquals(0, clicks)
        assertTextColor(disabledContent, "Model option", "Restricted for this plan")
        compose.runOnIdle { selected.value = false }
        row.assertIsNotEnabled().assertIsNotSelected()
        assertFalse("Previous selection still shows a check", hasCheckmark())
    }

    @Test
    fun choiceKeepsItsTextColorWhenSelectedAndDimsCustomContentWhenDisabled() {
        val enabled = mutableStateOf(true)
        renderThemed(surfaceColor = rowSurface) {
            Column {
                SettingsChoiceRow(
                    "Current setting",
                    selected = true,
                    enabled = enabled.value,
                    onClick = {},
                    modifier = Modifier.testTag("check"),
                    trailing = { Text("Details", color = it) },
                )
                SettingsChoiceRow(
                    "Custom indicator",
                    selected = true,
                    enabled = enabled.value,
                    onClick = {},
                    selectionIndicator = { Text("M", color = it) },
                )
            }
        }
        val texts = arrayOf("Current setting", "Details", "Custom indicator", "M")
        val row = tag("check").assertIsSelected().assertIsEnabled()
        assertTextColor(defaultColors.onSurface, *texts)
        compose.runOnIdle { enabled.value = false }
        row.assertIsSelected().assertIsNotEnabled()
        assertTextColor(disabledContent, *texts)
    }
}
