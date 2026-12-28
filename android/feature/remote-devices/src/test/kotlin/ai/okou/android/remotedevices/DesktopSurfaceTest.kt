package ai.okou.android.remotedevices

import android.content.res.Configuration
import android.graphics.Insets
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal class DesktopSurfaceStateTest {
    @Test
    fun aLargerViewportClampsThePanWithoutResettingZoom() {
        val zoom = DesktopZoom()
        zoom.transform(IntSize(200, 100), 2f, pan = Offset(100f, 50f), factor = 2f)
        assertEquals(Offset(100f, 50f), zoom.translation)
        zoom.transform(IntSize(400, 100), 2f)
        assertEquals(Offset(0f, 50f), zoom.translation)
        assertEquals(2f, zoom.scale)
        zoom.fit()
        assertEquals(Offset.Zero, zoom.translation)
        assertEquals(1f, zoom.scale)
    }

    @Test
    fun zoomDoublesAroundThePointerAndThenFitsAgain() {
        val zoom = DesktopZoom()
        zoom.transform(IntSize(200, 100), 2f)
        zoom.toggle(0.75f to 0.5f)
        assertEquals(2f, zoom.scale)
        // The pointer, a quarter of the width right of the centre, stays where it was.
        assertEquals(Offset(-50f, 0f), zoom.translation)
        zoom.toggle(0.5f to 0.5f)
        assertEquals(1f, zoom.scale)
        assertEquals(Offset.Zero, zoom.translation)
    }

    @Test
    fun zoomToolOnlyInvalidatesWhenCrossingFit() {
        val zoom = DesktopZoom()
        val size = IntSize(200, 100)
        val changes = mutableListOf<Boolean>()
        val observer = SnapshotStateObserver { it() }
        val onChange: (DesktopZoom) -> Unit = { changes.add(it.isZoomed) }
        observer.start()
        try {
            // Apply each step separately so frame coalescing cannot hide a redundant update.
            for (factor in listOf(2f, 2f, 0.5f, 0.5f)) {
                observer.observeReads(zoom, onChange) { zoom.isZoomed }
                Snapshot.withMutableSnapshot { zoom.transform(size, 2f, factor = factor) }
            }
            assertEquals(listOf(true, false), changes)
        } finally {
            observer.stop()
        }
    }

    @Test
    fun committedTextPrecedesReturnEvenWhenTheObserverHasNotRun() = runTest {
        val input = DesktopInput(DisplaySpec(320, 180, Avc), true)
        val keys = DesktopKeys(input)
        val wire = WireFixture()
        keys.field.setTextAndPlaceCursorAtEnd("中")
        keys.send(0xff0d)
        keys.flush()
        input.acknowledge()
        repeat(3) { input.writeNext(wire) }
        val expected =
            byteArrayOf(2, 1, 1, 0, 78, 45, 2, 0, 1, 0, 78, 45) +
                byteArrayOf(2, 1, 0, 0, -1, 13, 2, 0, 0, 0, -1, 13, 0)
        assertArrayEquals(expected, wire.sent)
    }

    @Test
    fun rejectedPasteClearsHiddenFieldSkipsTrailingKeyAndAllowsFollowUpInput() = runTest {
        val input = DesktopInput(DisplaySpec(320, 180, Avc), true)
        val keys = DesktopKeys(input)
        val wire = WireFixture()

        keys.field.setTextAndPlaceCursorAtEnd("x".repeat(32_769))
        keys.send(0xff0d)
        assertEquals("\u200b", keys.field.text.toString())
        input.acknowledge()
        input.writeNext(wire)
        assertArrayEquals(byteArrayOf(0), wire.sent)

        keys.field.setTextAndPlaceCursorAtEnd("ok")
        keys.send(0xff0d)
        input.acknowledge()
        repeat(3) { input.writeNext(wire) }
        assertArrayEquals(
            byteArrayOf(0) +
                byteArrayOf(2, 1, 0, 0, 0, 'o'.code.toByte(), 2, 0, 0, 0, 0, 'o'.code.toByte()) +
                byteArrayOf(2, 1, 0, 0, 0, 'k'.code.toByte(), 2, 0, 0, 0, 0, 'k'.code.toByte()) +
                byteArrayOf(2, 1, 0, 0, -1, 13, 2, 0, 0, 0, -1, 13, 0),
            wire.sent,
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-mdpi")
internal class DesktopSurfaceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun moreMenuWorksWithoutATerminalAndKeepsTheLastChoiceAfterUnplug() {
        val session = DesktopSession()
        val targets = session.targets
        val spec = DisplaySpec(320, 180, Avc)
        val output = DesktopInput(spec, false)
        val first = RemoteDisplay(1, 320, 180, true)
        val second = RemoteDisplay(2, 180, 320, false)
        val single = DisplayCatalog(1, 0, 1, 320, 180, listOf(first))
        targets.configure(single, output)
        compose.setOkouContent { ViewerMenu(session) {} }
        val more = compose.onNodeWithContentDescription("More actions")
        more.assertDoesNotExist()
        val both = single.copy(displays = listOf(first, second))
        compose.runOnIdle {
            targets.present(output, spec, single)
            targets.configure(both, output)
        }
        more.performClick()
        compose.onNodeWithText("Privacy screen").assertDoesNotExist()
        compose.onNodeWithText("Displays").performClick()
        compose.onNodeWithText("Display 2\n180 × 320").assertExists()

        // Removing the other monitor closes the picker. Reconnecting it must not reopen it.
        compose.runOnIdle { targets.configure(single, output) }
        compose.onNodeWithText("Displays").assertDoesNotExist()
        val reconnected = second.copy(id = 3)
        compose.runOnIdle {
            targets.configure(single.copy(displays = listOf(first, reconnected)), output)
        }
        compose.onNodeWithText("Display 3\n180 × 320").assertDoesNotExist()
        more.performClick()
        compose.onNodeWithText("Displays").performClick()
        compose.onNodeWithText("Display 1 · Primary\n320 × 180").assertExists()
        // Losing the active display keeps the picker open for explicit recovery.
        compose.runOnIdle {
            targets.configure(DisplayCatalog(2, 0, 0, 0, 0, listOf(reconnected)), output)
        }
        compose.onNodeWithText("Display 3\n180 × 320").performClick()
        runTest {
            val wire = WireFixture()
            output.writeNext(wire)
            assertArrayEquals(byteArrayOf(4, 0, 0, 0, 3), wire.sent)
        }
    }

    @Test
    fun liveResolutionPickerClosesWhenTheActiveDisplayDisconnects() {
        checkPanelAcrossDisplayLoss(
            "Resolution",
            "Changing quality keeps the connection open and returns to view only.",
            live = true,
            staysOpen = false,
        )
    }

    @Test
    fun reconnectResolutionPickerStaysOpenWhenTheActiveDisplayDisconnects() {
        checkPanelAcrossDisplayLoss(
            "Resolution",
            "Changing the capture limit reconnects the desktop. The computer’s display stays the same.",
            live = false,
            staysOpen = true,
        )
    }

    @Test
    fun connectionStatisticsStayOpenWhileVideoIsPaused() {
        checkPanelAcrossDisplayLoss(
            "Connection statistics",
            "Frames per second",
            live = true,
            staysOpen = true,
        )
    }

    private fun checkPanelAcrossDisplayLoss(
        tool: String,
        content: String,
        live: Boolean,
        staysOpen: Boolean,
    ) {
        val session = DesktopSession()
        val targets = session.targets
        val spec = DisplaySpec(320, 180, Avc)
        val sender = DesktopInput(spec, false)
        val other = RemoteDisplay(2, 320, 180, false)
        val first =
            DisplayCatalog(1, 0, 1, 320, 180, listOf(RemoteDisplay(1, 320, 180, true), other))
        targets.configure(first, sender)
        if (live) targets.enablePrivacy()
        targets.present(sender, spec, first)
        compose.setOkouContent { ViewerMenu(session) { error("Unexpected reconnect") } }
        fun openPanel() {
            compose.onNodeWithContentDescription("More actions").performClick()
            compose.onNodeWithText(tool).performClick()
        }
        val panel = compose.onNodeWithText(content)
        openPanel()
        panel.assertExists()

        compose.runOnIdle {
            targets.configure(DisplayCatalog(2, 0, 0, 0, 0, listOf(other)), sender)
        }
        if (staysOpen) panel.assertExists() else panel.assertDoesNotExist()
        compose.runOnIdle {
            targets.select(other.id)
            val next = DisplayCatalog(3, 1, other.id, 320, 180, listOf(other))
            targets.configure(next, sender)
            targets.present(sender, spec, next)
        }
        if (!staysOpen) {
            panel.assertDoesNotExist()
            openPanel()
        }
        panel.assertExists()
    }

    @Test
    fun privacyPanelKeepsConfirmedStateWhileTheMacRestartsCapture() {
        val session = DesktopSession()
        val targets = session.targets
        val spec = DisplaySpec(320, 180, Avc)
        val sender = DesktopInput(spec, false)
        val first = DisplayCatalog(1, 0, 1, 320, 180, listOf(RemoteDisplay(1, 320, 180, true)))
        targets.configure(first, sender)
        targets.enablePrivacy()
        targets.present(sender, spec, first)
        compose.setOkouContent { ViewerMenu(session) { error("Unexpected reconnect") } }
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.onNodeWithText("Privacy screen").performClick()
        val toggle = compose.onNodeWithText("Cover Mac displays")
        val black = compose.onNodeWithText("Black screen")
        toggle.assertIsOff()
        black.performScrollTo().performClick()
        compose.runOnIdle { targets.configure(first.copy(epoch = 2), sender) }
        compose.onNodeWithText("Waiting for the remote Mac…").assertExists()
        toggle.assertIsOff().assertIsNotEnabled()
        black.assertIsNotSelected()
        compose.runOnIdle { targets.receivePrivacy(PrivacyStyle.Black, PrivacyEvent.Applied) }
        black.assertIsSelected()
        toggle.assertIsOn().performScrollTo().performClick()
        compose.runOnIdle { targets.receivePrivacy(PrivacyStyle.Black, PrivacyEvent.Unavailable) }
        toggle.assertIsOn().assertIsEnabled()
        compose.onNodeWithText("Couldn’t change Privacy screen on the remote Mac.").assertExists()
    }

    @Test
    fun localMacLockClosesTheClipboardUntilExplicitlyReopened() = runTest {
        val session = DesktopSession()
        val targets = session.targets
        val spec = DisplaySpec(320, 180, Avc)
        val sender = DesktopInput(spec, true)
        val first = DisplayCatalog(1, 0, 1, 320, 180, listOf(RemoteDisplay(1, 320, 180, true)))
        targets.configure(first, sender)
        targets.enablePrivacy()
        targets.present(sender, spec, first)
        targets.setPrivacy(PrivacyStyle.Black)
        targets.receivePrivacy(PrivacyStyle.Black, PrivacyEvent.Applied)
        val input = checkNotNull(targets.state.value.input)
        val stream = DesktopClipboardTest.Stream()
        backgroundScope.launch { session.clipboard.run(stream, input.control) }
        runStep { stream.frame(11) }
        compose.setOkouContent { ViewerMenu(session) {} }
        fun openClipboard() {
            compose.onNodeWithContentDescription("More actions").performClick()
            compose.onNodeWithText("Clipboard").performClick()
        }
        val send = compose.onNodeWithText("Send to computer")
        openClipboard()
        send.assertIsEnabled()
        runStep { targets.receivePrivacy(PrivacyStyle.Black, PrivacyEvent.LockFailed) }
        send.assertIsEnabled()
        runStep { targets.receivePrivacy(PrivacyStyle.Off, PrivacyEvent.Locked) }
        send.assertDoesNotExist()
        runStep {
            targets.setControl(true)
            stream.frame(11)
        }
        send.assertDoesNotExist()
        openClipboard()
        send.assertIsEnabled()
    }

    @Test
    fun pickerKeepsTheLastRequestCheckedAcrossAnIntermediateReply() {
        val session = DesktopSession()
        val sender = DesktopInput(DisplaySpec(320, 180, Avc), false)
        val displays = listOf(RemoteDisplay(1, 320, 180, true), RemoteDisplay(2, 180, 320, false))
        session.targets.configure(DisplayCatalog(1, 0, 1, 320, 180, displays), sender)
        compose.setOkouContent { ViewerMenu(session) {} }
        fun openPicker() {
            compose.onNodeWithContentDescription("More actions").performClick()
            compose.onNodeWithText("Displays").performClick()
        }
        val first = compose.onNodeWithText("Display 1 · Primary\n320 × 180")
        val second = compose.onNodeWithText("Display 2\n180 × 320")
        openPicker()
        second.performClick()
        openPicker()
        second.assertIsSelected()
        first.performClick()
        compose.runOnIdle {
            session.targets.configure(DisplayCatalog(2, 1, 2, 180, 320, displays), sender)
        }
        openPicker()
        first.assertIsSelected()
    }

    @Test
    fun zoomToolKeepsFitAcrossFullscreenAndResetsForANewDisplay() {
        val session = DesktopSession()
        val targets = session.targets
        val spec = DisplaySpec(320, 180, Avc)
        val sender = DesktopInput(spec, false)
        val displays = listOf(RemoteDisplay(1, 320, 180, true), RemoteDisplay(2, 320, 180, false))
        val first = DisplayCatalog(1, 0, 1, 320, 180, displays)
        targets.configure(first, sender)
        targets.present(sender, spec, first)
        var fullscreen by mutableStateOf(false)
        compose.setOkouContent {
            DesktopViewer(session, fullscreen, { fullscreen = !fullscreen }) { _, _ -> }
        }

        val zoom = compose.onNodeWithText("Zoom")
        val fit = compose.onNodeWithText("Fit")
        zoom.performClick()
        fit.assertIsDisplayed()
        compose.onNodeWithText("Fullscreen").performClick()
        fit.assertDoesNotExist()
        compose.onNodeWithContentDescription("Exit fullscreen").performClick()
        fit.assertIsDisplayed()

        compose.runOnIdle {
            targets.select(2)
            val second = first.copy(epoch = 2, selection = 1, active = 2)
            targets.configure(second, sender)
            targets.present(sender, spec, second)
        }
        zoom.assertIsDisplayed().performClick()
        fit.assertIsDisplayed().performClick()
        zoom.assertIsDisplayed()
    }

    @Test
    fun twoFingerTapRightClicksOnlyOnTheMacTouchpad() {
        val input = DesktopInput(DisplaySpec(200, 200, Avc), pixelScroll = true)
        val mac = mutableStateOf(false)
        compose.setOkouContent { DesktopTouchpad(input, mac.value, Modifier.size(300.dp, 200.dp)) }
        val pad = compose.onNodeWithContentDescription("Trackpad.", substring = true)
        fun twoFingerTap() {
            pad.performTouchInput {
                down(0, center.copy(x = width * 0.25f))
                down(1, center.copy(x = width * 0.75f))
                up(1)
                up(0)
            }
        }
        twoFingerTap()
        runTest { assertArrayEquals(byteArrayOf(), input.touchpadBytes()) }
        compose.runOnIdle { mac.value = true }
        twoFingerTap()
        pad.performTouchInput { click(center) }
        runTest {
            val expected =
                byteArrayOf(3, 4, 0, 100, 0, 100, 3, 0, 0, 100, 0, 100) +
                    byteArrayOf(3, 1, 0, 100, 0, 100, 3, 0, 0, 100, 0, 100)
            assertArrayEquals(expected, input.touchpadBytes())
        }
    }

    @Test
    fun turningTwoFingersAroundTheirCenterDoesNotRightClick() {
        val input = DesktopInput(DisplaySpec(200, 200, Avc), pixelScroll = true)
        compose.setOkouContent { DesktopTouchpad(input, true, Modifier.size(300.dp, 200.dp)) }
        compose.onNodeWithContentDescription("Trackpad.", substring = true).performTouchInput {
            down(0, center - Offset(40f, 0f))
            down(1, center + Offset(40f, 0f))
            updatePointerTo(0, center - Offset(0f, 40f))
            updatePointerTo(1, center + Offset(0f, 40f))
            move()
            up(1)
            up(0)
        }
        runTest { assertArrayEquals(byteArrayOf(), input.touchpadBytes()) }
    }

    @Test
    fun macHoldDragsFromTheCurrentPointerAndReleasesOnLift() {
        val input = DesktopInput(DisplaySpec(200, 200, Avc), pixelScroll = true)
        compose.setOkouContent { DesktopTouchpad(input, true, Modifier.size(300.dp, 200.dp)) }
        compose.onNodeWithContentDescription("Trackpad.", substring = true).performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 1)
            moveBy(Offset(12f, 0f))
            up()
        }
        runTest {
            val expected =
                byteArrayOf(3, 1, 0, 100, 0, 100, 3, 1, 0, -120, 0, 100, 3, 0, 0, -120, 0, 100)
            assertArrayEquals(expected, input.touchpadBytes())
        }
    }

    @Test
    fun twoFingersLiftingBeforeZoomDoNotClickTheRemoteScreen() {
        val display = DisplaySpec(200, 200, Avc)
        val input = DesktopInput(display, pixelScroll = true)
        val session = DesktopSession()
        val zoom = DesktopZoom()
        compose.setOkouContent {
            Box(Modifier.size(200.dp)) { DesktopSurface(session, display, input, zoom) }
        }
        val surface = compose.onNodeWithContentDescription("Remote desktop")
        surface.performTouchInput {
            down(0, center.copy(x = width * 0.25f))
            down(1, center.copy(x = width * 0.75f))
            up(1)
            up(0)
        }
        surface.performTouchInput { click(center) }

        runTest {
            // An acknowledgement behind the gestures makes a missing click observable, too.
            val wire = WireFixture()
            input.acknowledge()
            input.writeNext(wire)
            assertArrayEquals(byteArrayOf(3, 1, 0, 100, 0, 100, 3, 0, 0, 100, 0, 100), wire.sent)
        }
    }

    @Test
    fun rejectedPasteShowsRecoverableFeedbackInViewerWithoutDisconnecting() {
        val session = DesktopSession()
        val spec = DisplaySpec(320, 180, Avc)
        val sender = DesktopInput(spec, false)
        val catalog = DisplayCatalog(1, 0, 1, 320, 180, listOf(RemoteDisplay(1, 320, 180, true)))
        session.targets.configure(catalog, sender)
        session.targets.present(sender, spec, catalog)
        compose.setOkouContent(dark = true) {
            Box(Modifier.size(360.dp, 640.dp)) { DesktopViewer(session, false, {}) { _, _ -> } }
        }

        val controls = checkNotNull(session.targets.state.value.input)
        compose.runOnIdle {
            assertEquals(DesktopTextResult.Rejected.TooLong, controls.text("x".repeat(32_769)))
        }
        val tooLong = compose.onNodeWithText("Couldn’t send text. Paste a shorter piece.")
        tooLong.assertIsDisplayed()
        assertTrue(tooLong.getUnclippedBoundsInRoot().top > 320.dp)

        compose.runOnIdle {
            repeat(128) { controls.key(65) }
            assertEquals(DesktopTextResult.Rejected.QueueBusy, controls.text("hello"))
        }
        val busy =
            compose.onNodeWithText(
                "Couldn’t send text while earlier input is catching up. Try again.",
            )
        busy.assertIsDisplayed()
        assertTrue(busy.getUnclippedBoundsInRoot().top > 320.dp)
        compose.onNodeWithText("Keyboard").assertIsDisplayed()
    }

    @Test
    fun hardwareKeyboardAttachKeepsDesktopKeyboardActiveAcrossSoftImeHideAndDetachDismisses() {
        val session = DesktopSession()
        val spec = DisplaySpec(320, 180, Avc)
        val sender = DesktopInput(spec, false)
        val catalog = DisplayCatalog(1, 0, 1, 320, 180, listOf(RemoteDisplay(1, 320, 180, true)))
        session.targets.configure(catalog, sender)
        session.targets.present(sender, spec, catalog)

        fun configWithKeyboard(attached: Boolean): Configuration =
            Configuration(compose.activity.resources.configuration).apply {
                keyboard =
                    if (attached) Configuration.KEYBOARD_QWERTY else Configuration.KEYBOARD_NOKEYS
                hardKeyboardHidden =
                    if (attached) Configuration.HARDKEYBOARDHIDDEN_NO
                    else Configuration.HARDKEYBOARDHIDDEN_YES
            }

        fun setImeVisible(visible: Boolean) {
            compose.runOnIdle {
                val ime = WindowInsets.Type.ime()
                compose.activity.window.decorView.dispatchApplyWindowInsets(
                    WindowInsets.Builder()
                        .setVisible(ime, visible)
                        .setInsets(ime, Insets.of(0, 0, 0, if (visible) 240 else 0))
                        .build(),
                )
            }
            compose.waitForIdle()
        }

        val config = mutableStateOf(configWithKeyboard(attached = false))
        compose.setOkouContent(dark = true) {
            CompositionLocalProvider(LocalConfiguration provides config.value) {
                Box(Modifier.size(320.dp, 460.dp)) { DesktopViewer(session, false, {}) { _, _ -> } }
            }
        }

        val trackpad = compose.onNodeWithContentDescription("Trackpad.", substring = true)
        trackpad.assertIsDisplayed()
        compose.onNodeWithText("Esc").assertDoesNotExist()

        // Open keyboard mode on touch, bring up soft IME, then attach a physical keyboard.
        compose.onNodeWithText("Keyboard").performClick()
        compose.onNodeWithText("Esc").assertIsDisplayed()
        trackpad.assertDoesNotExist()
        setImeVisible(true)

        compose.runOnIdle { config.value = configWithKeyboard(attached = true) }
        setImeVisible(false)

        // DesktopKeyboard stays mounted and still forwards hardware keys.
        compose.onNodeWithText("Esc").assertIsDisplayed()
        trackpad.assertDoesNotExist()
        compose.onRoot().performKeyInput { pressKey(Key.Enter) }
        runTest {
            val wire = WireFixture()
            sender.writeNext(wire)
            assertArrayEquals(byteArrayOf(2, 1, 0, 0, -1, 13, 2, 0, 0, 0, -1, 13), wire.sent)
        }

        // Detaching the physical keyboard while no soft IME is visible cleanly dismisses keyboard.
        compose.runOnIdle { config.value = configWithKeyboard(attached = false) }
        compose.waitForIdle()
        compose.onNodeWithText("Esc").assertDoesNotExist()
        trackpad.assertIsDisplayed()

        // Touch-only soft IME hide still dismisses keyboard mode, including KEYBOARD_UNDEFINED.
        compose.runOnIdle {
            config.value =
                Configuration(compose.activity.resources.configuration).apply {
                    keyboard = Configuration.KEYBOARD_UNDEFINED
                    hardKeyboardHidden = Configuration.HARDKEYBOARDHIDDEN_NO
                }
        }
        compose.onNodeWithText("Keyboard").performClick()
        compose.onNodeWithText("Esc").assertIsDisplayed()
        setImeVisible(true)
        setImeVisible(false)
        compose.onNodeWithText("Esc").assertDoesNotExist()
        trackpad.assertIsDisplayed()
    }
}
