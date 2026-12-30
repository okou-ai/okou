package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.ComposerPrimaryRole as PrimaryRole
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.composer.R
import ai.okou.android.runWithManualClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsNodeInteraction as Node
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w320dp-h568dp")
internal class VoiceGestureTest : ComposeRuleFixture {
    private val scale = mutableFloatStateOf(1f)
    @get:Rule
    override val compose =
        createAndroidComposeRule<ComponentActivity>(
            ComposeUiTestConfig(TestMotionDurationScale(scale)),
        )
    private var recording by mutableStateOf<VoiceCapture?>(null)
    private val requests = mutableListOf<Boolean>()
    private var voiceOnly = false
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

    private fun textRes(id: Int) = text(str(id))

    private fun descRes(id: Int) = desc(str(id))

    private fun popup() = node(isPopup())

    private fun shown(vararg ids: Int) = ids.forEach { textRes(it).assertIsDisplayed() }

    private fun absent(vararg ids: Int) = ids.forEach { textRes(it).assertDoesNotExist() }

    private fun assertHoldState(
        action: VoiceAction? = null,
        expectedRequests: List<Boolean>? = null,
        expectedHides: Int? = null,
    ) = onIdle {
        if (action != null) assertEquals(action, recording?.recorder?.requestedAction)
        if (expectedRequests != null) assertEquals(expectedRequests, requests)
        if (expectedHides != null) assertEquals(expectedHides, hides)
    }

    private fun Node.touchDown() = performTouchInput { down(center) }

    private fun Node.touchUp() = performTouchInput { up() }

    private fun Node.dragBy(dxDp: Int, dyDp: Int, release: Boolean = false) = performTouchInput {
        moveTo(center + Offset(dxDp.dp.toPx(), dyDp.dp.toPx()))
        if (release) up()
    }

    private fun mountMic(accepted: Boolean = true, mode: VoiceMode = VoiceMode.Message): Node {
        val request: (Boolean) -> Unit = { hold ->
            requests += hold
            if (accepted) recording = VoiceCapture(hold, mode, MaxVoiceSeconds) { voiceOnly }
        }
        compose.setOkouContent {
            CompositionLocalProvider(
                LocalSoftwareKeyboardController provides keyboard,
                LocalPlatformAnimationScale provides scale,
            ) {
                Box(Modifier.fillMaxSize().padding(bottom = inset.dp), Alignment.BottomEnd) {
                    ComposerMicButton(capture = { recording }, request = request, enabled = true)
                }
            }
        }
        return descRes(R.string.voice_record)
    }

    private fun holdMic(accepted: Boolean = true, mode: VoiceMode = VoiceMode.Message): Node {
        val mic = mountMic(accepted, mode)
        mic.touchDown()
        advance(1000)
        assertHoldState(expectedRequests = listOf(true), expectedHides = if (accepted) 1 else 0)
        return mic
    }

    @Composable
    private fun RecordingTray(
        seconds: Int,
        modifier: Modifier = Modifier,
        saveOnly: Boolean = false,
        onAction: (Int) -> Unit = {},
    ) {
        ComposerVoiceTray(
            VoiceTray.Recording(
                remember { VoiceWaveform() },
                canSend = !saveOnly,
                canTranscribe = !saveOnly,
                live = false,
                seconds = seconds,
                limitSeconds = 130,
            ),
            onDiscard = { onAction(R.string.voice_discard) },
            onSend = { onAction(R.string.voice_send_recording) },
            onText = { onAction(R.string.voice_transcribe) },
            onSaveDraft = { onAction(R.string.voice_save_draft) },
            modifier = modifier,
        )
    }

    @Test
    fun recordingButtonsAcceptSlightMovementAndCancelDragsOutside() {
        val actions = mutableListOf<Int>()
        var saveOnly by mutableStateOf(false)
        compose.setOkouContent {
            OkouComposerSurfaceLayout(
                expansion = { 0f },
                open = false,
                leading = {},
                trailing = {},
                hidesContent = true,
                bottomBarProgress = { 1f },
                bottomBar = { RecordingTray(1, saveOnly = saveOnly) { actions += it } },
            ) {}
        }
        val send = descRes(R.string.voice_send_recording)
        send.touchDown()
        send.dragBy(-100, 0, release = true)
        onIdle { assertTrue(actions.isEmpty()) }
        fun tap(id: Int) {
            descRes(id).performTouchInput {
                down(center)
                moveTo(center + Offset(1f, 0f))
                up()
            }
            onIdle {
                assertEquals(listOf(id), actions)
                actions.clear()
            }
        }
        tap(R.string.voice_send_recording)
        tap(R.string.voice_discard)
        tap(R.string.voice_transcribe)
        onIdle { saveOnly = true }
        tap(R.string.voice_save_draft)
    }

    @Test
    fun fadingTrayBlocksTouchesOnTheEditorBelowTheWaveform() {
        var tapped = false
        compose.setOkouContent {
            OkouComposerSurfaceLayout(
                expansion = { 0f },
                open = false,
                leading = {},
                trailing = {},
                hidesContent = true,
                bottomBarProgress = { 0.5f },
                bottomBar = { RecordingTray(1) },
            ) {
                Box(Modifier.fillMaxWidth().height(48.dp).clickable { tapped = true })
            }
        }
        tag("voice-input-tray").performTouchInput { click(center) }
        onIdle { assertFalse(tapped) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h568dp-mdpi", fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowLargeTextTrayKeepsTargetsInPlaceAndAnnouncesOnlyCountdownThresholds() {
        var seconds by mutableIntStateOf(68)
        var open by mutableStateOf(false)
        compose.setOkouContent {
            OkouComposerSurfaceLayout(
                expansion = { if (open) 1f else 0f },
                open = open,
                modifier = Modifier.width(236.dp).testTag("voice-surface"),
                leading = {},
                trailing = {},
                bottomBarProgress = { 1f },
                hidesContent = !open,
                bottomBar = { RecordingTray(seconds) },
            ) {
                Spacer(Modifier.height(if (open) 80.dp else 48.dp).testTag("voice-editor"))
            }
        }
        fun targets() =
            listOf(R.string.voice_discard, R.string.voice_send_recording, R.string.voice_transcribe)
                .map { descRes(it).assertIsDisplayed().bounds() }
        val initial = targets()
        val timer = tag("voice-timer")
        val timerBounds = timer.bounds()
        assertTrue("Expected the two-line timer, got $timerBounds", timerBounds.height > 48.dp)
        assertTrue(timerBounds.top >= tag("voice-surface").bounds().top)
        timer.assertContentDescriptionEquals("1:08 recorded, 1:02 left")
        assertTrue(initial.first().right <= timerBounds.left)
        assertTrue(timerBounds.right <= initial[1].left)
        for (time in listOf(70, 71, 120, 121)) {
            onIdle { seconds = time }
            assertEquals(initial, targets())
            assertEquals(timerBounds, timer.bounds())
            val semantics = timer.fetchSemanticsNode().config
            assertEquals(time == 70 || time == 120, SemanticsProperties.LiveRegion in semantics)
        }
        timer.assertContentDescriptionEquals("2:01 recorded, 0:09 left")
        onIdle { open = true }
        assertTrue(timer.bounds().top >= tag("voice-editor").bounds().bottom)
    }

    @Test
    @Config(qualifiers = "it-rIT-w320dp-h568dp-mdpi", fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aLongCountdownLabelGetsRoomAboveTheControlsBeforeTheCountdownStarts() {
        var seconds by mutableIntStateOf(68)
        compose.setOkouContent { RecordingTray(seconds, Modifier.width(236.dp)) }
        val timer = tag("voice-timer")
        val send = descRes(R.string.voice_send_recording)
        val before = timer.assertIsDisplayed().bounds()
        val target = send.assertIsDisplayed().bounds()
        assertTrue(before.bottom <= target.top)
        onIdle { seconds = 120 }
        timer.assertContentDescriptionEquals("Registrati 2:00, Restano 0:10")
        // Both frames use the same error color. The visible digits must change as well.
        val ten = timer.captureToImage().asAndroidBitmap()
        onIdle { seconds = 121 }
        assertFalse(ten.sameAs(timer.captureToImage().asAndroidBitmap()))
        assertEquals(before, timer.bounds())
        assertEquals(target, send.bounds())
    }

    @Test
    fun holdShowsTheFinalTenSecondsOfALongRecording() {
        val mic = holdMic()
        onIdle { checkNotNull(recording).seconds = 809 }
        tag("voice-timer").assertContentDescriptionEquals("13:29 recorded, 0:10 left")
        mic.touchUp()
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
        compose.runWithManualClock {
            onIdle { scale.floatValue = 1f }
            // Sample inside the exit fade so a replay cannot finish before the assertion.
            advance(80)
            overlay.assertDoesNotExist()
        }
    }

    @Test
    fun theMicStaysInItsPlaceWhenTheDraftArrives() {
        inset = 132
        val mic = holdMic()
        val start = mic.bounds()
        compose.runWithManualClock {
            mic.touchUp()
            onIdle { recording = null }
            advance(32)
            assertEquals(start, mic.bounds())
            onIdle { inset = 0 }
            advance(400)
            assertEquals(start.top + 132.dp, mic.bounds().top)
            popup().assertDoesNotExist()
        }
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
    fun voiceOnlyLeavesTheSendTargetAndSavesWhenReleasedOverTheFormerTextTarget() {
        voiceOnly = true
        val mic = holdMic()
        shown(UiR.string.composer_send, R.string.voice_release_draft)
        mic.dragBy(-28, -132)
        shown(R.string.voice_release_send)
        mic.dragBy(-132, -28)
        absent(R.string.voice_text, R.string.voice_release_text)
        shown(R.string.voice_release_draft)
        mic.touchUp()
        assertHoldState(VoiceAction.Draft)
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
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun rolesChangeInPlaceWithOnlyTheCurrentActionLiveAndSnapAtZeroScale() {
        var role by mutableStateOf(PrimaryRole.Send)
        val clicks = mutableListOf<PrimaryRole>()
        compose.setOkouContent {
            CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                ComposerPrimaryButton(role, enabled = true, onClick = { clicks += role })
            }
        }
        val button = tag("composer-primary")
        val send = descRes(UiR.string.composer_send)
        val stop = descRes(R.string.controls_stop)
        val bounds = button.bounds()
        fun frame() = button.captureToImage().asAndroidBitmap()
        val arrow = frame()
        compose.runWithManualClock {
            updateAndSettle { role = PrimaryRole.Stop }
            advance(48)
            send.assertDoesNotExist()
            stop.assertIsDisplayed()
            assertEquals(bounds, button.bounds())
            val midway = frame()
            assertFalse(arrow.sameAs(midway))
            advance(300)
            val square = frame()
            assertFalse(midway.sameAs(square))
            stop.performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            onIdle { scale.floatValue = 0f }
            updateAndSettle { role = PrimaryRole.Send }
            advance(32)
            assertTrue(arrow.sameAs(frame()))
            send.performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            assertEquals(listOf(PrimaryRole.Stop, PrimaryRole.Send), clicks)
        }
    }

    @Test
    fun stoppingKeepsTheStopLabelAndSaysWhatItIsDoing() {
        compose.setOkouContent {
            ComposerPrimaryButton(
                PrimaryRole.Stop,
                enabled = false,
                onClick = { error("A pending stop has nothing to press") },
                busy = true,
            )
        }
        descRes(R.string.controls_stop)
            .assertIsNotEnabled()
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    str(R.string.composer_stopping),
                ),
            )
    }
}
