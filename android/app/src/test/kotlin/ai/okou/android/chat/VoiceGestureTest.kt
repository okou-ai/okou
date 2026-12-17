package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalPlatformAnimationScale
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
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
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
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
            override fun show() {
                error("The action button should never reopen the keyboard")
            }

            override fun hide() {
                hides++
            }
        }

    private fun mountMic(
        accepted: Boolean = true,
        mode: VoiceMode = VoiceMode.Message,
    ): SemanticsNodeInteraction {
        val request: (Boolean) -> Unit = { hold ->
            requests += hold
            if (accepted) recording = VoiceCapture(hold, mode)
        }
        compose.setContent {
            OkouTheme(false) {
                CompositionLocalProvider(
                    LocalSoftwareKeyboardController provides keyboard,
                    LocalPlatformAnimationScale provides scale,
                ) {
                    Box(
                        Modifier.fillMaxSize().padding(bottom = inset.dp),
                        contentAlignment = Alignment.BottomEnd,
                    ) {
                        ComposerActionButton(
                            capture = { recording },
                            request = if (hasDraft) null else request,
                            enabled = true,
                            onSend = { error("Unexpected Send") },
                        )
                    }
                }
            }
        }
        return compose.onNodeWithContentDescription(
            compose.activity.getString(R.string.voice_record),
        )
    }

    private fun holdMic(
        accepted: Boolean = true,
        mode: VoiceMode = VoiceMode.Message,
    ): SemanticsNodeInteraction {
        val mic = mountMic(accepted, mode)
        mic.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(1000)
        compose.runOnIdle {
            assertEquals(listOf(true), requests)
            assertEquals(if (accepted) 1 else 0, hides)
        }
        return mic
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
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.fillMaxWidth().height(16.dp).background(Color.Blue))
            }
        }
        fun frame(value: Float): PixelMap {
            compose.runOnIdle { progress = value }
            return compose.onNodeWithTag("surface").captureToImage().toPixelMap()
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
        compose.mainClock.autoAdvance = false
        try {
            mic.performTouchInput { down(center) }
            val hint = compose.activity.getString(R.string.voice_release_draft)
            compose.mainClock.advanceTimeUntil(1000) {
                compose.onAllNodesWithText(hint).fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.advanceTimeBy(128)
            compose.runOnIdle { assertEquals(0, hides) }
            // Leave the recording in place to simulate the audio worker still finalizing it.
            mic.performTouchInput { up() }
            compose.mainClock.advanceTimeBy(64)
            compose.onNode(isPopup()).assertExists()
            compose.runOnIdle {
                assertEquals(VoiceAction.Draft, recording?.recorder?.requestedAction)
                assertEquals(1, hides)
            }
            compose.mainClock.advanceTimeBy(160)
            compose.onNode(isPopup()).assertDoesNotExist()
            // A second long press must not resurrect the previous recording.
            mic.performTouchInput { down(center) }
            compose.mainClock.advanceTimeBy(1000)
            compose.onNode(isPopup()).assertDoesNotExist()
            mic.performTouchInput { up() }
            compose.runOnIdle {
                assertEquals(listOf(true), requests)
                assertEquals(1, hides)
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun permissionRequestWithoutCaptureDoesNotHideKeyboardOrStartInlineRecording() {
        holdMic(accepted = false).performTouchInput { up() }
        compose.runOnIdle {
            assertEquals(listOf(true), requests)
            assertEquals(0, hides)
        }
    }

    @Test
    fun finishedHoldStaysDismissedWhenAnimationsAreReenabled() {
        scale.floatValue = 0f
        val mic = holdMic()
        val overlay = compose.onNode(isPopup())
        overlay.assertIsDisplayed()
        mic.performTouchInput { up() }
        overlay.assertDoesNotExist()

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { scale.floatValue = 1f }
            // Sample inside the exit fade so a replay cannot finish before the assertion.
            compose.mainClock.advanceTimeBy(80)
            overlay.assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun popupMicYieldsWhenSendMovesAfterTheDraftArrives() {
        inset = 132
        val mic = holdMic()
        val start = mic.getUnclippedBoundsInRoot()
        val popupMic = compose.onNodeWithTag("voice_overlay_mic", useUnmergedTree = true)
        compose.mainClock.autoAdvance = false
        try {
            mic.performTouchInput { up() }
            compose.runOnIdle {
                recording = null
                hasDraft = true
            }
            compose.mainClock.advanceTimeBy(32)
            val send =
                compose.onNodeWithContentDescription(
                    compose.activity.getString(R.string.composer_send),
                )
            assertEquals(start, send.getUnclippedBoundsInRoot())
            popupMic.assertExists()

            // Move the new button while the old popup is still fading out.
            compose.runOnIdle { inset = 0 }
            compose.mainClock.advanceTimeBy(64)
            assertEquals(start.top + 132.dp, send.getUnclippedBoundsInRoot().top)
            compose.onNode(isPopup()).assertExists()
            popupMic.assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun SemanticsNodeInteraction.screenCenter(): Offset {
        val node = fetchSemanticsNode()
        return compose.runOnIdle {
            node.layoutInfo.coordinates.localToScreen(
                Offset(node.size.width / 2f, node.size.height / 2f),
            )
        }
    }

    @Test
    fun targetsStayAtTheOriginalMicAsTheKeyboardRetracts() {
        inset = 132
        val mic = holdMic()
        val start = mic.getUnclippedBoundsInRoot()
        val popupMic = compose.onNodeWithTag("voice_overlay_mic")
        val anchor = popupMic.getUnclippedBoundsInRoot()
        val text = compose.onNodeWithText(compose.activity.getString(R.string.voice_text))
        val textCenter = text.screenCenter()
        val targets = compose.runOnIdle { checkNotNull(recording?.targets) }
        compose.runOnIdle { inset = 0 }
        assertEquals(start.top + 132.dp, mic.getUnclippedBoundsInRoot().top)
        assertEquals(anchor, popupMic.getUnclippedBoundsInRoot())
        assertEquals(textCenter, text.screenCenter())
        compose.runOnIdle { assertEquals(targets, recording?.targets) }
        mic.performTouchInput {
            // The button dropped 132dp while the finger stayed at its original screen position.
            moveTo(center - Offset(0f, 132.dp.toPx()))
        }
        compose.runOnIdle { assertEquals(VoiceAction.Draft, recording?.action) }
        val toText = textCenter - mic.screenCenter()
        mic.performTouchInput {
            moveTo(center + toText)
            up()
        }
        compose.runOnIdle {
            assertEquals(VoiceAction.Text, recording?.recorder?.requestedAction)
            assertEquals(1, hides)
        }
    }

    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w320dp-h568dp")
    fun rtlHoldKeepsTheMicAndSlideTargetsAtTheirScreenPositions() {
        inset = 132
        val mic = holdMic()
        val origin = mic.screenCenter()
        val popupMic = compose.onNodeWithTag("voice_overlay_mic")
        assertEquals(LayoutDirection.Rtl, popupMic.fetchSemanticsNode().layoutInfo.layoutDirection)
        assertTrue((popupMic.screenCenter() - origin).getDistance() <= 1f)

        // Drive the gesture from the rendered labels, independently of the hit-test model.
        fun label(id: Int) = compose.onNodeWithText(compose.activity.getString(id))
        val text = label(R.string.voice_text).screenCenter()
        val send = label(R.string.composer_send).screenCenter()
        label(R.string.voice_recording).assertIsDisplayed()
        assertTrue(text.x > origin.x && send.x > origin.x)
        assertTrue(text.y > origin.y && send.y < origin.y)
        mic.performTouchInput { moveTo(center + (text - origin)) }
        label(R.string.voice_release_text).assertIsDisplayed()
        mic.performTouchInput {
            moveTo(center + (send - origin))
            up()
        }
        compose.runOnIdle { assertEquals(VoiceAction.Send, recording?.recorder?.requestedAction) }
    }

    @Test
    fun changingDirectionBeforeHoldUsesTheNewMicPosition() {
        val mic = mountMic()
        val oldCenter = mic.screenCenter()
        compose.runOnIdle {
            compose.activity
                .requireViewById<android.view.View>(android.R.id.content)
                .layoutDirection = android.view.View.LAYOUT_DIRECTION_RTL
            inset = 196
        }
        val origin = mic.screenCenter()
        assertTrue(origin.x < oldCenter.x && origin.y < oldCenter.y)
        mic.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(1000)
        val popupMic = compose.onNodeWithTag("voice_overlay_mic")
        assertTrue((popupMic.screenCenter() - origin).getDistance() <= 1f)
        val send = compose.onNodeWithText(compose.activity.getString(R.string.composer_send))
        assertTrue(send.screenCenter().x > origin.x)
        mic.performTouchInput { up() }
        compose.runOnIdle { assertEquals(VoiceAction.Draft, recording?.recorder?.requestedAction) }
    }

    @Test
    fun firstOverlayPlacementPicksUpTheNewButtonCenterBeforeFreezingIt() {
        val capture = VoiceCapture(holding = true)
        val density = compose.density.density
        val right = Offset(280f, 345f) * density
        val left = Offset(40f, 345f) * density
        var center by mutableStateOf(right)
        val hold = VoiceHold(capture, keyboard) { center }

        // A direction change can finish layout between long-press acceptance and popup placement.
        center = left
        compose.setContent { OkouTheme(false) { VoiceOverlay(hold) } }
        val mic = compose.onNodeWithTag("voice_overlay_mic")
        assertTrue((mic.screenCenter() - left).getDistance() <= 1f)
        val targets = compose.runOnIdle { checkNotNull(capture.targets) }
        for (target in listOf(targets.send, targets.text)) {
            assertTrue(target.x > left.x && (target - left).getDistance() < 140f * density)
        }

        compose.runOnIdle { center = left + Offset(0f, 132f * density) }
        assertTrue((mic.screenCenter() - left).getDistance() <= 1f)
        compose.runOnIdle { assertEquals(targets, capture.targets) }
    }

    @Test
    fun stationaryReleaseAfterKeyboardMovementKeepsDraft() {
        inset = 132
        val mic = holdMic()
        compose.runOnIdle { inset = 0 }
        mic.performTouchInput { up() }
        compose.runOnIdle { assertEquals(VoiceAction.Draft, recording?.recorder?.requestedAction) }
    }

    @Test
    fun holdTracksBothBubblesAndConsumesReleaseWithoutStartingTapRecording() {
        val mic = holdMic()
        compose
            .onNodeWithText(compose.activity.getString(R.string.voice_release_draft))
            .assertIsDisplayed()
        mic.performTouchInput { moveTo(center - Offset(132.dp.toPx(), 28.dp.toPx())) }
        compose
            .onNodeWithText(compose.activity.getString(R.string.voice_release_text))
            .assertIsDisplayed()
        mic.performTouchInput {
            moveTo(center - Offset(28.dp.toPx(), 132.dp.toPx()))
            up()
        }
        compose.runOnIdle {
            assertEquals(listOf(true), requests)
            assertEquals(VoiceAction.Send, recording?.recorder?.requestedAction)
            recording = null
        }
        mic.performTouchInput {
            down(center)
            up()
        }
        compose.runOnIdle {
            assertEquals(listOf(true, false), requests)
            assertEquals(1, hides)
            assertEquals(false, recording?.holding)
        }
    }

    @Test
    fun directionReleasesToTextWithoutMessageTargets() {
        val mic = holdMic(mode = VoiceMode.Dictation)
        compose
            .onNodeWithText(compose.activity.getString(R.string.voice_release_text))
            .assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.voice_text)).assertDoesNotExist()
        compose
            .onNodeWithText(compose.activity.getString(R.string.composer_send))
            .assertDoesNotExist()
        mic.performTouchInput { up() }
        compose.runOnIdle { assertEquals(VoiceAction.Text, recording?.recorder?.requestedAction) }
    }

    @Test
    fun pendingMessageKeepsToTextAndDisarmsTheSendArea() {
        val mic = holdMic(mode = VoiceMode.Draft)
        compose
            .onNodeWithText(compose.activity.getString(R.string.composer_send))
            .assertDoesNotExist()
        mic.performTouchInput { moveTo(center - Offset(132.dp.toPx(), 28.dp.toPx())) }
        compose
            .onNodeWithText(compose.activity.getString(R.string.voice_release_text))
            .assertIsDisplayed()
        mic.performTouchInput {
            moveTo(center - Offset(28.dp.toPx(), 132.dp.toPx()))
            up()
        }
        compose.runOnIdle { assertEquals(VoiceAction.Draft, recording?.recorder?.requestedAction) }
    }

    @Test
    fun secondPointerDisarmsTheHighlightedSendTarget() {
        val mic = holdMic()
        mic.performTouchInput { moveTo(center - Offset(28.dp.toPx(), 132.dp.toPx())) }
        compose
            .onNodeWithText(compose.activity.getString(R.string.voice_release_send))
            .assertIsDisplayed()
        mic.performTouchInput {
            down(1, center)
            up(1)
            up(0)
        }
        compose.runOnIdle {
            assertEquals(VoiceAction.Draft, recording?.recorder?.requestedAction)
            assertEquals(listOf(true), requests)
        }
    }

    @Test
    fun glyphsReverseInPlaceWithOnlyTheCurrentActionLiveAndSnapAtZeroScale() {
        var empty by mutableStateOf(true)
        var sends = 0
        val request: (Boolean) -> Unit = { requests += it }
        compose.setContent {
            OkouTheme(false) {
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    ComposerActionButton(
                        capture = { null },
                        request = if (empty) request else null,
                        enabled = true,
                        onSend = { sends++ },
                    )
                }
            }
        }
        val micLabel = compose.activity.getString(R.string.voice_record)
        val sendLabel = compose.activity.getString(R.string.composer_send)
        val mic = compose.onNodeWithContentDescription(micLabel)
        val send = compose.onNodeWithContentDescription(sendLabel)
        val bounds = mic.getUnclippedBoundsInRoot()
        fun frame(node: SemanticsNodeInteraction) = node.captureToImage().asAndroidBitmap()
        val original = frame(mic)
        compose.mainClock.autoAdvance = false
        fun switch(toMic: Boolean) {
            compose.runOnIdle { empty = toMic }
            // The state write can precede the composition frame. Sample from the label change.
            val label = if (toMic) micLabel else sendLabel
            compose.mainClock.advanceTimeUntil(96) {
                compose.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty()
            }
            (if (toMic) send else mic).assertDoesNotExist()
            assertEquals(bounds, (if (toMic) mic else send).getUnclippedBoundsInRoot())
        }
        try {
            switch(false)
            compose.mainClock.advanceTimeBy(80)
            val midway = frame(send)
            assertFalse(original.sameAs(midway))
            send.performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            switch(true)
            assertFalse(original.sameAs(frame(mic)))
            compose.mainClock.advanceTimeBy(250)
            assertTrue(original.sameAs(frame(mic)))
            mic.performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            compose.runOnIdle {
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
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun bothTimerSizesKeepTabularDigitsAndTheSameWidthAcrossSeconds() {
        var elapsed by mutableIntStateOf(0)
        compose.setContent {
            OkouTheme(false) {
                Column {
                    VoiceTimer(elapsed)
                    VoiceTimer(elapsed, large = true)
                }
            }
        }
        fun widths(seconds: Int): List<Int> {
            compose.runOnIdle { elapsed = seconds }
            val label =
                compose.activity.getString(R.string.voice_time, seconds, VoiceCaptureSeconds)
            val timers = compose.onAllNodesWithText(label)
            return List(2) { index ->
                val layouts = mutableListOf<TextLayoutResult>()
                timers[index].assertIsDisplayed().performSemanticsAction(
                    SemanticsActions.GetTextLayoutResult,
                ) {
                    assertTrue(it(layouts))
                }
                val layout = layouts.single()
                assertEquals("tnum", layout.layoutInput.style.fontFeatureSettings)
                assertEquals(false, layout.hasVisualOverflow)
                layout.size.width
            }
        }
        val start = widths(0)
        for (seconds in listOf(11, 59, 60)) assertEquals(start, widths(seconds))
    }

    @Test
    fun narrowWindowWithLargeTextKeepsBothTargetsAndStableTimer() {
        val capture = VoiceCapture(holding = true).apply { seconds = 8 }
        val density = compose.density.density
        val hold = VoiceHold(capture, keyboard) { Offset(280f * density, 480f * density) }
        compose.setContent {
            OkouTheme(true) {
                CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 2f)) {
                    Box(Modifier.fillMaxSize()) {
                        VoiceOverlay(hold)
                    }
                }
            }
        }
        fun shown(id: Int) =
            compose.onNodeWithText(compose.activity.getString(id)).assertIsDisplayed()
        shown(R.string.voice_text)
        shown(R.string.composer_send)
        shown(R.string.voice_release_draft)
        compose.onNodeWithText("08 / 60 s").assertIsDisplayed()
        val targets = compose.runOnIdle { checkNotNull(capture.targets) }
        compose.runOnIdle {
            capture.seconds = 59
            capture.action = targets.hit(targets.send)
        }
        shown(R.string.voice_release_send)
        compose.onNodeWithText("59 / 60 s").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(targets, capture.targets)
            capture.action = targets.hit(targets.text)
        }
        shown(R.string.voice_release_text)
    }

    @Test
    fun disabledActionButtonUsesMaterialDefaultDisabledColors() {
        var expectedContainer = Color.Unspecified
        var surfaceVariant = Color.Unspecified
        compose.setContent {
            OkouTheme(false) {
                val colors = MaterialTheme.colorScheme
                expectedContainer =
                    IconButtonDefaults.filledIconButtonColors()
                        .disabledContainerColor
                        .compositeOver(colors.surface)
                surfaceVariant = colors.surfaceVariant
                Box(Modifier.background(colors.surface)) {
                    ComposerActionButton(
                        capture = { null },
                        request = null,
                        enabled = false,
                        onSend = {},
                    )
                }
            }
        }
        val send =
            compose.onNodeWithContentDescription(
                compose.activity.getString(R.string.composer_send),
            )
        val pixels = send.captureToImage().toPixelMap()
        val actual = pixels[pixels.width / 2, with(compose.density) { 8.dp.roundToPx() }]
        val tolerance = 2f / 255f
        assertTrue(
            "Expected M3 default disabled container $expectedContainer, saw $actual",
            abs(actual.red - expectedContainer.red) <= tolerance &&
                abs(actual.green - expectedContainer.green) <= tolerance &&
                abs(actual.blue - expectedContainer.blue) <= tolerance,
        )
        assertFalse(
            "Disabled action button must not use surfaceVariant ($surfaceVariant)",
            abs(actual.red - surfaceVariant.red) <= tolerance &&
                abs(actual.green - surfaceVariant.green) <= tolerance &&
                abs(actual.blue - surfaceVariant.blue) <= tolerance,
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
        compose.setContent {
            OkouTheme(false) {
                CompositionLocalProvider(
                    LocalDestinationInteractive provides interactive,
                    LocalPlatformAnimationScale provides scale,
                ) {
                    Box(Modifier.fillMaxSize()) { VoiceOverlay(hold) }
                }
            }
        }
        val overlay = compose.onNode(isPopup())
        overlay.assertIsDisplayed()

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { interactive = false }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(48)
            compose.waitForIdle()
            overlay.assertDoesNotExist()

            compose.runOnIdle {
                hold = null
                interactive = true
            }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(80)
            compose.waitForIdle()
            overlay.assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }
}
