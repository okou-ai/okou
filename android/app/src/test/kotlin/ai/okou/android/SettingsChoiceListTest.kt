package ai.okou.android

import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.connectors.ConnectorCloseAction
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.feature.connectors.R as ConnectorsR
import ai.okou.android.instructions.PersonalInstructionsSettings
import ai.okou.android.preferences.LocalTimezoneOptionStore
import ai.okou.android.preferences.TimezoneOptionStore
import ai.okou.android.preferences.TimezonePicker
import ai.okou.android.settings.*
import android.graphics.Insets
import android.view.View
import android.view.WindowInsets as PlatformInsets
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.unit.*
import androidx.lifecycle.lifecycleScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w360dp-h480dp")
internal class SettingsChoiceListTest : ActivityComposeFixture() {
    private val restoration = StateRestorationTester(compose)
    private val windowWidth = mutableIntStateOf(360)
    private val windowHeight = mutableIntStateOf(480)

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun customRowsKeepBaselineHeightAndUseListItemPaddingWhenTextWraps() {
        val fontScale = mutableFloatStateOf(1f)
        val choice = "Follow the system appearance"
        val setting = "Notifications"
        val supporting = "Follow device notification rules"
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale.floatValue)) {
                OkouTheme(false) {
                    Column {
                        SettingsChoiceRow(
                            choice,
                            selected = true,
                            enabled = true,
                            onClick = {},
                            modifier = Modifier.testTag("choice"),
                        )
                        SettingsRow(
                            setting,
                            leading = null,
                            modifier = Modifier.testTag("setting"),
                            supportingText = supporting,
                        )
                    }
                }
            }
        }
        val choiceRow = tag("choice")
        val settingsRow = tag("setting")
        val baselineChoice = choiceRow.bounds()
        val baselineSettings = settingsRow.bounds()
        assertEquals(56.dp, baselineChoice.bottom - baselineChoice.top)
        assertEquals(72.dp, baselineSettings.bottom - baselineSettings.top)
        compose.runOnIdle { fontScale.floatValue = 2f }
        val choiceBounds = choiceRow.bounds()
        val settingsBounds = settingsRow.bounds()
        val choiceLabel = unmergedText(choice).bounds()
        val title = unmergedText(setting).bounds()
        val description = unmergedText(supporting).bounds()
        assertTrue(choiceBounds.bottom - choiceBounds.top > 56.dp)
        assertTrue(settingsBounds.bottom - settingsBounds.top > 72.dp)
        assertEquals(16.dp, choiceLabel.left - choiceBounds.left)
        assertEquals(15.dp, choiceLabel.top - choiceBounds.top)
        assertEquals(15.dp, choiceBounds.bottom - choiceLabel.bottom)
        assertEquals(16.dp, title.left - settingsBounds.left)
        assertEquals(15.dp, title.top - settingsBounds.top)
        assertEquals(15.dp, settingsBounds.bottom - description.bottom)
    }

    @Test
    fun opensAtTheSelectionAndOnlySavesWhenTheFocusedChoiceIsActivated() =
        withTouchMode(false) {
            val selected = mutableIntStateOf(17)
            val submissions = mutableListOf<Int>()
            show(selected) { submissions.add(it) }
            open()
            text("Choose entry").assertIsDisplayed()
            option(17).assertIsDisplayed().assertIsSelected().assertIsFocused()
            option(0).assertDoesNotExist()
            compose.runOnIdle { selected.intValue = 2 }
            option(17)
                .assertIsDisplayed()
                .assertIsNotSelected()
                .assertIsFocused()
                .press(Key.DirectionDown)
            option(18).assertIsFocused().assertIsNotSelected()
            text("Choose entry").assertIsDisplayed()
            compose.runOnIdle { assertEquals(emptyList<Int>(), submissions) }
            restoration.emulateSavedInstanceStateRestore()
            text("Choose entry").assertIsDisplayed()
            option(18).assertDisplayedAndFocused()
            option(2).assertDoesNotExist()
            compose.runOnIdle { assertEquals(emptyList<Int>(), submissions) }
            option(18).press(Key.Enter)
            text("Choose entry").assertDoesNotExist()
            text("Settings entry").assertIsFocused()
            compose.runOnIdle { assertEquals(listOf(18), submissions) }
        }

    @Test
    fun focusesTheFirstAvailableChoiceWhenTheSavedValueIsMissing() =
        withTouchMode(false) {
            val submissions = mutableListOf<Int>()
            show(mutableIntStateOf(-1)) { submissions.add(it) }
            open()
            option(0).assertIsDisplayed().assertIsNotSelected().assertIsFocused()
            compose.runOnIdle { assertEquals(emptyList<Int>(), submissions) }
        }

    @Test
    fun retainsKeyboardFocusAcrossAdaptiveModalChanges() =
        withTouchMode(false) {
            val submissions = mutableListOf<Int>()
            show(mutableIntStateOf(17)) { submissions.add(it) }
            open()
            tag("compact-panel-top-app-bar").assertDoesNotExist()
            option(17).assertIsFocused().press(Key.DirectionDown)
            option(18).assertIsFocused()
            compose.runOnIdle { windowWidth.intValue = 900 }
            option(18).assertDisplayedAndFocused().assertIsNotSelected().press(Key.DirectionDown)
            option(19).assertIsFocused()
            compose.runOnIdle { windowHeight.intValue = 479 }
            val bar = tag("compact-panel-top-app-bar").assertIsDisplayed()
            val divider =
                tag("compact-panel-divider").assertIsDisplayed().assertHeightIsEqualTo(1.dp)
            val barBounds = bar.bounds()
            val dividerBounds = divider.bounds()
            assertEquals(barBounds.left, dividerBounds.left)
            assertEquals(barBounds.right, dividerBounds.right)
            option(19).assertDisplayedAndFocused().assertIsNotSelected()
            compose.runOnIdle {
                windowWidth.intValue = 360
                windowHeight.intValue = 480
            }
            option(19).assertDisplayedAndFocused().assertIsNotSelected()
            bar.assertDoesNotExist()
            option(19).press(Key.Enter)
            text("Settings entry").assertIsFocused()
            compose.runOnIdle { assertEquals(listOf(19), submissions) }
        }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h320dp")
    fun shortTimeZonePanelRevealsTheSavedZoneAndRestoresFocusOnBack() =
        withTouchMode(false) {
            windowWidth.intValue = 320
            windowHeight.intValue = 320
            val zone = "Asia/Shanghai"
            val selections = mutableListOf<String>()
            setAdaptiveContent {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                    TimezonePicker(zone, { selections.add(it) })
                }
            }
            val trigger = node(hasText("Time zone") and hasText("Shanghai (UTC+8)"))
            trigger.focus(assertSuccess = false).press(Key.Enter)
            val bar = tag("compact-panel-top-app-bar").assertIsDisplayed()
            val saved = awaitMainMatch(hasText("Shanghai (UTC+8)") and isSelectable())
            saved.assertIsDisplayed().assertIsSelected().assertIsFocused()
            val divider = tag("compact-panel-divider").bounds()
            assertEquals(8.dp, saved.bounds().top - divider.bottom)
            val barBounds = bar.bounds()
            val list = node(hasScrollToIndexAction())
            val scroll =
                list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            val initial = scroll.value()
            list.performScrollToIndex(0)
            compose.waitUntil(5_000) { scroll.value() < initial }
            assertEquals(barBounds, bar.bounds())
            clickBack()
            bar.assertDoesNotExist()
            trigger.assertIsFocused()
            compose.runOnIdle { assertTrue(selections.isEmpty()) }
        }

    @Test
    fun timezonePickerDismissWhilePendingRestoresFocusAndReopenReusesCache() =
        withTouchMode(false) {
            val dispatches = AtomicInteger(0)
            val completions = AtomicInteger(0)
            val gateLock = Any()
            var gate = CountDownLatch(1)
            val executor = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "settings-timezone-picker-test").apply { isDaemon = true }
            }
            val dispatcher =
                object : CoroutineDispatcher() {
                    override fun dispatch(context: CoroutineContext, block: Runnable) {
                        dispatches.incrementAndGet()
                        val activeGate = synchronized(gateLock) { gate }
                        executor.execute {
                            try {
                                activeGate.await(10, TimeUnit.SECONDS)
                                block.run()
                            } finally {
                                completions.incrementAndGet()
                            }
                        }
                    }
                }
            val store = TimezoneOptionStore(dispatcher)
            try {
                setAdaptiveContent {
                    CompositionLocalProvider(LocalTimezoneOptionStore provides store) {
                        TimezonePicker("Asia/Shanghai", {})
                    }
                }
                val trigger = node(hasText("Time zone") and hasText("Shanghai (UTC+8)"))
                trigger.focus(assertSuccess = false).press(Key.Enter)
                val heading =
                    node(
                        hasText("Time zone") and
                            SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading),
                    )
                heading.assertIsDisplayed()
                compose.waitUntil(5_000) { dispatches.get() == 1 }
                pressDialogBack()
                heading.assertDoesNotExist()
                trigger.assertIsFocused()

                synchronized(gateLock) { gate.countDown() }
                compose.waitUntil(5_000) { completions.get() >= 1 }

                // Reopen to load once, then hold the gate and verify a second reopen hits cache.
                trigger.press(Key.Enter)
                awaitMainMatch(hasText("Shanghai (UTC+8)") and isSelectable())
                    .assertIsSelected()
                    .assertIsFocused()
                assertEquals(2, dispatches.get())
                synchronized(gateLock) { gate = CountDownLatch(1) }
                pressDialogBack()
                trigger.assertIsFocused()

                trigger.press(Key.Enter)
                node(hasText("Shanghai (UTC+8)") and isSelectable())
                    .assertIsDisplayed()
                    .assertIsSelected()
                    .assertIsFocused()
                assertEquals(2, dispatches.get())
            } finally {
                synchronized(gateLock) { gate.countDown() }
                executor.shutdownNow()
                executor.awaitTermination(5, TimeUnit.SECONDS)
            }
        }

    @Test
    fun modelPickerRetainsTheFocusedOptionAcrossWindowShapes() =
        withTouchMode(false) {
            val first = model("first")
            val second = model("second")
            val choices = mutableStateOf(listOf(first, second))
            val selected = mutableStateOf(first.id)
            val submissions = mutableListOf<String?>()
            setAdaptiveContent {
                ModelPickerSheet(
                    title = "Model picker",
                    choices = choices.value,
                    selectedId = selected.value,
                    effort = null,
                    fast = false,
                    select = {
                        submissions.add(it)
                        if (it != null) selected.value = it
                    },
                    selectEffort = {},
                    selectFast = {},
                    dismiss = {},
                )
            }
            val firstRow = compose.onNode(hasText(first.label) and isSelectable())
            val secondRow = compose.onNode(hasText(second.label) and isSelectable())
            tag("chat-model-list").assertIsFocused().press(Key.Enter)
            firstRow.assertIsSelected().assertIsFocused()
            firstRow.press(Key.DirectionDown)
            secondRow.assertIsFocused().assertIsNotSelected()
            compose.runOnIdle { windowWidth.intValue = 900 }
            secondRow.assertDisplayedAndFocused().assertIsNotSelected()
            firstRow.assertIsSelected()
            compose.runOnIdle { windowHeight.intValue = 400 }
            secondRow.assertDisplayedAndFocused().assertIsNotSelected()
            compose.runOnIdle {
                choices.value = listOf(first, second.copy(canSelect = false))
                windowWidth.intValue = 360
                windowHeight.intValue = 480
            }
            secondRow.assertIsNotEnabled()
            firstRow.assertIsFocused().assertIsSelected()
            compose.runOnIdle { assertEquals(emptyList<String?>(), submissions) }
            firstRow.press(Key.DirectionUp)
            val auto = compose.onNode(hasText("Okou") and isSelectable()).assertIsFocused()
            auto.assertIsNotSelected().press(Key.Enter)
            compose.runOnIdle { assertEquals(listOf<String?>(null), submissions) }
        }

    @Test
    fun pickerRowDefersFallbackFocusUntilTargetArrivesInSameInputMode(): Unit =
        withTouchMode(false) {
            val visible = mutableStateOf(true)
            val fallbackReady = mutableStateOf(false)
            val awaitingFallback = mutableStateOf(true)
            val currentMode = mutableStateOf(InputMode.Keyboard)
            setAdaptiveContent(currentMode) {
                val fallback = remember { FocusRequester() }
                Column {
                    if (fallbackReady.value) {
                        SettingsRow(
                            "Related setting",
                            leading = {},
                            modifier = Modifier.focusRequester(fallback),
                            onClick = {},
                        )
                    }
                    SettingsPickerRow(
                        "Settings entry",
                        value = null,
                        leading = {},
                        visible = visible.value,
                        fallbackFocus = fallback.takeIf { fallbackReady.value },
                        awaitFallbackFocus = awaitingFallback.value,
                    ) {}
                }
            }
            text("Settings entry").focus().assertIsFocused()
            compose.runOnIdle { visible.value = false }
            assertMissing(text("Settings entry"), text("Related setting"))
            compose.runOnIdle {
                fallbackReady.value = true
                awaitingFallback.value = false
            }
            text("Related setting").assertIsFocused()
            compose.runOnIdle {
                fallbackReady.value = false
                awaitingFallback.value = true
                visible.value = true
            }
            text("Settings entry").focus().assertIsFocused()
            compose.runOnIdle { visible.value = false }
            compose.runOnIdle { currentMode.value = InputMode.Touch }
            compose.runOnIdle {
                currentMode.value = InputMode.Keyboard
                fallbackReady.value = true
                awaitingFallback.value = false
            }
            text("Related setting").assertIsDisplayed().assertIsNotFocused()
        }

    @Test
    fun disabledSettingsTriggerClosesWithoutReopeningWhenReenabled(): Unit =
        withTouchMode(false) {
            val enabled = mutableStateOf(true)
            show(value = "Option 0", enabled = { enabled.value }, options = listOf(0, 1))
            open()
            text("Choose entry").assertIsDisplayed()
            compose.runOnIdle { enabled.value = false }
            text("Choose entry").assertDoesNotExist()
            compose.runOnIdle { enabled.value = true }
            text("Choose entry").assertDoesNotExist()
            text("Settings entry").assertIsFocused()
        }

    @Test
    @Config(qualifiers = "en-rUS-w440dp-h800dp")
    fun artifactExportRejectionPreemptsSavedAndDoesNotRequeueIt() {
        val saved =
            mutableStateOf<Pair<String, ArtifactSaveResult>?>("preview" to ArtifactSaveResult.Saved)
        val failure = mutableStateOf<FeedbackReceipt<Int>?>(null)
        val snackbar = SnackbarHostState()
        compose.setOkouContent {
            ArtifactExportFeedback(
                snackbar,
                failure.value,
                dismissFailure = { failure.value = null },
                saveResult = saved.value,
                dismissSaveResult = { if (saved.value == it) saved.value = null },
            )
            ArtifactActionFeedback(snackbar)
        }
        val savedMessage = textOf(MediaR.string.artifact_saved)
        val failureMessage = textOf(MediaR.string.artifact_share_denied)
        savedMessage.assertIsDisplayed()
        compose.runOnIdle { failure.value = FeedbackReceipt(MediaR.string.artifact_share_denied) }
        assertDisplayedWithout(failureMessage, savedMessage)
        compose.runOnIdle { snackbar.currentSnackbarData?.dismiss() }
        assertMissing(failureMessage, savedMessage)
    }

    @Test
    @Config(qualifiers = "en-rUS-w440dp-h800dp")
    fun paneReadFeedbackQueuesNoticesGatedByInteractiveAndRetiresChildScopeWithoutDroppingParentRetain() {
        val announcements = PaneReadAnnouncements()
        val (older, newer) = readNoticePair()
        val notices = mutableStateOf(listOf(newer, older))
        val interactive = mutableStateOf(false)
        val childScope = mutableStateOf(0)
        compose.setOkouContent {
            CompositionLocalProvider(LocalDestinationInteractive provides interactive.value) {
                key(childScope.value) {
                    val snackbar =
                        rememberPaneReadFeedback(announcements, notices.value, retainOrders = null)
                    WorkspaceFeedbackHost(snackbar, Modifier, manageTimeout = false)
                }
            }
        }
        val first = textOf(older.message)
        val second = textOf(newer.message)
        assertMissing(first, second)
        compose.runOnIdle { interactive.value = true }
        assertDisplayedWithout(first, second)
        advance(5_300)
        second.assertIsDisplayed()
        // Exiting the child scope retires displayed and waiting notices while preserving
        // any unrelated orders the parent still retains.
        compose.runOnIdle {
            announcements.dismiss(99L)
            announcements.retain(listOf(1L, 2L, 99L))
            notices.value = listOf(older.copy(order = 10), newer.copy(order = 11))
        }
        first.assertIsDisplayed()
        compose.runOnIdle { childScope.value++ }
        assertMissing(first, second)
        compose.runOnIdle {
            assertTrue(announcements.contains(99L))
            assertTrue(announcements.contains(10L))
            assertTrue(announcements.contains(11L))
            assertFalse(announcements.contains(12L))
        }
        // A new round in the remounted scope still announces normally.
        compose.runOnIdle { notices.value = listOf(newer.copy(order = 12)) }
        second.assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w480dp-h180dp")
    fun shortModelPickerKeepsItsSelectionAndOffersKeyboardBackAtLargeTextSize() = largeText {
        val selected = mutableStateOf<String?>("model-12")
        val open = mutableStateOf(true)
        val choices =
            (1..12).map {
                DefaultModelChoice("model-$it", "Model $it", true, emptyList(), null, null)
            }
        withTouchMode(false) {
            compose.setSystemThemedContent {
                if (open.value) {
                    ModelPickerSheet(
                        title = "Model",
                        choices = choices,
                        selectedId = selected.value,
                        effort = null,
                        fast = false,
                        select = { selected.value = it },
                        selectEffort = {},
                        selectFast = {},
                        dismiss = { open.value = false },
                    )
                }
            }
            val back = desc("Back")
            back.assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp).assertIsDisplayed()
            tag("chat-model-list").performClick()
            assertDisplayed(
                node(hasText("Model 12") and isSelectable()).assertIsSelected(),
                text("Chat models"),
            )
            back.performClick()
            tag("chat-model-list").assertTextContains("Model 12")
            back.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
            tag("model-picker").assertDoesNotExist()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h440dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun compactModelSaveFeedbackLeavesShortChoicesAvailable() =
        showModelSaveFeedback { label, fail ->
            val row = tag("chat-model-list").assertIsDisplayed()
            val rowBounds = row.bounds()
            pickModel(label)
            val notice = text(fail(true)).assertIsDisplayed()
            row.assertTextContains("Okou")
            assertEquals(rowBounds, row.bounds())
            val noticeBounds = notice.bounds()
            val diagnostic = "Notice $noticeBounds covers the model row $rowBounds"
            assertTrue(diagnostic, noticeBounds.top >= rowBounds.bottom)
        }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun phoneModelSaveFeedbackKeepsSheetBoundsAndScrollsShortChoicesClear() =
        showModelSaveFeedback { label, fail ->
            val picker = tag("model-picker")
            val initialPickerBounds = picker.bounds()
            val row = tag("chat-model-list").assertIsDisplayed()
            pickModel(label)
            val notice = text(fail(true)).assertIsDisplayed()
            assertEquals(initialPickerBounds, picker.bounds())
            row.assertTextContains("Okou")
            val noticeBounds = notice.bounds()
            val rowBounds = row.displayedBounds()
            assertTrue(
                "Notice $noticeBounds covers $rowBounds",
                noticeBounds.bottom <= rowBounds.top || rowBounds.bottom <= noticeBounds.top,
            )
            pickModel(label)
        }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h180dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun ultraShortModelSaveFeedbackKeepsBackUncoveredAndScrollsChoicesAndNotice() = largeText {
        var dismissed = false
        showModelSaveFeedback(dismiss = { dismissed = true }) { label, fail ->
            val failure = fail(false)
            val back = desc("Back").assertIsDisplayed()
            val backBounds = back.bounds()
            tag("chat-model-list").performScrollTo()
            pickModel(label)
            val notice = text(failure)
            notice.scrollAndAssertDisplayed()
            val diagnostic = "Notice ${notice.bounds()} covers Back $backBounds"
            assertTrue(diagnostic, notice.bounds().top >= backBounds.bottom)
            back.performTouchInput { click() }
            compose.runOnIdle { assertTrue(dismissed) }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w480dp-h260dp")
    fun compactFullScreenPanelsExposeBackDismissal() {
        val step = mutableIntStateOf(0)
        var dismissedStep = -1
        val editor = ProjectCreationEditor(restoreFocus = false)
        compose.setSystemThemedContent {
            when (step.intValue) {
                0 -> PersonalInstructionsSettings(model = null, dismiss = { dismissedStep = 0 })
                1 ->
                    FirstInputDestinationSheet(
                        projects =
                            listOf(
                                ConfirmedProject(
                                    id = "p-1",
                                    name = "Roadmap",
                                    createdAt = "2026-01-01T00:00:00Z",
                                    updatedAt = "2026-01-01T00:00:00Z",
                                ),
                            ),
                        selected = DraftSendDestination(),
                        dismiss = { dismissedStep = 1 },
                        select = {},
                        nameProject = {},
                    )
                2 ->
                    ConversationQueueModal(
                        entries = emptyList(),
                        controls = null,
                        snackbar = null,
                        position = rememberLazyListState(),
                        onDismiss = { dismissedStep = 2 },
                    )
                3 ->
                    SettingsSheet(
                        title = "Google Calendar",
                        onDismiss = { dismissedStep = 3 },
                        pinActions = true,
                        fullScreenInShortWindow = true,
                    ) {}
            }
        }
        for (current in 0..3) {
            compose.runOnIdle {
                dismissedStep = -1
                step.intValue = current
            }
            tag("compact-panel-top-app-bar").assertIsDisplayed()
            val back = desc("Back")
            back.assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp).assertIsDisplayed()
            back.performClick()
            compose.runOnIdle { assertEquals(current, dismissedStep) }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w480dp-h260dp")
    fun compactFullScreenModalsApplySafeDrawingInsetsOnce() {
        val mode = mutableIntStateOf(0)
        lateinit var panelView: View
        compose.setOkouContent {
            if (mode.intValue == 0) {
                SettingsModal(onDismiss = {}, fullScreen = true) {
                    val view = LocalView.current
                    SideEffect { panelView = view }
                    CompactPanelTopAppBar("Queue (0)", back = {})
                }
            } else {
                SettingsSheet(
                    title = "Permissions",
                    onDismiss = {},
                    modifier = Modifier.testTag("compact-panel"),
                    actions = { ConnectorCloseAction({}) },
                    pinActions = true,
                    fullScreenInShortWindow = true,
                ) {
                    val view = LocalView.current
                    SideEffect { panelView = view }
                    Box(Modifier.fillMaxWidth().height(24.dp).testTag("compact-panel-body"))
                }
            }
        }
        val insets =
            with(compose.density) {
                val status = PlatformInsets.Type.statusBars()
                val navigation = PlatformInsets.Type.navigationBars()
                val cutout = PlatformInsets.Type.displayCutout()
                PlatformInsets.Builder()
                    .setInsets(status, Insets.of(0, 24.dp.roundToPx(), 0, 0))
                    .setInsets(navigation, Insets.of(0, 0, 0, 32.dp.roundToPx()))
                    .setInsets(cutout, Insets.of(36.dp.roundToPx(), 0, 0, 0))
                    .setVisible(status or navigation or cutout, true)
                    .build()
            }
        val bar = tag("compact-panel-top-app-bar")
        for (current in 0..1) {
            compose.runOnIdle { mode.intValue = current }
            compose.runOnIdle { panelView.dispatchApplyWindowInsets(insets) }
            val window = node(isDialog()).bounds()
            val barBounds = bar.bounds()
            assertEquals(window.top + 24.dp, barBounds.top)
            assertEquals(window.left + 36.dp, barBounds.left)
            assertEquals(window.right, barBounds.right)
            val divider = tag("compact-panel-divider").assertHeightIsEqualTo(1.dp).bounds()
            assertEquals(barBounds.bottom, divider.top)
            assertEquals(barBounds.left, divider.left)
            assertEquals(barBounds.right, divider.right)
            desc("Back").assertIsDisplayed()
            if (current == 1) {
                val bounds = tag("compact-panel").bounds()
                val body = tag("compact-panel-body").bounds()
                assertEquals(barBounds.left + 16.dp, body.left)
                assertEquals(barBounds.right - 16.dp, body.right)
                assertTrue(body.top >= divider.bottom)
                val close = text("Close").displayedBounds()
                assertEquals(window.bottom - 32.dp, bounds.bottom)
                assertEquals(12.dp, bounds.bottom - close.bottom)
            }
        }
    }

    private fun model(id: String) =
        DefaultModelChoice(id, "Model $id", canSelect = true, emptyList(), null, null)

    private fun show(
        selected: IntState = mutableIntStateOf(0),
        value: String? = null,
        enabled: () -> Boolean = { true },
        options: List<Int> = (0..23).toList(),
        onSelect: (Int) -> Unit = {},
    ) = setAdaptiveContent {
        SettingsPickerRow("Settings entry", value, leading = {}, enabled = enabled()) { dismiss ->
            SettingsChoiceSheet(
                "Choose entry",
                dismiss,
                options,
                selected.intValue,
                Int::toString,
            ) { option, position ->
                SettingsChoiceRow(
                    "Option $option",
                    option == selected.intValue,
                    enabled = true,
                    onClick = {
                        dismiss()
                        onSelect(option)
                    },
                    modifier = position,
                )
            }
        }
    }

    private fun setAdaptiveContent(
        mode: androidx.compose.runtime.State<InputMode> = mutableStateOf(InputMode.Keyboard),
        content: @Composable () -> Unit,
    ) {
        val keyboard = testInputModeManager({ mode.value })
        restoration.setContent {
            val window = LocalWindowInfo.current
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalInputModeManager provides keyboard,
                LocalWindowInfo provides
                    object : WindowInfo by window {
                        override val containerSize: IntSize
                            get() =
                                with(density) {
                                    IntSize(
                                        windowWidth.intValue.dp.roundToPx(),
                                        windowHeight.intValue.dp.roundToPx(),
                                    )
                                }
                    },
            ) {
                OkouTheme(dark = false, content = content)
            }
        }
    }

    private fun open() = text("Settings entry").focus(assertSuccess = false).press(Key.Enter)

    private fun option(index: Int) = node(hasText("Option $index") and isSelectable())

    /** Opens the model list and picks [label], which returns to the form that names it. */
    private fun pickModel(label: String) {
        tag("chat-model-list").performTouchInput { click() }
        val _ =
            compose.onNode(hasText(label) and isSelectable()).performScrollTo().performTouchInput {
                click()
            }
        val _ = tag("chat-model-list").assertTextContains(label)
    }

    private fun readNoticePair() =
        PaneReadNotice(1, ConnectorsR.string.connector_refresh_failed) to
            PaneReadNotice(2, UiR.string.connector_accounts_failed)

    private fun textOf(id: Int) = text(compose.activity.getString(id))

    private fun showModelSaveFeedback(
        dismiss: () -> Unit = {},
        body: (label: String, fail: (clearSelection: Boolean) -> String) -> Unit,
    ) {
        val choice = DefaultModelChoice("model", "Another model", true, emptyList(), null, null)
        val selected = mutableStateOf<String?>(null)
        val snackbar = SnackbarHostState()
        val failure = compose.activity.getString(ChatListR.string.chat_model_save_failed)
        compose.setOkouContent {
            ModelPickerSheet(
                title = "Model",
                choices = listOf(choice),
                selectedId = selected.value,
                effort = null,
                fast = false,
                select = { selected.value = it },
                selectEffort = {},
                selectFast = {},
                dismiss = dismiss,
                snackbar = snackbar,
            )
        }
        body(choice.label) { clearSelection ->
            compose.runOnIdle {
                if (clearSelection) selected.value = null
                compose.activity.lifecycleScope.launch { snackbar.showFeedbackFailure(failure) }
            }
            failure
        }
    }

    private fun largeText(block: () -> Unit) =
        withTestFontScale(2f, recreate = { compose.activityRule.scenario.recreate() }) {
            assertEquals(2f, compose.activity.resources.configuration.fontScale, 0f)
            block()
        }
}
