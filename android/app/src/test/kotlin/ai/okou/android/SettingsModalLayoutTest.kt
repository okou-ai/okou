package ai.okou.android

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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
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
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.test.platform.app.InstrumentationRegistry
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
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w1180dp-h820dp")
class SettingsModalLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h400dp")
    fun shortPanelUpdatesItsOwnSystemBarsWithTheResolvedTheme() {
        val dark = mutableStateOf(false)
        lateinit var modalWindow: Window
        compose.setContent {
            OkouTheme(dark.value) {
                SettingsSheet(title = "Settings", onDismiss = {}) {
                    val dialogWindow = (LocalView.current.parent as DialogWindowProvider).window
                    SideEffect { modalWindow = dialogWindow }
                    Text("Panel content")
                }
            }
        }

        fun assertLightBars(light: Boolean) {
            compose.runOnIdle {
                val bars = WindowCompat.getInsetsController(modalWindow, modalWindow.decorView)
                assertEquals(light, bars.isAppearanceLightStatusBars)
                assertEquals(light, bars.isAppearanceLightNavigationBars)
            }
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
        compose.setContent {
            OkouTheme(false) {
                if (open.value) {
                    SettingsModal(onDismiss = { open.value = false }) { centered ->
                        check(centered)
                        val dialogWindow = (LocalView.current.parent as DialogWindowProvider).window
                        SideEffect { window = dialogWindow }
                        Column(
                            Modifier.fillMaxWidth()
                                .animateContentSize(alignment = Alignment.Center)
                                .testTag("settings-modal-panel"),
                        ) {
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                if (loaded.value) {
                                    repeat(30) { index ->
                                        Text("Item ${index + 1}", Modifier.height(48.dp))
                                    }
                                } else {
                                    Text("Loading", Modifier.height(120.dp))
                                }
                            }
                        }
                    }
                }
            }
        }

        val panel = compose.onNodeWithTag("settings-modal-panel")
        fun panelHeight() = panel.getUnclippedBoundsInRoot().let { it.bottom - it.top }
        val loadingHeight = panelHeight()
        assertEquals(120.dp, loadingHeight)
        val windowHeight = compose.runOnIdle {
            assertEquals(MATCH_PARENT, window.attributes.height)
            window.decorView.height.also { assertTrue(it > 0) }
        }

        compose.mainClock.autoAdvance = false
        compose.runOnIdle { loaded.value = true }
        repeat(6) {
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle {
                assertEquals(MATCH_PARENT, window.attributes.height)
                assertEquals(windowHeight, window.decorView.height)
            }
        }
        compose.mainClock.autoAdvance = true
        assertTrue(panelHeight() > loadingHeight)
        compose.onNodeWithText("Item 30").performScrollTo().assertIsDisplayed()

        compose.runOnIdle {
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
        panel.assertDoesNotExist()
    }

    @Test
    fun sheetReplacesPeerContentInPlaceAndMirrorsCompactDrillDownInRtl() {
        val step = mutableStateOf("Preview")
        val scale = mutableFloatStateOf(1f)
        val limitedHeight = mutableStateOf(false)
        compose.setContent {
            val page = step.value
            OkouTheme(false) {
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
                                .heightIn(
                                    max = if (limitedHeight.value) 130.dp else Dp.Unspecified,
                                ),
                        actions = { Text("Done", Modifier.height(48.dp)) },
                        pinActions = true,
                        animateSize = true,
                    ) { entryPage ->
                        val height = if (entryPage == "Preview") 96.dp else 216.dp
                        Text(entryPage, Modifier.fillMaxWidth().height(height))
                    }
                }
            }
        }

        val sheet = compose.onNodeWithTag("share-sheet")
        val preview = compose.onNodeWithText("Preview")
        val link = compose.onNodeWithText("Link")
        val access = compose.onNodeWithText("Access")
        val linkHeading = compose.onNodeWithText("Link heading")
        val accessHeading = compose.onNodeWithText("Access heading")
        fun sheetHeight() = sheet.getUnclippedBoundsInRoot().let { it.bottom - it.top }
        fun headingEnd() = sheet.getUnclippedBoundsInRoot().right - 16.dp
        val previewLeft = preview.getUnclippedBoundsInRoot().left
        val previewHeight = sheetHeight()

        compose.mainClock.autoAdvance = false
        try {
            fun drawFrames(count: Int) {
                repeat(count) {
                    compose.mainClock.advanceTimeByFrame()
                    compose.waitForIdle()
                }
            }

            fun show(page: String) {
                compose.runOnIdle { step.value = page }
                drawFrames(3)
            }

            show("Link")
            preview.assertDoesNotExist()
            assertEquals(previewLeft, link.getUnclippedBoundsInRoot().left)
            assertEquals(headingEnd(), linkHeading.getUnclippedBoundsInRoot().right)
            drawFrames(3)
            val growingHeight = sheetHeight()
            compose.mainClock.advanceTimeBy(250)
            val linkBounds = link.getUnclippedBoundsInRoot()
            val settledHeight = sheetHeight()
            assertTrue(
                "Expected a height between $previewHeight and $settledHeight, saw $growingHeight",
                growingHeight > previewHeight && growingHeight < settledHeight,
            )

            show("Access")
            link.assertDoesNotExist()
            linkHeading.assertDoesNotExist()
            val pushOffset = linkBounds.left - access.getUnclippedBoundsInRoot().left
            assertTrue(pushOffset > 0.dp && pushOffset <= 20.dp)
            assertEquals(headingEnd() - pushOffset, accessHeading.getUnclippedBoundsInRoot().right)
            compose.mainClock.advanceTimeBy(200)
            assertEquals(linkBounds, access.getUnclippedBoundsInRoot())

            show("Link")
            access.assertDoesNotExist()
            val popOffset = link.getUnclippedBoundsInRoot().left - linkBounds.left
            assertTrue(popOffset > 0.dp && popOffset <= 20.dp)
            compose.mainClock.advanceTimeBy(200)
            assertEquals(linkBounds, link.getUnclippedBoundsInRoot())

            compose.runOnIdle { scale.floatValue = 0f }
            show("Preview")
            link.assertDoesNotExist()
            assertEquals(previewLeft, preview.getUnclippedBoundsInRoot().left)
            assertEquals(previewHeight, sheetHeight())

            show("Access")
            preview.assertDoesNotExist()
            assertEquals(linkBounds, access.getUnclippedBoundsInRoot())
            assertEquals(settledHeight, sheetHeight())

            compose.runOnIdle {
                scale.floatValue = 1f
                limitedHeight.value = true
            }
            drawFrames(3)
            compose
                .onNode(hasScrollAction() and hasAnyDescendant(hasText("Access heading")))
                .assertExists()
            show("Link")
            assertEquals(headingEnd(), linkHeading.getUnclippedBoundsInRoot().right)
            assertEquals(linkBounds.left, link.getUnclippedBoundsInRoot().left)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h820dp")
    fun sheetSubpageMotionKeepsOutgoingDrawingAndUsesActiveHeightAndBack() {
        val detail = mutableStateOf(false)
        val scale = mutableFloatStateOf(1f)
        val mounted = mutableSetOf<Boolean>()
        val interactivePages = mutableSetOf<Boolean>()
        compose.setContent {
            val showingDetail = detail.value
            OkouTheme(false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    SettingsSheet(
                        page = showingDetail,
                        pageDepth = { if (it) 1 else 0 },
                        title = if (showingDetail) "Details" else "Options",
                        onDismiss = {},
                        modifier = Modifier.testTag("options-sheet"),
                        onBack = if (showingDetail) ({ detail.value = false }) else null,
                    ) { entryDetail ->
                        val interactive = LocalDestinationInteractive.current
                        DisposableEffect(entryDetail) {
                            mounted += entryDetail
                            onDispose { mounted -= entryDetail }
                        }
                        DisposableEffect(entryDetail, interactive) {
                            if (interactive) interactivePages += entryDetail
                            onDispose { if (interactive) interactivePages -= entryDetail }
                        }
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
        }

        val sheet = compose.onNodeWithTag("options-sheet")
        val open = compose.onNodeWithText("Open details")
        val back = compose.onNodeWithContentDescription("Back")
        val options = compose.onNodeWithText("Options")
        val details = compose.onNodeWithText("Details")
        val optionsBounds = sheet.getUnclippedBoundsInRoot()
        val titleBounds = options.getUnclippedBoundsInRoot()
        val detailTitleStart = titleBounds.left + 48.dp
        val bodyGap =
            compose.onNodeWithTag("options-body").getUnclippedBoundsInRoot().top - titleBounds.top
        assertEquals(optionsBounds.left + 16.dp, titleBounds.left)
        val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }

        fun drawFrames(count: Int) {
            repeat(count) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
        }

        compose.mainClock.autoAdvance = false
        try {
            open.performClick()
            drawFrames(3)
            compose.runOnIdle {
                assertSame(dialog, ShadowDialog.getLatestDialog())
                assertEquals(setOf(true), interactivePages)
                assertEquals(setOf(false, true), mounted)
            }
            open.assertDoesNotExist()
            options.assertDoesNotExist()
            back.assertExists()
            val detailBounds = sheet.getUnclippedBoundsInRoot()
            val pushingTitle = details.getUnclippedBoundsInRoot()
            assertTrue(
                pushingTitle.left > detailTitleStart &&
                    pushingTitle.left <= detailTitleStart + 20.dp,
            )
            assertTrue(
                detailBounds.bottom - detailBounds.top < optionsBounds.bottom - optionsBounds.top,
            )
            assertEquals(
                bodyGap,
                compose.onNodeWithText("Detail body").getUnclippedBoundsInRoot().top -
                    pushingTitle.top,
            )

            back.performClick()
            drawFrames(1)
            open.assertExists()
            back.assertDoesNotExist()
            compose.onNodeWithText("Detail body").assertDoesNotExist()
            details.assertDoesNotExist()
            compose.mainClock.advanceTimeBy(256)
            compose.runOnIdle {
                assertEquals(setOf(false), interactivePages)
                assertEquals(setOf(false), mounted)
            }
            assertEquals(optionsBounds, sheet.getUnclippedBoundsInRoot())

            compose.runOnIdle { scale.floatValue = 0f }
            open.performClick()
            drawFrames(3)
            compose.runOnIdle {
                assertEquals(setOf(true), interactivePages)
                assertEquals(setOf(true), mounted)
            }
            assertEquals(detailBounds, sheet.getUnclippedBoundsInRoot())
            assertEquals(detailTitleStart, details.getUnclippedBoundsInRoot().left)
            back.assertExists()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun pagedSheetKeepsBackPositionAndKeyboardFocusWhileTitleMoves() {
        val detail = mutableStateOf(false)
        val backFocus = FocusRequester()
        val input = InstrumentationRegistry.getInstrumentation()
        input.setInTouchMode(false)
        try {
            compose.setContent {
                val showingDetail = detail.value
                OkouTheme(false) {
                    SettingsSheet(
                        page = showingDetail,
                        pageDepth = { if (it) 2 else 1 },
                        title = if (showingDetail) "Accounts" else "Connectors",
                        onDismiss = {},
                        showBack = true,
                        onBack = if (showingDetail) ({ detail.value = false }) else null,
                        backFocus = backFocus,
                    ) {
                        TextButton(onClick = { detail.value = true }) { Text("Open accounts") }
                    }
                }
            }
            val back = compose.onNodeWithContentDescription("Back")
            val overviewTitle = compose.onNodeWithText("Connectors")
            val detailTitle = compose.onNodeWithText("Accounts")
            val backBounds = back.getUnclippedBoundsInRoot()
            val titleStart = overviewTitle.getUnclippedBoundsInRoot().left
            compose.runOnIdle { backFocus.requestFocus() }
            back.assertIsFocused()

            compose.mainClock.autoAdvance = false
            compose.onNodeWithText("Open accounts").performClick()
            repeat(5) { compose.mainClock.advanceTimeByFrame() }
            overviewTitle.assertDoesNotExist()
            back.assertIsFocused()
            assertEquals(backBounds, back.getUnclippedBoundsInRoot())
            val enteringStart = detailTitle.getUnclippedBoundsInRoot().left
            assertTrue(enteringStart > titleStart && enteringStart <= titleStart + 20.dp)

            compose.mainClock.advanceTimeBy(200)
            back.assertIsFocused()
            assertEquals(backBounds, back.getUnclippedBoundsInRoot())
            assertEquals(titleStart, detailTitle.getUnclippedBoundsInRoot().left)
        } finally {
            compose.mainClock.autoAdvance = true
            input.setInTouchMode(true)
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
        compose.setContent {
            scope = rememberCoroutineScope()
            val showingDetail = detail.value
            LaunchedEffect(snackbar) {
                snackbar.showSnackbar(message, duration = SnackbarDuration.Indefinite)
            }
            OkouTheme(false) {
                SettingsSheet(
                    page = showingDetail,
                    pageDepth = { if (it) 2 else 1 },
                    title = if (showingDetail) "Accounts" else "Connectors",
                    onDismiss = {},
                    onBack = if (showingDetail) ({ detail.value = false }) else null,
                    actions =
                        if (showingDetail) null else ({ Text("Manage", Modifier.height(56.dp)) }),
                    pinActions = true,
                    pageRetainedScroll = { entry -> overviewScroll.takeUnless { entry } },
                    feedback =
                        if (showingDetail) null
                        else SettingsSheetFeedback(snackbar, manageTimeout = false),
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
        }

        val open = compose.onNodeWithText("Open accounts")
        val notice = compose.onNodeWithText(message).assertIsDisplayed()
        open.performScrollTo().assertIsDisplayed()
        val previousOffset = compose.runOnIdle { overviewScroll.value }
        assertTrue(previousOffset > 0)
        open.performClick()
        compose.onNodeWithText("Account").assertIsDisplayed()
        notice.assertDoesNotExist()
        compose.runOnIdle { assertEquals(previousOffset, overviewScroll.value) }
        compose.onNodeWithContentDescription("Back").performClick()
        notice.assertIsDisplayed()
        open.assertIsDisplayed()
        compose.runOnIdle { assertEquals(previousOffset, overviewScroll.value) }

        compose.runOnIdle {
            snackbar.currentSnackbarData?.dismiss()
            scope.launch {
                snackbar.showSnackbar(replacement, duration = SnackbarDuration.Indefinite)
            }
        }
        val secondNotice = compose.onNodeWithText(replacement).assertIsDisplayed()
        open.performClick()
        compose.onNodeWithText("Account").assertIsDisplayed()
        secondNotice.assertDoesNotExist()
        compose.runOnIdle { assertEquals(previousOffset, overviewScroll.value) }
        compose.onNodeWithContentDescription("Back").performClick()
        secondNotice.assertIsDisplayed()
        open.assertIsDisplayed()
        compose.runOnIdle { assertEquals(previousOffset, overviewScroll.value) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h320dp")
    fun interruptedSubpageReturnKeepsScrollAndChoiceFocusInShortWindow() {
        val input = InstrumentationRegistry.getInstrumentation()
        input.setInTouchMode(false)
        try {
            val showingModel = mutableStateOf(false)
            val optionsScroll = ScrollState(0)
            val choices = (1..20).map { "Model $it" }
            val mounted = mutableSetOf<Boolean>()
            val interactivePages = mutableSetOf<Boolean>()
            compose.setContent {
                val model = showingModel.value
                OkouTheme(false) {
                    SettingsSheet(
                        page = model,
                        pageDepth = { if (it) 1 else 0 },
                        title = if (model) "Model" else "Options",
                        onDismiss = {},
                        onBack = if (model) ({ showingModel.value = false }) else null,
                        pageRetainedScroll = { entry -> optionsScroll.takeUnless { entry } },
                    ) { entryModel ->
                        val interactive = LocalDestinationInteractive.current
                        DisposableEffect(entryModel) {
                            mounted += entryModel
                            onDispose { mounted -= entryModel }
                        }
                        DisposableEffect(entryModel, interactive) {
                            if (interactive) interactivePages += entryModel
                            onDispose { if (interactive) interactivePages -= entryModel }
                        }
                        if (entryModel) {
                            val focusedKey = remember { mutableStateOf<String?>(null) }
                            SettingsChoiceFocus(
                                focusedKey = focusedKey,
                                initialKey = choices[16],
                                isAvailable = { it in choices },
                            ) { position ->
                                Column(Modifier.fillMaxWidth()) {
                                    for (choice in choices) {
                                        SettingsRadioRow(
                                            title = choice,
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
                            TextButton(
                                onClick = { showingModel.value = true },
                                modifier = Modifier.height(56.dp),
                            ) {
                                Text("Open model")
                            }
                        }
                    }
                }
            }

            fun drawFrames(count: Int) {
                repeat(count) {
                    compose.mainClock.advanceTimeByFrame()
                    compose.waitForIdle()
                }
            }

            compose.onNodeWithText("Open model").performClick()
            val focusedChoice = compose.onNodeWithText(choices[16])
            compose.onNodeWithText(choices.last()).performScrollTo().assertIsDisplayed()
            focusedChoice.assertIsDisplayed().assertIsFocused()
            val scrollRange = {
                compose
                    .onNode(hasScrollAction())
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.VerticalScrollAxisRange]
                    .value()
            }
            val scrolledOffset = scrollRange()
            assertTrue(scrolledOffset > 0f)

            compose.mainClock.autoAdvance = false
            try {
                compose.onNodeWithContentDescription("Back").performClick()
                drawFrames(2)
                compose.runOnIdle {
                    assertEquals(setOf(false), interactivePages)
                    assertEquals(setOf(false, true), mounted)
                }
                compose.onNodeWithText("Open model").performClick()
                drawFrames(1)
                compose.mainClock.advanceTimeBy(256)
                compose.waitForIdle()
                compose.runOnIdle {
                    assertEquals(setOf(true), interactivePages)
                    assertEquals(setOf(true), mounted)
                }
                assertTrue(scrollRange() > 0f)
                focusedChoice.assertIsDisplayed().assertIsFocused()
            } finally {
                compose.mainClock.autoAdvance = true
            }
        } finally {
            input.resetInTouchMode()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h160dp")
    fun shortWindowScrolledActionsKeepOverviewScrollDuringSubpageMotion() {
        val detail = mutableStateOf(false)
        val overviewScroll = ScrollState(0)
        val mounted = mutableSetOf<Boolean>()
        val interactivePages = mutableSetOf<Boolean>()
        compose.setContent {
            val showingDetail = detail.value
            OkouTheme(false) {
                SettingsSheet(
                    page = showingDetail,
                    pageDepth = { if (it) 2 else 1 },
                    title = if (showingDetail) "Accounts" else "Connectors",
                    onDismiss = {},
                    onBack = if (showingDetail) ({ detail.value = false }) else null,
                    actions =
                        if (showingDetail) null else ({ Text("Manage", Modifier.height(48.dp)) }),
                    pinActions = true,
                    pageRetainedScroll = { entry -> overviewScroll.takeUnless { entry } },
                ) { entryDetail ->
                    val interactive = LocalDestinationInteractive.current
                    DisposableEffect(entryDetail) {
                        mounted += entryDetail
                        onDispose { mounted -= entryDetail }
                    }
                    DisposableEffect(entryDetail, interactive) {
                        if (interactive) interactivePages += entryDetail
                        onDispose { if (interactive) interactivePages -= entryDetail }
                    }
                    if (entryDetail) {
                        Text("Account", Modifier.height(48.dp))
                    } else {
                        Column(Modifier.fillMaxWidth()) {
                            Box(Modifier.height(240.dp))
                            TextButton(onClick = { detail.value = true }) {
                                Text("Open accounts")
                            }
                        }
                    }
                }
            }
        }

        fun drawFrames(count: Int) {
            repeat(count) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
        }

        val open = compose.onNodeWithText("Open accounts")
        val manage = compose.onNodeWithText("Manage")
        manage.performScrollTo().assertIsDisplayed()
        open.performScrollTo().assertIsDisplayed()
        val previousOffset = compose.runOnIdle { overviewScroll.value }
        assertTrue(previousOffset > 0)

        compose.mainClock.autoAdvance = false
        try {
            open.performClick()
            drawFrames(3)
            compose.runOnIdle {
                assertEquals(setOf(true), interactivePages)
                assertEquals(setOf(false, true), mounted)
                assertEquals(previousOffset, overviewScroll.value)
            }
            manage.assertDoesNotExist()
            compose.onNodeWithText("Account").assertExists()

            compose.mainClock.advanceTimeBy(200)
            compose.waitForIdle()
            compose.runOnIdle {
                assertEquals(setOf(true), interactivePages)
                assertEquals(setOf(true), mounted)
            }
            compose.onNodeWithText("Account").assertIsDisplayed()
            compose.onNodeWithContentDescription("Back").performClick()
            drawFrames(3)
            compose.runOnIdle {
                assertEquals(setOf(false), interactivePages)
                assertEquals(setOf(false, true), mounted)
                assertEquals(previousOffset, overviewScroll.value)
            }
            compose.mainClock.advanceTimeBy(200)
            compose.waitForIdle()
            compose.runOnIdle {
                assertEquals(setOf(false), interactivePages)
                assertEquals(setOf(false), mounted)
                assertEquals(previousOffset, overviewScroll.value)
            }
            open.assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        manage.performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h320dp")
    fun pinnedSheetKeepsScrollOffsetWhenKeyboardTogglesHeaderScrolling() {
        compose.setContent {
            OkouTheme(false) {
                SettingsSheet(
                    title = "Details",
                    onDismiss = {},
                    pinActions = true,
                    actions = { Text("Save", Modifier.height(48.dp)) },
                ) {
                    repeat(20) { Text("Row ${it + 1}", Modifier.height(40.dp)) }
                }
            }
        }

        val scrollOffset = {
            compose
                .onNode(hasScrollAction())
                .fetchSemanticsNode()
                .config[SemanticsProperties.VerticalScrollAxisRange]
                .value()
        }
        compose.onNodeWithText("Row 20").performScrollTo().assertIsDisplayed()
        val previousOffset = scrollOffset()
        assertTrue(previousOffset > 0f)

        compose.runOnIdle {
            val decor = checkNotNull(ShadowDialog.getLatestDialog().window).decorView
            val keyboardHeight = decor.height - with(compose.density) { 112.dp.roundToPx() }
            val ime = WindowInsets.Type.ime()
            decor.dispatchApplyWindowInsets(
                WindowInsets.Builder()
                    .setInsets(ime, Insets.of(0, 0, 0, keyboardHeight))
                    .setVisible(ime, true)
                    .build(),
            )
        }
        compose.waitForIdle()
        assertEquals(previousOffset, scrollOffset())

        compose.runOnIdle {
            val decor = checkNotNull(ShadowDialog.getLatestDialog().window).decorView
            val ime = WindowInsets.Type.ime()
            decor.dispatchApplyWindowInsets(
                WindowInsets.Builder().setInsets(ime, Insets.NONE).setVisible(ime, false).build(),
            )
        }
        compose.waitForIdle()
        assertEquals(previousOffset, scrollOffset())
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h480dp")
    fun regularHeightWideWindowKeepsCenteredPanelWidthAndOverlaySnackbar() {
        val snackbar = SnackbarHostState()
        var dialogWindow: Window? = null
        lateinit var triggerNotice: () -> Unit
        compose.setContent {
            val scope = rememberCoroutineScope()
            SideEffect {
                triggerNotice = {
                    scope.launch { snackbar.showFeedbackFailure("Could not submit feedback.") }
                }
            }
            OkouTheme(false) {
                SettingsSheet(
                    title = "Feedback",
                    onDismiss = {},
                    modifier = Modifier.testTag("wide-sheet"),
                    feedback = SettingsSheetFeedback(snackbar),
                    actions = {
                        TextButton(onClick = {}, modifier = Modifier.testTag("sheet-cancel")) {
                            Text("Cancel")
                        }
                    },
                ) {
                    val provider = LocalView.current.parent as? DialogWindowProvider
                    SideEffect { dialogWindow = provider?.window }
                    Text("Reason 1", Modifier.height(48.dp))
                    Text("Reason 2", Modifier.height(48.dp))
                }
            }
        }

        compose.runOnIdle {
            assertEquals(MATCH_PARENT, checkNotNull(dialogWindow).attributes.height)
        }
        val sheet = compose.onNodeWithTag("wide-sheet").assertWidthIsEqualTo(460.dp)
        val cancel = compose.onNodeWithTag("sheet-cancel").assertIsDisplayed()
        val sheetBounds = sheet.getUnclippedBoundsInRoot()
        val cancelBounds = cancel.getUnclippedBoundsInRoot()
        assertEquals(22.dp, sheetBounds.bottom - cancelBounds.bottom)

        compose.runOnIdle { triggerNotice() }
        compose.onNodeWithText("Could not submit feedback.").assertIsDisplayed()
        assertEquals(sheetBounds, sheet.getUnclippedBoundsInRoot())
        assertEquals(cancelBounds, cancel.getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun bodyOverlayDoesNotResizeThePreviewOrMoveItsActions() {
        val snackbar = SnackbarHostState()
        lateinit var triggerNotice: () -> Unit
        compose.setContent {
            val scope = rememberCoroutineScope()
            SideEffect {
                triggerNotice = { scope.launch { snackbar.showFeedbackFailure("Save failed") } }
            }
            OkouTheme(false) {
                SettingsSheet(
                    title = "Preview",
                    onDismiss = {},
                    modifier = Modifier.testTag("preview-panel"),
                    pinActions = true,
                    feedback =
                        SettingsSheetFeedback(snackbar, SettingsSheetFeedbackPlacement.BodyOverlay),
                    actions = { TextButton(onClick = {}) { Text("Close") } },
                ) {
                    Text("Body", Modifier.height(144.dp))
                }
            }
        }
        val panel = compose.onNodeWithTag("preview-panel")
        val body = compose.onNodeWithText("Body")
        val close = compose.onNodeWithText("Close")
        val panelBounds = panel.getUnclippedBoundsInRoot()
        val bodyBounds = body.getUnclippedBoundsInRoot()
        val closeBounds = close.getUnclippedBoundsInRoot()

        compose.runOnIdle { triggerNotice() }
        compose.onNodeWithText("Save failed").assertIsDisplayed()
        assertEquals(panelBounds, panel.getUnclippedBoundsInRoot())
        assertEquals(bodyBounds, body.getUnclippedBoundsInRoot())
        assertEquals(closeBounds, close.getUnclippedBoundsInRoot())
    }

    @Test
    fun pinnedSheetHeaderKeepsProgressBetweenTitleAndBody() {
        val snackbar = SnackbarHostState()
        var bodyCompositions = 0
        compose.setContent {
            OkouTheme(false) {
                SettingsSheet(
                    title = "Why isn’t this helpful?",
                    onDismiss = {},
                    pinActions = true,
                    feedback = SettingsSheetFeedback(snackbar),
                    progress = {
                        ContentReadProgress(
                            R.string.settings_email_refreshing,
                            visible = true,
                            modifier = Modifier.testTag("sheet-progress"),
                        )
                    },
                    actions = { TextButton(onClick = {}) { Text("Cancel") } },
                ) {
                    SideEffect { bodyCompositions++ }
                    Text("Reason 1", Modifier.height(48.dp))
                }
            }
        }

        val titleBounds =
            compose
                .onNodeWithText("Why isn’t this helpful?")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        val progressBounds =
            compose.onNodeWithTag("sheet-progress").assertIsDisplayed().getUnclippedBoundsInRoot()
        val firstRowBounds =
            compose.onNodeWithText("Reason 1").assertIsDisplayed().getUnclippedBoundsInRoot()
        compose.runOnIdle { assertEquals(1, bodyCompositions) }
        assertTrue(
            "Progress $progressBounds overlaps title $titleBounds or body $firstRowBounds",
            progressBounds.top >= titleBounds.bottom && progressBounds.bottom <= firstRowBounds.top,
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h550dp")
    fun addingFeedbackKeepsTheKeyboardReaderAndPinnedActionInPlace() {
        val input = InstrumentationRegistry.getInstrumentation()
        input.setInTouchMode(false)
        try {
            val showFeedback = mutableStateOf(false)
            val snackbar = SnackbarHostState()
            lateinit var scope: CoroutineScope
            compose.setContent {
                scope = rememberCoroutineScope()
                OkouTheme(false) {
                    SettingsSheet(
                        title = "Release notes",
                        onDismiss = {},
                        actions = { TextButton(onClick = {}) { Text("Done reading") } },
                        pinActions = true,
                        keyboardReadingBody = true,
                        feedback =
                            if (showFeedback.value)
                                SettingsSheetFeedback(snackbar, manageTimeout = false)
                            else null,
                    ) {
                        repeat(24) { Text("Change ${it + 1}", Modifier.height(40.dp)) }
                    }
                }
            }
            val reader = compose.onNode(hasScrollAction())
            reader.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            val scroll =
                reader.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            reader.performKeyInput { pressKey(Key.PageDown) }
            compose.waitUntil(5_000) { scroll.value() > 0f }
            val offset = scroll.value()
            val footer = compose.onNodeWithText("Done reading")
            val footerBounds = footer.assertIsDisplayed().getUnclippedBoundsInRoot()
            compose.runOnIdle {
                showFeedback.value = true
                scope.launch {
                    snackbar.showSnackbar(
                        "Couldn’t refresh.",
                        duration = SnackbarDuration.Indefinite,
                    )
                }
            }
            compose.onNodeWithText("Couldn’t refresh.").assertIsDisplayed()
            reader.assertIsFocused()
            assertEquals(offset, scroll.value())
            assertEquals(footerBounds, footer.assertIsDisplayed().getUnclippedBoundsInRoot())
        } finally {
            input.resetInTouchMode()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun emptySheetBodyStillDisplaysInlineFeedbackBelowHeader() {
        val snackbar = SnackbarHostState()
        lateinit var triggerNotice: () -> Unit
        compose.setContent {
            val scope = rememberCoroutineScope()
            SideEffect {
                triggerNotice = {
                    scope.launch { snackbar.showFeedbackFailure("Could not load options.") }
                }
            }
            OkouTheme(false) {
                SettingsSheet(
                    title = "Model",
                    onDismiss = {},
                    showBack = true,
                    feedback = SettingsSheetFeedback(snackbar),
                ) {}
            }
        }

        val title = compose.onNodeWithText("Model").assertIsDisplayed()
        compose.runOnIdle { triggerNotice() }
        val noticeBounds =
            compose
                .onNodeWithText("Could not load options.")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        val titleBounds = title.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(
            "Feedback $noticeBounds overlaps header $titleBounds or has zero height",
            noticeBounds.top >= titleBounds.bottom && noticeBounds.bottom > noticeBounds.top,
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun sheetOpeningWithActiveFeedbackDisplaysShortOptionsClearOfNotice() {
        val snackbar = SnackbarHostState()
        val open = mutableStateOf(false)
        compose.setContent {
            val scope = rememberCoroutineScope()
            SideEffect {
                if (snackbar.currentSnackbarData == null) {
                    scope.launch { snackbar.showFeedbackFailure("Could not send message.") }
                }
            }
            OkouTheme(false) {
                if (open.value) {
                    SettingsSheet(
                        title = "Chat options",
                        onDismiss = {},
                        pinActions = true,
                        feedback = SettingsSheetFeedback(snackbar, manageTimeout = false),
                    ) {
                        Text("Add photos or files", Modifier.height(56.dp))
                        Text("Workflows", Modifier.height(56.dp))
                    }
                }
            }
        }

        compose.waitUntil(5_000) { snackbar.currentSnackbarData != null }
        compose.runOnIdle { open.value = true }
        val firstBounds =
            compose
                .onNodeWithText("Add photos or files")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        val secondBounds =
            compose.onNodeWithText("Workflows").assertIsDisplayed().getUnclippedBoundsInRoot()
        val noticeBounds =
            compose
                .onNodeWithText("Could not send message.")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertTrue(
            "Feedback $noticeBounds covers short options ($firstBounds, $secondBounds)",
            firstBounds.bottom <= secondBounds.top && secondBounds.bottom <= noticeBounds.top,
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h400dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortChoiceSheetOpeningWithActiveFeedbackDisplaysChoicesClearOfNotice() {
        val snackbar = SnackbarHostState()
        val open = mutableStateOf(false)
        val options = listOf("Standard", "Vivid")
        compose.setContent {
            val scope = rememberCoroutineScope()
            SideEffect {
                if (snackbar.currentSnackbarData == null) {
                    scope.launch { snackbar.showFeedbackFailure("Could not save image model.") }
                }
            }
            OkouTheme(false) {
                if (open.value) {
                    SettingsChoiceSheet(
                        title = "Image model",
                        dismiss = {},
                        options = options,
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
        }

        compose.waitUntil(5_000) { snackbar.currentSnackbarData != null }
        compose.runOnIdle { open.value = true }
        compose.onNodeWithTag("compact-panel-top-app-bar").assertIsDisplayed()
        val firstBounds =
            compose.onNodeWithText("Standard").assertIsDisplayed().getUnclippedBoundsInRoot()
        val secondBounds =
            compose.onNodeWithText("Vivid").assertIsDisplayed().getUnclippedBoundsInRoot()
        val noticeBounds =
            compose
                .onNodeWithText("Could not save image model.")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertTrue(
            "Feedback $noticeBounds covers choice rows ($firstBounds, $secondBounds)",
            firstBounds.bottom <= secondBounds.top && secondBounds.bottom <= noticeBounds.top,
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun returningFromShorterSubpageWithActiveFeedbackDisplaysOptionsClearOfNotice() {
        val snackbar = SnackbarHostState()
        val showingConnectors = mutableStateOf(false)
        lateinit var triggerNotice: () -> Unit
        compose.setContent {
            val scope = rememberCoroutineScope()
            SideEffect {
                triggerNotice = {
                    scope.launch { snackbar.showFeedbackFailure("Could not send message.") }
                }
            }
            OkouTheme(false) {
                SettingsSheet(
                    title = if (showingConnectors.value) "Connectors" else "Chat options",
                    onDismiss = {},
                    pinActions = true,
                    onBack =
                        if (showingConnectors.value) ({ showingConnectors.value = false })
                        else null,
                    feedback =
                        snackbar
                            .takeUnless { showingConnectors.value }
                            ?.let {
                                SettingsSheetFeedback(it, manageTimeout = false)
                            },
                ) {
                    if (showingConnectors.value) {
                        Text("Google Calendar", Modifier.height(72.dp))
                    } else {
                        Text("Add photos", Modifier.height(56.dp))
                        Text("Add files", Modifier.height(56.dp))
                        Text("Workflows", Modifier.height(56.dp))
                        Text("Connectors", Modifier.height(56.dp))
                    }
                }
            }
        }

        compose.onNodeWithText("Connectors").assertIsDisplayed()
        compose.runOnIdle { showingConnectors.value = true }
        compose.onNodeWithText("Google Calendar").assertIsDisplayed()
        compose.runOnIdle { triggerNotice() }
        compose.waitUntil(5_000) { snackbar.currentSnackbarData != null }
        compose.runOnIdle { showingConnectors.value = false }

        val lastOptionBounds =
            compose.onNodeWithText("Connectors").assertIsDisplayed().getUnclippedBoundsInRoot()
        val noticeBounds =
            compose
                .onNodeWithText("Could not send message.")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertTrue(
            "Feedback $noticeBounds covers restored options ($lastOptionBounds)",
            lastOptionBounds.bottom <= noticeBounds.top,
        )
    }

    @Test
    fun wideCenteredModalSeparatesOutsideDismissAndEscapeFromSystemBack() {
        val open = mutableStateOf(true)
        val subpage = mutableStateOf(true)
        var backCalls = 0
        var dismissCalls = 0
        lateinit var window: Window
        compose.setContent {
            OkouTheme(false) {
                if (open.value) {
                    SettingsModal(
                        onDismiss = {
                            dismissCalls++
                            open.value = false
                        },
                        onBack =
                            if (subpage.value) {
                                {
                                    backCalls++
                                    subpage.value = false
                                }
                            } else null,
                    ) { centered ->
                        check(centered)
                        val dialogWindow = (LocalView.current.parent as DialogWindowProvider).window
                        SideEffect { window = dialogWindow }
                        Text(
                            if (subpage.value) "Subpage" else "Parent",
                            Modifier.height(96.dp).testTag("modal-content"),
                        )
                    }
                }
            }
        }

        val initialDialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }
        compose.onNodeWithText("Subpage").assertIsDisplayed()
        compose.runOnIdle {
            (initialDialog as ComponentDialog).onBackPressedDispatcher.onBackPressed()
        }
        compose.onNodeWithText("Parent").assertIsDisplayed()
        assertEquals(1, backCalls)
        assertEquals(0, dismissCalls)
        compose.runOnIdle { assertSame(initialDialog, ShadowDialog.getLatestDialog()) }

        // Re-enter subpage and verify outside tap invokes onDismiss rather than onBack.
        compose.runOnIdle { subpage.value = true }
        compose.onNodeWithText("Subpage").assertIsDisplayed()
        compose.runOnIdle {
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
        compose.onNodeWithTag("modal-content").assertDoesNotExist()
        assertEquals(1, backCalls)
        assertEquals(1, dismissCalls)

        // Re-open on subpage and verify hardware Escape invokes onDismiss rather than onBack.
        compose.runOnIdle {
            subpage.value = true
            open.value = true
        }
        compose.onNodeWithText("Subpage").assertIsDisplayed()
        compose.runOnIdle {
            val dialog = ShadowDialog.getLatestDialog()
            val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE)
            val up = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE)
            dialog.dispatchKeyEvent(down)
            dialog.dispatchKeyEvent(up)
        }
        compose.onNodeWithTag("modal-content").assertDoesNotExist()
        assertEquals(1, backCalls)
        assertEquals(2, dismissCalls)
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h320dp")
    fun compactFullScreenModalRoutesSystemBackToOnBackWithoutDismissing() {
        val open = mutableStateOf(true)
        val subpage = mutableStateOf(true)
        var backCalls = 0
        var dismissCalls = 0
        compose.setContent {
            OkouTheme(false) {
                if (open.value) {
                    SettingsModal(
                        onDismiss = {
                            dismissCalls++
                            open.value = false
                        },
                        fullScreen = true,
                        onBack =
                            if (subpage.value) {
                                {
                                    backCalls++
                                    subpage.value = false
                                }
                            } else null,
                    ) {
                        Text(
                            if (subpage.value) "Subpage" else "Parent",
                            Modifier.height(96.dp).testTag("modal-content"),
                        )
                    }
                }
            }
        }

        val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }
        compose.onNodeWithText("Subpage").assertIsDisplayed()
        compose.runOnIdle { (dialog as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("Parent").assertIsDisplayed()
        assertEquals(1, backCalls)
        assertEquals(0, dismissCalls)
        compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()) }

        // System Back on the root page dismisses the full-screen modal.
        compose.runOnIdle { (dialog as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("modal-content").assertDoesNotExist()
        assertEquals(1, backCalls)
        assertEquals(1, dismissCalls)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun phoneModalBottomSheetSeparatesEscapeFromSystemBackAndRespectsGuards() {
        val open = mutableStateOf(true)
        val subpage = mutableStateOf(true)
        val dismissible = mutableStateOf(false)
        val allowConfirm = mutableStateOf(false)
        val childConsumesEscape = mutableStateOf(true)
        var backCalls = 0
        var dismissCalls = 0
        var confirmCalls = 0
        val keyboardInput =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) = inputMode == this.inputMode
            }
        compose.setContent {
            OkouTheme(false) {
                CompositionLocalProvider(LocalInputModeManager provides keyboardInput) {
                    if (open.value) {
                        SettingsModal(
                            onDismiss = {
                                dismissCalls++
                                open.value = false
                            },
                            dismissible = dismissible.value,
                            confirmDismiss = {
                                confirmCalls++
                                allowConfirm.value
                            },
                            onBack =
                                if (subpage.value) {
                                    {
                                        backCalls++
                                        subpage.value = false
                                    }
                                } else null,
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
                                Text(if (subpage.value) "Subpage" else "Parent")
                            }
                        }
                    }
                }
            }
        }

        val target = compose.onNodeWithTag("sheet-focus")
        target.assertIsDisplayed().performSemanticsAction(SemanticsActions.RequestFocus)
        target.assertIsFocused()

        // Escape does not dismiss when dismissible is false.
        target.performKeyInput { pressKey(Key.Escape) }
        target.assertIsDisplayed()
        assertEquals(0, dismissCalls)
        assertEquals(0, confirmCalls)

        // A child consuming KeyDown prevents the sheet from dismissing on the matching KeyUp.
        compose.runOnIdle {
            dismissible.value = true
            allowConfirm.value = true
            childConsumesEscape.value = true
        }
        target.performKeyInput { pressKey(Key.Escape) }
        target.assertIsDisplayed()
        assertEquals(0, dismissCalls)

        // An orphaned KeyUp without KeyDown does not dismiss.
        compose.runOnIdle {
            ShadowDialog.getLatestDialog()
                .dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE))
        }
        target.assertIsDisplayed()
        assertEquals(0, dismissCalls)

        // confirmDismiss can veto Escape dismissal.
        compose.runOnIdle { allowConfirm.value = false }
        target.performKeyInput { pressKey(Key.Escape) }
        target.assertIsDisplayed()
        assertEquals(1, confirmCalls)
        assertEquals(0, dismissCalls)

        // Escape from a subpage dismisses directly without calling onBack.
        compose.runOnIdle { allowConfirm.value = true }
        target.performKeyInput { pressKey(Key.Escape) }
        target.assertDoesNotExist()
        assertEquals(2, confirmCalls)
        assertEquals(0, backCalls)
        assertEquals(1, dismissCalls)

        // Re-open on a subpage and verify hardware Escape dispatched to the dialog also dismisses.
        compose.runOnIdle {
            subpage.value = true
            open.value = true
        }
        target.assertIsDisplayed().performSemanticsAction(SemanticsActions.RequestFocus)
        target.assertIsFocused()
        compose.runOnIdle {
            val dialog = ShadowDialog.getLatestDialog()
            dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE))
            dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE))
        }
        target.assertDoesNotExist()
        assertEquals(3, confirmCalls)
        assertEquals(0, backCalls)
        assertEquals(2, dismissCalls)
    }
}
