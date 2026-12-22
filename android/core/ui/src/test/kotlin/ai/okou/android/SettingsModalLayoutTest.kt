package ai.okou.android

import ai.okou.android.core.ui.R
import android.app.Dialog
import android.graphics.Insets
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager.LayoutParams.MATCH_PARENT
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w1180dp-h820dp")
class SettingsModalLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun tag(name: String) = compose.onNodeWithTag(name)

    private fun text(label: String) = compose.onNodeWithText(label)

    private fun backButton() = compose.onNodeWithContentDescription("Back")

    private fun SemanticsNodeInteraction.bounds(): DpRect = getUnclippedBoundsInRoot()

    private fun textBounds(label: String): DpRect = text(label).assertIsDisplayed().bounds()

    private fun drawFrames(count: Int) {
        repeat(count) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
    }

    private fun advanceAndSettle(ms: Long) {
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }

    private fun verticalScrollOffset(): Float =
        compose
            .onNode(hasScrollAction())
            .fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]
            .value()

    private fun tapOutside(window: Window) = compose.runOnIdle {
        val decor = window.decorView
        val downTime = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(downTime, downTime, action, 1f, decor.height / 2f, 0)
            try {
                decor.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }
    }

    private fun dispatchEscape(dialog: Dialog = ShadowDialog.getLatestDialog()) =
        compose.runOnIdle {
            dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE))
            dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE))
        }

    private fun dispatchSystemBack(dialog: Dialog = ShadowDialog.getLatestDialog()) =
        compose.runOnIdle {
            (dialog as ComponentDialog).onBackPressedDispatcher.onBackPressed()
        }

    private fun setThemedContent(content: @Composable () -> Unit) {
        compose.setContent { OkouTheme(false, content = content) }
    }

    private fun showFailureAndWait(
        scope: CoroutineScope,
        snackbar: SnackbarHostState,
        message: String,
    ) {
        compose.runOnIdle { scope.launch { snackbar.showFeedbackFailure(message) } }
        compose.waitUntil(5_000) { snackbar.currentSnackbarData != null }
    }

    @Composable
    private fun TwoPageSheet(
        detail: MutableState<Boolean>,
        rootTitle: String,
        detailTitle: String,
        modifier: Modifier = Modifier,
        rootDepth: Int = 0,
        pinActions: Boolean = false,
        rootActions: (@Composable () -> Unit)? = null,
        retainedRootScroll: ScrollState? = null,
        rootFeedback: SettingsSheetFeedback? = null,
        content: @Composable ColumnScope.(Boolean) -> Unit,
    ) {
        val showing = detail.value
        SettingsSheet(
            page = showing,
            pageDepth = { if (it) rootDepth + 1 else rootDepth },
            title = if (showing) detailTitle else rootTitle,
            onDismiss = {},
            modifier = modifier,
            actions = if (showing) null else rootActions,
            pinActions = pinActions,
            pageRetainedScroll = { entry -> retainedRootScroll?.takeUnless { entry } },
            onBack = if (showing) ({ detail.value = false }) else null,
            feedback = if (showing) null else rootFeedback,
            content = content,
        )
    }

    @Composable
    private fun CaptureDialogWindow(onWindow: (Window) -> Unit) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect { window?.let(onWindow) }
    }

    private inner class PageLifecycleTracker {
        val mounted = mutableSetOf<Boolean>()
        val interactive = mutableSetOf<Boolean>()

        @Composable
        fun Track(page: Boolean) {
            val isInteractive = LocalDestinationInteractive.current
            DisposableEffect(page) {
                mounted += page
                onDispose { mounted -= page }
            }
            DisposableEffect(page, isInteractive) {
                if (isInteractive) interactive += page
                onDispose { if (isInteractive) interactive -= page }
            }
        }

        fun assertState(
            expectedInteractive: Set<Boolean>,
            expectedMounted: Set<Boolean>,
            extra: () -> Unit = {},
        ) = compose.runOnIdle {
            assertEquals(expectedInteractive, interactive)
            assertEquals(expectedMounted, mounted)
            extra()
        }
    }

    private class ModalState {
        val open = mutableStateOf(true)
        val subpage = mutableStateOf(true)
        var backCalls = 0
        var dismissCalls = 0
        val onDismiss: () -> Unit = {
            dismissCalls++
            open.value = false
        }

        fun onBack(): (() -> Unit)? =
            if (subpage.value)
                ({
                    backCalls++
                    subpage.value = false
                })
            else null

        fun assertCounts(back: Int, dismiss: Int) {
            assertEquals(back, backCalls)
            assertEquals(dismiss, dismissCalls)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h400dp")
    fun shortPanelUpdatesItsOwnSystemBarsWithTheResolvedTheme() {
        val dark = mutableStateOf(false)
        lateinit var modalWindow: Window
        compose.setContent {
            OkouTheme(dark.value) {
                SettingsSheet(title = "Settings", onDismiss = {}) {
                    CaptureDialogWindow { modalWindow = it }
                    Text("Panel content")
                }
            }
        }
        fun assertLightBars(light: Boolean) = compose.runOnIdle {
            val bars = WindowCompat.getInsetsController(modalWindow, modalWindow.decorView)
            assertEquals(light, bars.isAppearanceLightStatusBars)
            assertEquals(light, bars.isAppearanceLightNavigationBars)
        }
        assertLightBars(true)
        compose.runOnIdle { dark.value = true }
        assertLightBars(false)
    }

    @Test
    fun centeredModalKeepsItsWindowHeightWhileAnimatedContentGrows() {
        val open = mutableStateOf(true)
        val loaded = mutableStateOf(false)
        lateinit var window: Window
        setThemedContent {
            if (open.value) {
                SettingsModal(onDismiss = { open.value = false }) { centered ->
                    check(centered)
                    CaptureDialogWindow { window = it }
                    Column(
                        Modifier.fillMaxWidth()
                            .animateContentSize(alignment = Alignment.Center)
                            .testTag("settings-modal-panel"),
                    ) {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            if (loaded.value) {
                                repeat(30) { Text("Item ${it + 1}", Modifier.height(48.dp)) }
                            } else {
                                Text("Loading", Modifier.height(120.dp))
                            }
                        }
                    }
                }
            }
        }

        val panel = tag("settings-modal-panel")
        val loadingHeight = panel.bounds().height
        assertEquals(120.dp, loadingHeight)
        val windowHeight = compose.runOnIdle {
            assertEquals(MATCH_PARENT, window.attributes.height)
            window.decorView.height.also { assertTrue(it > 0) }
        }
        compose.withManualClock {
            compose.runOnIdle { loaded.value = true }
            repeat(6) {
                compose.mainClock.advanceTimeByFrame()
                compose.runOnIdle {
                    assertEquals(MATCH_PARENT, window.attributes.height)
                    assertEquals(windowHeight, window.decorView.height)
                }
            }
        }
        assertTrue(panel.bounds().height > loadingHeight)
        text("Item 30").performScrollTo().assertIsDisplayed()
        tapOutside(window)
        panel.assertDoesNotExist()
    }

    @Test
    fun sheetReplacesPeerContentInPlaceAndMirrorsCompactDrillDownInRtl() {
        val step = mutableStateOf("Preview")
        val scale = mutableFloatStateOf(1f)
        val limitedHeight = mutableStateOf(false)
        setThemedContent {
            val page = step.value
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Rtl,
                LocalPlatformAnimationScale provides scale,
            ) {
                SettingsSheet(
                    page = page,
                    pageDepth = { if (it == "Access") 1 else 0 },
                    title = "$page heading",
                    onDismiss = {},
                    modifier =
                        Modifier.testTag("share-sheet")
                            .heightIn(max = if (limitedHeight.value) 130.dp else Dp.Unspecified),
                    actions = { Text("Done", Modifier.height(48.dp)) },
                    pinActions = true,
                    animateSize = true,
                ) { entryPage ->
                    Text(
                        entryPage,
                        Modifier.fillMaxWidth()
                            .height(if (entryPage == "Preview") 96.dp else 216.dp),
                    )
                }
            }
        }

        val sheet = tag("share-sheet")
        val preview = text("Preview")
        val link = text("Link")
        val access = text("Access")
        val linkHeading = text("Link heading")
        val accessHeading = text("Access heading")
        fun headingEnd() = sheet.bounds().right - 16.dp
        val previewLeft = preview.bounds().left
        val previewHeight = sheet.bounds().height

        compose.withManualClock {
            fun show(page: String) {
                compose.runOnIdle { step.value = page }
                drawFrames(3)
            }

            show("Link")
            preview.assertDoesNotExist()
            assertEquals(previewLeft, link.bounds().left)
            assertEquals(headingEnd(), linkHeading.bounds().right)
            drawFrames(3)
            val growingHeight = sheet.bounds().height
            compose.mainClock.advanceTimeBy(250)
            val linkBounds = link.bounds()
            val settledHeight = sheet.bounds().height
            assertTrue(
                "Expected a height between $previewHeight and $settledHeight, saw $growingHeight",
                growingHeight > previewHeight && growingHeight < settledHeight,
            )

            show("Access")
            link.assertDoesNotExist()
            linkHeading.assertDoesNotExist()
            val pushOffset = linkBounds.left - access.bounds().left
            assertTrue(pushOffset > 0.dp && pushOffset <= 20.dp)
            assertEquals(headingEnd() - pushOffset, accessHeading.bounds().right)
            compose.mainClock.advanceTimeBy(200)
            assertEquals(linkBounds, access.bounds())

            show("Link")
            access.assertDoesNotExist()
            val popOffset = link.bounds().left - linkBounds.left
            assertTrue(popOffset > 0.dp && popOffset <= 20.dp)
            compose.mainClock.advanceTimeBy(200)
            assertEquals(linkBounds, link.bounds())

            compose.runOnIdle { scale.floatValue = 0f }
            show("Preview")
            link.assertDoesNotExist()
            assertEquals(previewLeft, preview.bounds().left)
            assertEquals(previewHeight, sheet.bounds().height)

            show("Access")
            preview.assertDoesNotExist()
            assertEquals(linkBounds, access.bounds())
            assertEquals(settledHeight, sheet.bounds().height)

            compose.runOnIdle {
                scale.floatValue = 1f
                limitedHeight.value = true
            }
            drawFrames(3)
            compose
                .onNode(hasScrollAction() and hasAnyDescendant(hasText("Access heading")))
                .assertExists()
            show("Link")
            assertEquals(headingEnd(), linkHeading.bounds().right)
            assertEquals(linkBounds.left, link.bounds().left)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h820dp")
    fun sheetSubpageMotionKeepsOutgoingDrawingAndUsesActiveHeightAndBack() {
        val detail = mutableStateOf(false)
        val scale = mutableFloatStateOf(1f)
        val lifecycle = PageLifecycleTracker()
        setThemedContent {
            CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                TwoPageSheet(
                    detail,
                    "Options",
                    "Details",
                    modifier = Modifier.testTag("options"),
                ) { entryDetail ->
                    lifecycle.Track(entryDetail)
                    if (entryDetail) {
                        Text("Detail body", Modifier.height(72.dp))
                    } else {
                        TextButton(
                            onClick = { detail.value = true },
                            modifier = Modifier.height(216.dp).testTag("options-body"),
                        ) {
                            Text("Open details")
                        }
                    }
                }
            }
        }

        val sheet = tag("options")
        val open = text("Open details")
        val back = backButton()
        val options = text("Options")
        val details = text("Details")
        val optionsBounds = sheet.bounds()
        val titleBounds = options.bounds()
        val detailTitleStart = titleBounds.left + 48.dp
        val bodyGap = tag("options-body").bounds().top - titleBounds.top
        assertEquals(optionsBounds.left + 16.dp, titleBounds.left)
        val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }

        compose.withManualClock {
            open.performClick()
            drawFrames(3)
            lifecycle.assertState(setOf(true), setOf(false, true)) {
                assertSame(dialog, ShadowDialog.getLatestDialog())
            }
            open.assertDoesNotExist()
            options.assertDoesNotExist()
            back.assertExists()
            val detailBounds = sheet.bounds()
            val pushingTitle = details.bounds()
            assertTrue(
                pushingTitle.left > detailTitleStart &&
                    pushingTitle.left <= detailTitleStart + 20.dp,
            )
            assertTrue(detailBounds.height < optionsBounds.height)
            assertEquals(bodyGap, text("Detail body").bounds().top - pushingTitle.top)

            back.performClick()
            drawFrames(1)
            open.assertExists()
            back.assertDoesNotExist()
            text("Detail body").assertDoesNotExist()
            details.assertDoesNotExist()
            compose.mainClock.advanceTimeBy(256)
            lifecycle.assertState(setOf(false), setOf(false))
            assertEquals(optionsBounds, sheet.bounds())

            compose.runOnIdle { scale.floatValue = 0f }
            open.performClick()
            drawFrames(3)
            lifecycle.assertState(setOf(true), setOf(true))
            assertEquals(detailBounds, sheet.bounds())
            assertEquals(detailTitleStart, details.bounds().left)
            back.assertExists()
        }
    }

    @Test
    fun pagedSheetKeepsBackPositionAndKeyboardFocusWhileTitleMoves() = compose.withKeyboardInput {
        val detail = mutableStateOf(false)
        val backFocus = FocusRequester()
        setThemedContent {
            val showing = detail.value
            SettingsSheet(
                page = showing,
                pageDepth = { if (it) 2 else 1 },
                title = if (showing) "Accounts" else "Connectors",
                onDismiss = {},
                showBack = true,
                onBack = if (showing) ({ detail.value = false }) else null,
                backFocus = backFocus,
            ) {
                TextButton(onClick = { detail.value = true }) { Text("Open accounts") }
            }
        }
        val back = backButton()
        val overviewTitle = text("Connectors")
        val detailTitle = text("Accounts")
        val backBounds = back.bounds()
        val titleStart = overviewTitle.bounds().left
        compose.runOnIdle { backFocus.requestFocus() }
        back.assertIsFocused()

        compose.withManualClock {
            text("Open accounts").performClick()
            repeat(5) { compose.mainClock.advanceTimeByFrame() }
            overviewTitle.assertDoesNotExist()
            back.assertIsFocused()
            assertEquals(backBounds, back.bounds())
            val enteringStart = detailTitle.bounds().left
            assertTrue(enteringStart > titleStart && enteringStart <= titleStart + 20.dp)

            compose.mainClock.advanceTimeBy(200)
            back.assertIsFocused()
            assertEquals(backBounds, back.bounds())
            assertEquals(titleStart, detailTitle.bounds().left)
        }
    }

    @Test
    fun sheetSubpagePreservesOverviewScrollWhenFooterAndFeedbackLeave() {
        val detail = mutableStateOf(false)
        val overviewScroll = ScrollState(0)
        val snackbar = SnackbarHostState()
        val message = "Could not change the model."
        val replacement = "Could not save the setting."
        lateinit var scope: CoroutineScope
        setThemedContent {
            scope = rememberCoroutineScope()
            LaunchedEffect(snackbar) {
                snackbar.showSnackbar(message, duration = SnackbarDuration.Indefinite)
            }
            TwoPageSheet(
                detail,
                rootTitle = "Connectors",
                detailTitle = "Accounts",
                rootDepth = 1,
                pinActions = true,
                rootActions = { Text("Manage", Modifier.height(56.dp)) },
                retainedRootScroll = overviewScroll,
                rootFeedback = SettingsSheetFeedback(snackbar, manageTimeout = false),
            ) { entryDetail ->
                if (entryDetail) Text("Account", Modifier.height(72.dp))
                else
                    Box(Modifier.height(1_200.dp)) {
                        TextButton(
                            onClick = { detail.value = true },
                            modifier = Modifier.align(Alignment.BottomStart),
                        ) {
                            Text("Open accounts")
                        }
                    }
            }
        }

        val open = text("Open accounts")
        text(message).assertIsDisplayed()
        open.performScrollTo().assertIsDisplayed()
        val previousOffset = compose.runOnIdle { overviewScroll.value }
        assertTrue(previousOffset > 0)

        fun assertRoundTrip(activeNotice: String) {
            val notice = text(activeNotice).assertIsDisplayed()
            open.performClick()
            text("Account").assertIsDisplayed()
            notice.assertDoesNotExist()
            compose.runOnIdle { assertEquals(previousOffset, overviewScroll.value) }
            backButton().performClick()
            notice.assertIsDisplayed()
            open.assertIsDisplayed()
            compose.runOnIdle { assertEquals(previousOffset, overviewScroll.value) }
        }

        assertRoundTrip(message)
        compose.runOnIdle {
            snackbar.currentSnackbarData?.dismiss()
            scope.launch {
                snackbar.showSnackbar(replacement, duration = SnackbarDuration.Indefinite)
            }
        }
        assertRoundTrip(replacement)
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h320dp")
    fun interruptedSubpageReturnKeepsScrollAndChoiceFocusInShortWindow() =
        compose.withKeyboardInput {
            val showingModel = mutableStateOf(false)
            val optionsScroll = ScrollState(0)
            val choices = (1..20).map { "Model $it" }
            val lifecycle = PageLifecycleTracker()
            setThemedContent {
                TwoPageSheet(
                    showingModel,
                    rootTitle = "Options",
                    detailTitle = "Model",
                    retainedRootScroll = optionsScroll,
                ) { entryModel ->
                    lifecycle.Track(entryModel)
                    if (entryModel) {
                        val focusedKey = remember { mutableStateOf<String?>(null) }
                        SettingsChoiceFocus(focusedKey, choices[16], { it in choices }) { position
                            ->
                            Column(Modifier.fillMaxWidth()) {
                                choices.forEach { choice ->
                                    SettingsRadioRow(
                                        choice,
                                        selected = choice == choices[16],
                                        enabled = true,
                                        supportingText = null,
                                        modifier = position(choice),
                                        onClick = {},
                                    )
                                }
                            }
                        }
                    } else {
                        TextButton({ showingModel.value = true }, Modifier.height(56.dp)) {
                            Text("Open model")
                        }
                    }
                }
            }

            text("Open model").performClick()
            val focusedChoice = text(choices[16])
            text(choices.last()).performScrollTo().assertIsDisplayed()
            focusedChoice.assertIsDisplayed().assertIsFocused()
            assertTrue(verticalScrollOffset() > 0f)

            compose.withManualClock {
                backButton().performClick()
                drawFrames(2)
                lifecycle.assertState(setOf(false), setOf(false, true))
                text("Open model").performClick()
                drawFrames(1)
                advanceAndSettle(256)
                lifecycle.assertState(setOf(true), setOf(true))
                assertTrue(verticalScrollOffset() > 0f)
                focusedChoice.assertIsDisplayed().assertIsFocused()
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h160dp")
    fun shortWindowScrolledActionsKeepOverviewScrollDuringSubpageMotion() {
        val detail = mutableStateOf(false)
        val overviewScroll = ScrollState(0)
        val lifecycle = PageLifecycleTracker()
        setThemedContent {
            TwoPageSheet(
                detail,
                rootTitle = "Connectors",
                detailTitle = "Accounts",
                rootDepth = 1,
                pinActions = true,
                rootActions = { Text("Manage", Modifier.height(48.dp)) },
                retainedRootScroll = overviewScroll,
            ) { entryDetail ->
                lifecycle.Track(entryDetail)
                if (entryDetail) {
                    Text("Account", Modifier.height(48.dp))
                } else {
                    Column(Modifier.fillMaxWidth()) {
                        Box(Modifier.height(240.dp))
                        TextButton({ detail.value = true }) { Text("Open accounts") }
                    }
                }
            }
        }

        val open = text("Open accounts")
        val manage = text("Manage")
        manage.performScrollTo().assertIsDisplayed()
        open.performScrollTo().assertIsDisplayed()
        val previousOffset = compose.runOnIdle { overviewScroll.value }
        assertTrue(previousOffset > 0)
        fun assertScroll(interactive: Set<Boolean>, mounted: Set<Boolean>) =
            lifecycle.assertState(interactive, mounted) {
                assertEquals(previousOffset, overviewScroll.value)
            }

        compose.withManualClock {
            open.performClick()
            drawFrames(3)
            assertScroll(setOf(true), setOf(false, true))
            manage.assertDoesNotExist()
            text("Account").assertExists()

            advanceAndSettle(200)
            lifecycle.assertState(setOf(true), setOf(true))
            text("Account").assertIsDisplayed()
            backButton().performClick()
            drawFrames(3)
            assertScroll(setOf(false), setOf(false, true))
            advanceAndSettle(200)
            assertScroll(setOf(false), setOf(false))
            open.assertIsDisplayed()
        }
        manage.performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h320dp")
    fun pinnedSheetKeepsScrollOffsetWhenKeyboardTogglesHeaderScrolling() {
        setThemedContent {
            SettingsSheet(
                title = "Details",
                onDismiss = {},
                pinActions = true,
                actions = { Text("Save", Modifier.height(48.dp)) },
            ) {
                repeat(20) { Text("Row ${it + 1}", Modifier.height(40.dp)) }
            }
        }

        text("Row 20").performScrollTo().assertIsDisplayed()
        val previousOffset = verticalScrollOffset()
        assertTrue(previousOffset > 0f)
        fun dispatchIme(visible: Boolean) {
            compose.runOnIdle {
                val decor = checkNotNull(ShadowDialog.getLatestDialog().window).decorView
                val ime = WindowInsets.Type.ime()
                val bottom = decor.height - with(compose.density) { 112.dp.roundToPx() }
                val insets = if (visible) Insets.of(0, 0, 0, bottom) else Insets.NONE
                decor.dispatchApplyWindowInsets(
                    WindowInsets.Builder().setInsets(ime, insets).setVisible(ime, visible).build(),
                )
            }
            compose.waitForIdle()
        }

        dispatchIme(visible = true)
        assertEquals(previousOffset, verticalScrollOffset())
        dispatchIme(visible = false)
        assertEquals(previousOffset, verticalScrollOffset())
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h480dp")
    fun regularHeightWideWindowKeepsCenteredPanelWidthAndOverlaySnackbar() {
        val snackbar = SnackbarHostState()
        var dialogWindow: Window? = null
        lateinit var scope: CoroutineScope
        setThemedContent {
            scope = rememberCoroutineScope()
            SettingsSheet(
                title = "Feedback",
                onDismiss = {},
                modifier = Modifier.testTag("wide-sheet"),
                feedback = SettingsSheetFeedback(snackbar),
                actions = {
                    TextButton({}, Modifier.testTag("sheet-cancel")) { Text("Cancel") }
                },
            ) {
                CaptureDialogWindow { dialogWindow = it }
                listOf("Reason 1", "Reason 2").forEach { Text(it, Modifier.height(48.dp)) }
            }
        }

        compose.runOnIdle {
            assertEquals(MATCH_PARENT, checkNotNull(dialogWindow).attributes.height)
        }
        val sheet = tag("wide-sheet").assertWidthIsEqualTo(460.dp)
        val cancel = tag("sheet-cancel").assertIsDisplayed()
        val sheetBounds = sheet.bounds()
        val cancelBounds = cancel.bounds()
        assertEquals(22.dp, sheetBounds.bottom - cancelBounds.bottom)

        showFailureAndWait(scope, snackbar, "Could not submit feedback.")
        text("Could not submit feedback.").assertIsDisplayed()
        assertEquals(sheetBounds, sheet.bounds())
        assertEquals(cancelBounds, cancel.bounds())
    }

    @Test
    fun detailRowsStackAtTheAvailableBodyWidthWithOrWithoutAnActionBar() {
        val width = mutableStateOf(343.dp)
        val withActions = mutableStateOf(false)
        setThemedContent {
            SettingsSheet(
                title = "Usage",
                onDismiss = {},
                modifier = Modifier.requiredWidth(width.value),
                actions =
                    if (withActions.value) {
                        { Text("Close") }
                    } else null,
            ) {
                SettingsDetailRow("Total", "42")
            }
        }
        fun top(label: String) = compose.onNodeWithText(label, useUnmergedTree = true).bounds().top

        // The wide host window holds a panel with 16dp insets on each side.
        assertTrue(top("42") > top("Total"))
        compose.runOnIdle { withActions.value = true }
        assertTrue(top("42") > top("Total"))
        compose.runOnIdle { width.value = 344.dp }
        assertEquals(top("Total"), top("42"))
    }

    @Test
    fun pinnedSheetHeaderKeepsProgressBetweenTitleAndBody() {
        val snackbar = SnackbarHostState()
        var bodyCompositions = 0
        setThemedContent {
            SettingsSheet(
                title = "Why isn’t this helpful?",
                onDismiss = {},
                pinActions = true,
                feedback = SettingsSheetFeedback(snackbar),
                progress = {
                    ContentReadProgress(
                        R.string.okou_back,
                        visible = true,
                        modifier = Modifier.testTag("sheet-progress"),
                    )
                },
                actions = { TextButton({}) { Text("Cancel") } },
            ) {
                SideEffect { bodyCompositions++ }
                Text("Reason 1", Modifier.height(48.dp))
            }
        }

        val titleBounds = textBounds("Why isn’t this helpful?")
        val progressBounds = tag("sheet-progress").assertIsDisplayed().bounds()
        val firstRowBounds = textBounds("Reason 1")
        compose.runOnIdle { assertEquals(1, bodyCompositions) }
        assertTrue(
            "Progress $progressBounds overlaps title $titleBounds or body $firstRowBounds",
            progressBounds.top >= titleBounds.bottom && progressBounds.bottom <= firstRowBounds.top,
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h550dp")
    fun addingFeedbackKeepsTheKeyboardReaderAndPinnedActionInPlace() = compose.withKeyboardInput {
        val showFeedback = mutableStateOf(false)
        val snackbar = SnackbarHostState()
        lateinit var scope: CoroutineScope
        setThemedContent {
            scope = rememberCoroutineScope()
            SettingsSheet(
                title = "Release notes",
                onDismiss = {},
                actions = { TextButton({}) { Text("Done reading") } },
                pinActions = true,
                keyboardReadingBody = true,
                feedback =
                    if (showFeedback.value) SettingsSheetFeedback(snackbar, manageTimeout = false)
                    else null,
            ) {
                repeat(24) { Text("Change ${it + 1}", Modifier.height(40.dp)) }
            }
        }
        val reader = compose.onNode(hasScrollAction())
        reader.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val scroll = reader.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        reader.performKeyInput { pressKey(Key.PageDown) }
        compose.waitUntil(5_000) { scroll.value() > 0f }
        val offset = scroll.value()
        val footerBounds = textBounds("Done reading")
        compose.runOnIdle {
            showFeedback.value = true
            scope.launch {
                snackbar.showSnackbar("Couldn’t refresh.", duration = SnackbarDuration.Indefinite)
            }
        }
        text("Couldn’t refresh.").assertIsDisplayed()
        reader.assertIsFocused()
        assertEquals(offset, scroll.value())
        assertEquals(footerBounds, textBounds("Done reading"))
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun sheetFeedbackOverlayAndInlineNoticesKeepLayoutAndOptionsClear() {
        val step = mutableIntStateOf(0)
        val showingConnectors = mutableStateOf(false)
        val overlaySnackbar = SnackbarHostState()
        val emptySnackbar = SnackbarHostState()
        val activeSnackbar = SnackbarHostState()
        val returnSnackbar = SnackbarHostState()
        lateinit var scope: CoroutineScope
        setThemedContent {
            scope = rememberCoroutineScope()
            when (step.intValue) {
                0 ->
                    SettingsSheet(
                        title = "Preview",
                        onDismiss = {},
                        modifier = Modifier.testTag("preview-panel"),
                        pinActions = true,
                        feedback =
                            SettingsSheetFeedback(
                                overlaySnackbar,
                                SettingsSheetFeedbackPlacement.BodyOverlay,
                            ),
                        actions = { TextButton({}) { Text("Close") } },
                    ) {
                        Text("Body", Modifier.height(144.dp))
                    }
                1 ->
                    SettingsSheet(
                        title = "Model",
                        onDismiss = {},
                        showBack = true,
                        feedback = SettingsSheetFeedback(emptySnackbar),
                    ) {}
                2 ->
                    SettingsSheet(
                        title = "Chat options",
                        onDismiss = {},
                        pinActions = true,
                        feedback = SettingsSheetFeedback(activeSnackbar, manageTimeout = false),
                    ) {
                        listOf("Add photos or files", "Workflows").forEach {
                            Text(it, Modifier.height(56.dp))
                        }
                    }
                else ->
                    SettingsSheet(
                        title = if (showingConnectors.value) "Connectors" else "Chat options",
                        onDismiss = {},
                        pinActions = true,
                        onBack =
                            if (showingConnectors.value) ({ showingConnectors.value = false })
                            else null,
                        feedback =
                            returnSnackbar
                                .takeUnless { showingConnectors.value }
                                ?.let { SettingsSheetFeedback(it, manageTimeout = false) },
                    ) {
                        if (showingConnectors.value) {
                            Text("Google Calendar", Modifier.height(72.dp))
                        } else {
                            listOf("Add photos", "Add files", "Workflows", "Connectors").forEach {
                                Text(it, Modifier.height(56.dp))
                            }
                        }
                    }
            }
        }

        // BodyOverlay keeps preview bounds, body bounds, and pinned action bounds unchanged.
        val panel = tag("preview-panel")
        val body = text("Body")
        val close = text("Close")
        val panelBounds = panel.bounds()
        val bodyBounds = body.bounds()
        val closeBounds = close.bounds()
        showFailureAndWait(scope, overlaySnackbar, "Save failed")
        text("Save failed").assertIsDisplayed()
        assertEquals(panelBounds, panel.bounds())
        assertEquals(bodyBounds, body.bounds())
        assertEquals(closeBounds, close.bounds())

        // Empty body still displays inline feedback below the header.
        compose.runOnIdle { step.intValue = 1 }
        val title = text("Model").assertIsDisplayed()
        showFailureAndWait(scope, emptySnackbar, "Could not load options.")
        val emptyNotice = textBounds("Could not load options.")
        val titleBounds = title.assertIsDisplayed().bounds()
        assertTrue(
            "Feedback $emptyNotice overlaps header $titleBounds or has zero height",
            emptyNotice.top >= titleBounds.bottom && emptyNotice.height > 0.dp,
        )

        // Opening a sheet with an active failure keeps short options clear of the notice.
        showFailureAndWait(scope, activeSnackbar, "Could not send message.")
        compose.runOnIdle { step.intValue = 2 }
        val firstBounds = textBounds("Add photos or files")
        val secondBounds = textBounds("Workflows")
        val activeNotice = textBounds("Could not send message.")
        assertTrue(
            "Feedback $activeNotice covers short options ($firstBounds, $secondBounds)",
            firstBounds.bottom <= secondBounds.top && secondBounds.bottom <= activeNotice.top,
        )

        // Returning from a shorter subpage with an active failure keeps restored options clear.
        compose.runOnIdle { step.intValue = 3 }
        text("Connectors").assertIsDisplayed()
        compose.runOnIdle { showingConnectors.value = true }
        text("Google Calendar").assertIsDisplayed()
        showFailureAndWait(scope, returnSnackbar, "Could not send message.")
        compose.runOnIdle { showingConnectors.value = false }
        val lastOptionBounds = textBounds("Connectors")
        val restoredNotice = textBounds("Could not send message.")
        assertTrue(
            "Feedback $restoredNotice covers restored options ($lastOptionBounds)",
            lastOptionBounds.bottom <= restoredNotice.top,
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h400dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortChoiceSheetOpeningWithActiveFeedbackDisplaysChoicesClearOfNotice() {
        val snackbar = SnackbarHostState()
        val open = mutableStateOf(false)
        lateinit var scope: CoroutineScope
        setThemedContent {
            scope = rememberCoroutineScope()
            if (open.value) {
                SettingsChoiceSheet(
                    title = "Image model",
                    dismiss = {},
                    options = listOf("Standard", "Vivid"),
                    selectedIndex = 0,
                    optionKey = { it },
                    snackbar = snackbar,
                ) { option, position ->
                    SettingsChoiceRow(
                        option,
                        selected = option == "Standard",
                        enabled = true,
                        onClick = {},
                        modifier = position,
                    )
                }
            }
        }
        showFailureAndWait(scope, snackbar, "Could not save image model.")
        compose.runOnIdle { open.value = true }

        tag("compact-panel-top-app-bar").assertIsDisplayed()
        val firstBounds = textBounds("Standard")
        val secondBounds = textBounds("Vivid")
        val noticeBounds = textBounds("Could not save image model.")
        assertTrue(
            "Feedback $noticeBounds covers choice rows ($firstBounds, $secondBounds)",
            firstBounds.bottom <= secondBounds.top && secondBounds.bottom <= noticeBounds.top,
        )
    }

    @Test
    fun wideCenteredModalSeparatesOutsideDismissAndEscapeFromSystemBack() {
        val modal = ModalState()
        lateinit var window: Window
        setThemedContent {
            if (modal.open.value) {
                SettingsModal(onDismiss = modal.onDismiss, onBack = modal.onBack()) { centered ->
                    check(centered)
                    CaptureDialogWindow { window = it }
                    Text(
                        if (modal.subpage.value) "Subpage" else "Parent",
                        Modifier.height(96.dp).testTag("modal-content"),
                    )
                }
            }
        }

        val initialDialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }
        text("Subpage").assertIsDisplayed()
        dispatchSystemBack(initialDialog)
        text("Parent").assertIsDisplayed()
        modal.assertCounts(back = 1, dismiss = 0)
        compose.runOnIdle { assertSame(initialDialog, ShadowDialog.getLatestDialog()) }

        // Outside tap and hardware Escape both invoke onDismiss rather than onBack.
        compose.runOnIdle { modal.subpage.value = true }
        text("Subpage").assertIsDisplayed()
        tapOutside(window)
        tag("modal-content").assertDoesNotExist()
        modal.assertCounts(back = 1, dismiss = 1)

        compose.runOnIdle {
            modal.subpage.value = true
            modal.open.value = true
        }
        text("Subpage").assertIsDisplayed()
        dispatchEscape()
        tag("modal-content").assertDoesNotExist()
        modal.assertCounts(back = 1, dismiss = 2)
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h320dp")
    fun compactFullScreenModalRoutesSystemBackToOnBackWithoutDismissing() {
        val modal = ModalState()
        setThemedContent {
            if (modal.open.value) {
                SettingsModal(
                    onDismiss = modal.onDismiss,
                    fullScreen = true,
                    onBack = modal.onBack(),
                ) {
                    Text(
                        if (modal.subpage.value) "Subpage" else "Parent",
                        Modifier.height(96.dp).testTag("modal-content"),
                    )
                }
            }
        }

        val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }
        text("Subpage").assertIsDisplayed()
        dispatchSystemBack(dialog)
        text("Parent").assertIsDisplayed()
        modal.assertCounts(back = 1, dismiss = 0)
        compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()) }

        // System Back on the root page dismisses the full-screen modal.
        dispatchSystemBack(dialog)
        tag("modal-content").assertDoesNotExist()
        modal.assertCounts(back = 1, dismiss = 1)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun phoneModalBottomSheetSeparatesEscapeFromSystemBackAndRespectsGuards() {
        val modal = ModalState()
        val dismissible = mutableStateOf(false)
        val allowConfirm = mutableStateOf(false)
        val childConsumesEscape = mutableStateOf(true)
        var confirmCalls = 0
        val keyboardInput = keyboardInputModeManager()
        setThemedContent {
            CompositionLocalProvider(LocalInputModeManager provides keyboardInput) {
                if (modal.open.value) {
                    SettingsModal(
                        onDismiss = modal.onDismiss,
                        dismissible = dismissible.value,
                        confirmDismiss = {
                            confirmCalls++
                            allowConfirm.value
                        },
                        onBack = modal.onBack(),
                    ) { centered ->
                        check(!centered)
                        TextButton(
                            onClick = {},
                            modifier =
                                Modifier.testTag("sheet-focus").onKeyEvent { event ->
                                    if (
                                        childConsumesEscape.value &&
                                            event.key == Key.Escape &&
                                            event.type == KeyEventType.KeyDown
                                    ) {
                                        childConsumesEscape.value = false
                                        true
                                    } else false
                                },
                        ) {
                            Text(if (modal.subpage.value) "Subpage" else "Parent")
                        }
                    }
                }
            }
        }

        val target = tag("sheet-focus")
        fun focusTarget() {
            target.assertIsDisplayed().performSemanticsAction(SemanticsActions.RequestFocus)
            target.assertIsFocused()
        }
        fun assertEscapeResult(displayed: Boolean, confirm: Int, dismiss: Int) {
            if (displayed) target.assertIsDisplayed() else target.assertDoesNotExist()
            assertEquals(confirm, confirmCalls)
            modal.assertCounts(back = 0, dismiss = dismiss)
        }
        focusTarget()

        // Escape does not dismiss when dismissible is false.
        target.performKeyInput { pressKey(Key.Escape) }
        assertEscapeResult(displayed = true, confirm = 0, dismiss = 0)

        // Child consuming KeyDown prevents dismissal on matching KeyUp.
        compose.runOnIdle {
            dismissible.value = true
            allowConfirm.value = true
            childConsumesEscape.value = true
        }
        target.performKeyInput { pressKey(Key.Escape) }
        assertEscapeResult(displayed = true, confirm = 0, dismiss = 0)

        // Orphaned KeyUp without KeyDown does not dismiss.
        compose.runOnIdle {
            ShadowDialog.getLatestDialog()
                .dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE))
        }
        assertEscapeResult(displayed = true, confirm = 0, dismiss = 0)

        // confirmDismiss can veto Escape dismissal.
        compose.runOnIdle { allowConfirm.value = false }
        target.performKeyInput { pressKey(Key.Escape) }
        assertEscapeResult(displayed = true, confirm = 1, dismiss = 0)

        // Escape from a subpage dismisses directly without calling onBack.
        compose.runOnIdle { allowConfirm.value = true }
        target.performKeyInput { pressKey(Key.Escape) }
        assertEscapeResult(displayed = false, confirm = 2, dismiss = 1)

        // Re-open on a subpage and verify hardware Escape dispatched to the dialog also dismisses.
        compose.runOnIdle {
            modal.subpage.value = true
            modal.open.value = true
        }
        focusTarget()
        dispatchEscape()
        assertEscapeResult(displayed = false, confirm = 3, dismiss = 2)
    }
}
