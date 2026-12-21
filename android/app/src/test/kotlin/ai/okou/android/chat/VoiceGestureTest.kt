package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalPlatformAnimationScale
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.resolvePalette
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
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
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h568dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoiceGestureTest {
    private val scale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = scale.floatValue
        }
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))

    private var recording by mutableStateOf<VoiceCapture?>(null)
    private var hasDraft by mutableStateOf(false)
    private val requests = mutableListOf<Boolean>()
    private var hides = 0
    private var inset by mutableIntStateOf(0)
    private val keyboard =
        object : SoftwareKeyboardController {
            override fun show() = error("The action button should never reopen the keyboard")

            override fun hide() {
                hides++
            }
        }

    private fun str(id: Int) = compose.activity.getString(id)

    private fun text(id: Int) = compose.onNodeWithText(str(id))

    private fun desc(id: Int) = compose.onNodeWithContentDescription(str(id))

    private fun tag(name: String, unmerged: Boolean = false) = compose.onNodeWithTag(name, unmerged)

    private fun popup() = compose.onNode(isPopup())

    private fun <T> onIdle(block: () -> T) = compose.runOnIdle(block)

    private fun advance(ms: Long) = compose.mainClock.advanceTimeBy(ms)

    private fun shown(vararg ids: Int) = ids.forEach { text(it).assertIsDisplayed() }

    private fun absent(vararg ids: Int) = ids.forEach { text(it).assertDoesNotExist() }

    private fun setThemedContent(dark: Boolean = false, content: @Composable () -> Unit) =
        compose.setContent {
            OkouTheme(dark, content = content)
        }

    private fun withManualClock(block: () -> Unit) {
        compose.mainClock.autoAdvance = false
        try {
            block()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun assertHoldState(
        action: VoiceAction? = null,
        expectedRequests: List<Boolean>? = null,
        expectedHides: Int? = null,
    ) = onIdle {
        if (action != null) assertEquals(action, recording?.recorder?.requestedAction)
        if (expectedRequests != null) assertEquals(expectedRequests, requests)
        if (expectedHides != null) assertEquals(expectedHides, hides)
    }

    private fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()

    private fun SemanticsNodeInteraction.touchDown() = performTouchInput { down(center) }

    private fun SemanticsNodeInteraction.touchUp() = performTouchInput { up() }

    private fun SemanticsNodeInteraction.slide(delta: Offset, release: Boolean = false) {
        performTouchInput {
            moveTo(center + delta)
            if (release) up()
        }
    }

    private fun SemanticsNodeInteraction.dragBy(dxDp: Int, dyDp: Int, release: Boolean = false) =
        performTouchInput {
            moveTo(center + Offset(dxDp.dp.toPx(), dyDp.dp.toPx()))
            if (release) up()
        }

    private fun assertCenterNear(node: SemanticsNodeInteraction, expected: Offset) =
        assertTrue((node.screenCenter() - expected).getDistance() <= 1f)

    private fun Color.closeTo(other: Color): Boolean {
        val tol = 2f / 255f
        return abs(red - other.red) <= tol &&
            abs(green - other.green) <= tol &&
            abs(blue - other.blue) <= tol
    }

    private fun mountMic(
        accepted: Boolean = true,
        mode: VoiceMode = VoiceMode.Message,
    ): SemanticsNodeInteraction {
        val request: (Boolean) -> Unit = { hold ->
            requests += hold
            if (accepted) recording = VoiceCapture(hold, mode)
        }
        setThemedContent {
            CompositionLocalProvider(
                LocalSoftwareKeyboardController provides keyboard,
                LocalPlatformAnimationScale provides scale,
            ) {
                Box(Modifier.fillMaxSize().padding(bottom = inset.dp), Alignment.BottomEnd) {
                    ComposerActionButton(
                        capture = { recording },
                        request = if (hasDraft) null else request,
                        enabled = true,
                        onSend = { error("Unexpected Send") },
                    )
                }
            }
        }
        return desc(R.string.voice_record)
    }

    private fun holdMic(
        accepted: Boolean = true,
        mode: VoiceMode = VoiceMode.Message,
    ): SemanticsNodeInteraction {
        val mic = mountMic(accepted, mode)
        mic.touchDown()
        advance(1000)
        assertHoldState(expectedRequests = listOf(true), expectedHides = if (accepted) 1 else 0)
        return mic
    }

    private fun SemanticsNodeInteraction.screenCenter(): Offset {
        val node = fetchSemanticsNode()
        return onIdle {
            node.layoutInfo.coordinates.localToScreen(
                Offset(node.size.width / 2f, node.size.height / 2f),
            )
        }
    }

    @Test
    fun revealClipsRecordingAndOpaqueFillToTheSameGrowingCircle() {
        var progress by mutableFloatStateOf(0f)
        val colors =
            lightColorScheme(
                primary = Color.Black,
                primaryContainer = Color.Gray,
                surface = Color.White,
            )
        compose.setContent {
            val center = with(LocalDensity.current) { 160.dp.toPx() }
            Box(
                Modifier.size(200.dp).testTag("surface").background(Color.Red).voiceReveal(
                    Offset(center, center),
                    colors,
                ) {
                    progress
                },
                Alignment.Center,
            ) {
                Box(Modifier.fillMaxWidth().height(16.dp).background(Color.Blue))
            }
        }
        fun frame(value: Float): PixelMap {
            onIdle { progress = value }
            return tag("surface").captureToImage().toPixelMap()
        }
        fun PixelMap.at(x: Int, y: Int) = this[x * width / 200, y * height / 200]

        val start = frame(0f)
        assertEquals(Color.Black, start.at(142, 160))
        assertEquals(Color.Red, start.at(137, 160))
        val midway = frame(.5f)
        assertEquals(Color.Blue, midway.at(160, 100))
        assertEquals(Color.Red, midway.at(20, 100))
        assertEquals(Color.Red, midway.at(65, 65))
        val fill = midway.at(160, 160)
        assertTrue(fill.green in 0.1f..0.9f)
        assertEquals(fill.green, fill.red, .01f)
        assertTrue(frame(.9f).at(160, 160).green > fill.green)
        val end = frame(1f)
        assertEquals(Color.White, end.at(1, 1))
        assertEquals(Color.Blue, end.at(20, 100))
    }

    @Test
    fun releasingDuringRevealStartsExitBeforeTheRecorderFinishes() {
        val mic = mountMic()
        withManualClock {
            mic.touchDown()
            val hint = str(R.string.voice_release_draft)
            compose.mainClock.advanceTimeUntil(1000) {
                compose.onAllNodesWithText(hint).fetchSemanticsNodes().isNotEmpty()
            }
            advance(128)
            assertHoldState(expectedHides = 0)
            // Leave the recording in place to simulate the audio worker still finalizing it.
            mic.touchUp()
            advance(64)
            popup().assertExists()
            assertHoldState(VoiceAction.Draft, expectedHides = 1)
            advance(160)
            popup().assertDoesNotExist()
            // A second long press must not resurrect the previous recording.
            mic.touchDown()
            advance(1000)
            popup().assertDoesNotExist()
            mic.touchUp()
            assertHoldState(expectedRequests = listOf(true), expectedHides = 1)
        }
    }

    @Test
    fun permissionRequestWithoutCaptureDoesNotHideKeyboardOrStartInlineRecording() {
        holdMic(accepted = false).touchUp()
        assertHoldState(expectedRequests = listOf(true), expectedHides = 0)
    }

    @Test
    fun finishedHoldStaysDismissedWhenAnimationsAreReenabled() {
        scale.floatValue = 0f
        val mic = holdMic()
        val overlay = popup()
        overlay.assertIsDisplayed()
        mic.touchUp()
        overlay.assertDoesNotExist()
        withManualClock {
            onIdle { scale.floatValue = 1f }
            // Sample inside the exit fade so a replay cannot finish before the assertion.
            advance(80)
            overlay.assertDoesNotExist()
        }
    }

    @Test
    fun popupMicYieldsWhenSendMovesAfterTheDraftArrives() {
        inset = 132
        val mic = holdMic()
        val start = mic.bounds()
        val popupMic = tag("voice_overlay_mic", unmerged = true)
        withManualClock {
            mic.touchUp()
            onIdle {
                recording = null
                hasDraft = true
            }
            advance(32)
            val send = desc(UiR.string.composer_send)
            assertEquals(start, send.bounds())
            popupMic.assertExists()

            // Move the new button while the old popup is still fading out.
            onIdle { inset = 0 }
            advance(64)
            assertEquals(start.top + 132.dp, send.bounds().top)
            popup().assertExists()
            popupMic.assertDoesNotExist()
        }
    }

    @Test
    fun targetsStayAtTheOriginalMicAsTheKeyboardRetracts() {
        inset = 132
        val mic = holdMic()
        val start = mic.bounds()
        val popupMic = tag("voice_overlay_mic")
        val anchor = popupMic.bounds()
        val toTextNode = text(R.string.voice_text)
        val textCenter = toTextNode.screenCenter()
        val targets = onIdle { checkNotNull(recording?.targets) }
        onIdle { inset = 0 }
        assertEquals(start.top + 132.dp, mic.bounds().top)
        assertEquals(anchor, popupMic.bounds())
        assertEquals(textCenter, toTextNode.screenCenter())
        onIdle { assertEquals(targets, recording?.targets) }
        // The button dropped 132dp while the finger stayed at its original screen position.
        mic.dragBy(0, -132)
        onIdle { assertEquals(VoiceAction.Draft, recording?.action) }
        mic.slide(textCenter - mic.screenCenter(), release = true)
        assertHoldState(VoiceAction.Text, expectedHides = 1)
    }

    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w320dp-h568dp")
    fun rtlHoldKeepsTheMicAndSlideTargetsAtTheirScreenPositions() {
        inset = 132
        val mic = holdMic()
        val origin = mic.screenCenter()
        val popupMic = tag("voice_overlay_mic")
        assertEquals(LayoutDirection.Rtl, popupMic.fetchSemanticsNode().layoutInfo.layoutDirection)
        assertCenterNear(popupMic, origin)

        // Drive the gesture from the rendered labels, independently of the hit-test model.
        val textCenter = text(R.string.voice_text).screenCenter()
        val sendCenter = text(UiR.string.composer_send).screenCenter()
        shown(R.string.voice_recording)
        assertTrue(textCenter.x > origin.x)
        assertTrue(sendCenter.x > origin.x)
        assertTrue(textCenter.y > origin.y)
        assertTrue(sendCenter.y < origin.y)
        mic.slide(textCenter - origin)
        shown(R.string.voice_release_text)
        mic.slide(sendCenter - origin, release = true)
        assertHoldState(VoiceAction.Send)
    }

    @Test
    fun changingDirectionBeforeHoldUsesTheNewMicPosition() {
        val mic = mountMic()
        val oldCenter = mic.screenCenter()
        onIdle {
            compose.activity
                .requireViewById<android.view.View>(android.R.id.content)
                .layoutDirection = android.view.View.LAYOUT_DIRECTION_RTL
            inset = 196
        }
        val origin = mic.screenCenter()
        assertTrue(origin.x < oldCenter.x)
        assertTrue(origin.y < oldCenter.y)
        mic.touchDown()
        advance(1000)
        assertCenterNear(tag("voice_overlay_mic"), origin)
        assertTrue(text(UiR.string.composer_send).screenCenter().x > origin.x)
        mic.touchUp()
        assertHoldState(VoiceAction.Draft)
    }

    @Test
    fun firstOverlayPlacementPicksUpTheNewButtonCenterBeforeFreezingIt() {
        val capture = VoiceCapture(holding = true)
        val density = compose.density.density
        val left = Offset(40f, 345f) * density
        var center by mutableStateOf(Offset(280f, 345f) * density)
        val hold = VoiceHold(capture, keyboard) { center }

        // A direction change can finish layout between long-press acceptance and popup placement.
        center = left
        setThemedContent { VoiceOverlay(hold) }
        val mic = tag("voice_overlay_mic")
        assertCenterNear(mic, left)
        val targets = onIdle { checkNotNull(capture.targets) }
        for (target in listOf(targets.send, targets.text)) {
            assertTrue("Expected target=$target right of $left", target.x > left.x)
            assertTrue(
                "Expected target=$target within ${140f * density}px of $left",
                (target - left).getDistance() < 140f * density,
            )
        }
        onIdle { center = left + Offset(0f, 132f * density) }
        assertCenterNear(mic, left)
        onIdle { assertEquals(targets, capture.targets) }
    }

    @Test
    fun stationaryReleaseAfterKeyboardMovementKeepsDraft() {
        inset = 132
        val mic = holdMic()
        onIdle { inset = 0 }
        mic.touchUp()
        assertHoldState(VoiceAction.Draft)
    }

    @Test
    fun holdTracksBothBubblesAndConsumesReleaseWithoutStartingTapRecording() {
        val mic = holdMic()
        shown(R.string.voice_release_draft)
        mic.dragBy(-132, -28)
        shown(R.string.voice_release_text)
        mic.dragBy(-28, -132, release = true)
        assertHoldState(VoiceAction.Send, expectedRequests = listOf(true))
        onIdle { recording = null }
        mic.performTouchInput {
            down(center)
            up()
        }
        assertHoldState(expectedRequests = listOf(true, false), expectedHides = 1)
        onIdle { assertEquals(false, recording?.holding) }
    }

    @Test
    fun directionReleasesToTextWithoutMessageTargets() {
        val mic = holdMic(mode = VoiceMode.Dictation)
        shown(R.string.voice_release_text)
        absent(R.string.voice_text, UiR.string.composer_send)
        mic.touchUp()
        assertHoldState(VoiceAction.Text)
    }

    @Test
    fun pendingMessageKeepsToTextAndDisarmsTheSendArea() {
        val mic = holdMic(mode = VoiceMode.Draft)
        absent(UiR.string.composer_send)
        mic.dragBy(-132, -28)
        shown(R.string.voice_release_text)
        mic.dragBy(-28, -132, release = true)
        assertHoldState(VoiceAction.Draft)
    }

    @Test
    fun secondPointerDisarmsTheHighlightedSendTarget() {
        val mic = holdMic()
        mic.dragBy(-28, -132)
        shown(R.string.voice_release_send)
        mic.performTouchInput {
            down(1, center)
            up(1)
            up(0)
        }
        assertHoldState(VoiceAction.Draft, expectedRequests = listOf(true))
    }

    @Test
    fun glyphsReverseInPlaceWithOnlyTheCurrentActionLiveAndSnapAtZeroScale() {
        var empty by mutableStateOf(true)
        var sends = 0
        val request: (Boolean) -> Unit = { requests += it }
        setThemedContent {
            CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                ComposerActionButton(
                    { null },
                    if (empty) request else null,
                    true,
                    onSend = { sends++ },
                )
            }
        }
        val micLabel = str(R.string.voice_record)
        val sendLabel = str(UiR.string.composer_send)
        val mic = desc(R.string.voice_record)
        val send = desc(UiR.string.composer_send)
        val bounds = mic.bounds()
        fun frame(node: SemanticsNodeInteraction) = node.captureToImage().asAndroidBitmap()
        val original = frame(mic)
        fun switch(toMic: Boolean) {
            onIdle { empty = toMic }
            // The state write can precede the composition frame. Sample from the label change.
            val label = if (toMic) micLabel else sendLabel
            compose.mainClock.advanceTimeUntil(96) {
                compose.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty()
            }
            (if (toMic) send else mic).assertDoesNotExist()
            assertEquals(bounds, (if (toMic) mic else send).bounds())
        }
        withManualClock {
            switch(false)
            advance(80)
            val midway = frame(send)
            assertFalse(original.sameAs(midway))
            send.performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            switch(true)
            assertFalse(original.sameAs(frame(mic)))
            advance(250)
            assertTrue(original.sameAs(frame(mic)))
            mic.performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            onIdle {
                assertEquals(1, sends)
                assertEquals(listOf(false), requests)
                scale.floatValue = 0f
            }
            switch(false)
            val arrow = frame(send)
            assertFalse(original.sameAs(arrow))
            assertFalse(midway.sameAs(arrow))
            switch(true)
            assertTrue(original.sameAs(frame(mic)))
        }
    }

    @Test
    fun bothTimerSizesKeepTabularDigitsAndTheSameWidthAcrossSeconds() {
        var elapsed by mutableIntStateOf(0)
        setThemedContent {
            Column {
                VoiceTimer(elapsed)
                VoiceTimer(elapsed, large = true)
            }
        }
        fun widths(seconds: Int): List<Int> {
            onIdle { elapsed = seconds }
            val timers =
                compose.onAllNodesWithText(
                    compose.activity.getString(R.string.voice_time, seconds, VoiceCaptureSeconds),
                )
            return List(2) { index ->
                val layouts = mutableListOf<TextLayoutResult>()
                timers[index].assertIsDisplayed().performSemanticsAction(
                    SemanticsActions.GetTextLayoutResult,
                ) {
                    assertTrue(it(layouts))
                }
                val layout = layouts.single()
                val label = "seconds=$seconds index=$index"
                assertEquals(label, "tnum", layout.layoutInput.style.fontFeatureSettings)
                assertEquals(label, false, layout.hasVisualOverflow)
                layout.size.width
            }
        }
        val start = widths(0)
        for (seconds in listOf(11, 59, 60)) assertEquals("seconds=$seconds", start, widths(seconds))
    }

    @Test
    fun narrowWindowWithLargeTextKeepsBothTargetsAndStableTimer() {
        val capture = VoiceCapture(holding = true).apply { seconds = 8 }
        val density = compose.density.density
        val hold = VoiceHold(capture, keyboard) { Offset(280f * density, 480f * density) }
        setThemedContent(dark = true) {
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 2f)) {
                Box(Modifier.fillMaxSize()) { VoiceOverlay(hold) }
            }
        }
        shown(R.string.voice_text, UiR.string.composer_send, R.string.voice_release_draft)
        compose.onNodeWithText("08 / 60 s").assertIsDisplayed()
        val targets = onIdle { checkNotNull(capture.targets) }
        onIdle {
            capture.seconds = 59
            capture.action = targets.hit(targets.send)
        }
        shown(R.string.voice_release_send)
        compose.onNodeWithText("59 / 60 s").assertIsDisplayed()
        onIdle {
            assertEquals(targets, capture.targets)
            capture.action = targets.hit(targets.text)
        }
        shown(R.string.voice_release_text)
    }

    @Test
    fun disabledActionButtonUsesMaterialDefaultDisabledColors() {
        var expectedContainer = Color.Unspecified
        var surfaceVariant = Color.Unspecified
        setThemedContent {
            val colors = MaterialTheme.colorScheme
            expectedContainer =
                IconButtonDefaults.filledIconButtonColors()
                    .disabledContainerColor
                    .compositeOver(colors.surface)
            surfaceVariant = colors.surfaceVariant
            Box(Modifier.background(colors.surface)) {
                ComposerActionButton({ null }, null, enabled = false, onSend = {})
            }
        }
        val pixels = desc(UiR.string.composer_send).captureToImage().toPixelMap()
        val actual = pixels[pixels.width / 2, with(compose.density) { 8.dp.roundToPx() }]
        assertTrue(
            "Expected M3 default disabled container $expectedContainer, saw $actual",
            actual.closeTo(expectedContainer),
        )
        assertFalse(
            "Disabled action button must not use surfaceVariant ($surfaceVariant)",
            actual.closeTo(surfaceVariant),
        )
    }

    @Test
    fun voiceOverlayDismissesImmediatelyWhenDestinationLeavesResumed() {
        val density = compose.density.density
        var interactive by mutableStateOf(true)
        var hold by
            mutableStateOf<VoiceHold?>(
                VoiceHold(VoiceCapture(holding = true), keyboard) {
                    Offset(280f * density, 480f * density)
                },
            )
        setThemedContent {
            CompositionLocalProvider(
                LocalDestinationInteractive provides interactive,
                LocalPlatformAnimationScale provides scale,
            ) {
                Box(Modifier.fillMaxSize()) { VoiceOverlay(hold) }
            }
        }
        val overlay = popup()
        overlay.assertIsDisplayed()
        fun step(ms: Long) {
            compose.waitForIdle()
            advance(ms)
            compose.waitForIdle()
        }
        withManualClock {
            onIdle { interactive = false }
            step(48)
            overlay.assertDoesNotExist()
            onIdle {
                hold = null
                interactive = true
            }
            step(80)
            overlay.assertDoesNotExist()
        }
    }

    @Test
    fun enabledComposerActionButtonDrawsOnPrimaryKeyboardFocusOutline() {
        val keyboardMode =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) = true
            }
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        setThemedContent {
            CompositionLocalProvider(LocalInputModeManager provides keyboardMode) {
                Box(Modifier.background(colors.surface).padding(8.dp)) {
                    ComposerActionButton({ null }, null, enabled = true, onSend = {})
                }
            }
        }
        val button = desc(UiR.string.composer_send)
        val before = button.assertIsDisplayed().captureToImage().toPixelMap()
        button.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val after = button.captureToImage().toPixelMap()
        var added = false
        for (x in 0 until minOf(before.width, after.width)) {
            for (y in 0 until minOf(before.height, after.height)) {
                if (
                    after[x, y].toArgb() == colors.onPrimary.toArgb() &&
                        before[x, y].toArgb() != colors.onPrimary.toArgb()
                ) {
                    added = true
                    break
                }
            }
            if (added) break
        }
        assertTrue(
            "Enabled ComposerActionButton should draw an onPrimary keyboard focus outline",
            added,
        )
    }
}
