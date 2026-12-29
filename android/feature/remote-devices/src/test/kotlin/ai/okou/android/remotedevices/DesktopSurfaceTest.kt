package ai.okou.android.remotedevices

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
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
}
