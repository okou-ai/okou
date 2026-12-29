package ai.okou.android.remotedevices

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

internal class DesktopPrivacyTest {
    private val display = DisplaySpec(320, 180, Avc)
    private val sender = DesktopInput(display, true)
    private val first =
        DisplayCatalog(
            1,
            0,
            1,
            320,
            180,
            listOf(RemoteDisplay(1, 320, 180, true), RemoteDisplay(2, 180, 320, false)),
        )
    private val preferences = DesktopPreferences()
    private val targets = DesktopTargets(preferences)
    private val wire = WireFixture()

    @Test
    fun privacyRequiresBothFeaturesAndLegacyPeersReceiveNoExtensionCommands() = runTest {
        suspend fun supports(vararg names: String): Boolean {
            val features = names.joinToString { "\"$it\"" }
            val peer = WireFixture()
            peer.writeFrame(
                json(
                    """{"type":"welcome","version":3,"nodeId":"host","endpointId":"peer","kind":"desktop","sessionId":"id","services":["svc:control"],"streamGrants":true,"screenFeatures":[$features]}""",
                ),
            )
            return WireFixture(peer.sent).hello("host", "peer", "ticket", "1").privacyScreen
        }
        assertTrue(supports("displaySwitch", "privacyScreen"))
        assertFalse(supports("displaySwitch"))
        assertFalse(supports("privacyScreen"))

        targets.configure(first, sender)
        targets.present(sender, display, first)
        targets.setPrivacy(PrivacyStyle.Black)
        targets.changeQuality(CaptureLimit.Qhd)
        sender.acknowledge()
        sender.writeNext(wire)
        assertArrayEquals(byteArrayOf(0), wire.sent)
    }

    @Test
    fun takingOverUsesTheActualCoverInsteadOfRestoringASavedChoice() = runTest {
        preferences.privacy.style = PrivacyStyle.Cloud
        targets.configure(first, sender)
        targets.enablePrivacy(PrivacyStyle.Off)
        assertEquals(PrivacyStyle.Off, targets.state.value.privacy?.current)
        assertNull(targets.state.value.privacy?.pending)
        targets.enablePrivacy(PrivacyStyle.Black)
        assertEquals(PrivacyStyle.Black, targets.state.value.privacy?.current)
        targets.setPrivacy(PrivacyStyle.Off)
        sender.writeNext(wire)
        assertArrayEquals(byteArrayOf(8, 0), wire.sent)
        targets.receivePrivacy(PrivacyStyle.Off, PrivacyEvent.Applied)
        assertFalse(checkNotNull(targets.state.value.privacy).covered)
    }

    @Test
    fun coverCanRestartCaptureBeforeConfirmationAndOnlyPicturesEarnAcks() = runTest {
        targets.configure(first, sender)
        targets.enablePrivacy()
        targets.present(sender, display, first)
        targets.setPrivacy(PrivacyStyle.Black)
        targets.setPrivacy(PrivacyStyle.Cloud)
        targets.select(2)
        targets.changeQuality(CaptureLimit.Qhd)
        val restarted = first.copy(epoch = 2)
        targets.configure(restarted, sender)
        sender.ready(2)
        val pending = checkNotNull(targets.state.value.privacy)
        assertFalse(pending.covered)
        assertEquals(PrivacyStyle.Black, pending.pending)
        assertEquals(PrivacyStyle.Off, preferences.privacy.style)
        val response = WireFixture(byteArrayOf(6, 0, 0, 0, 2, 4, 0, 1, 0, 0, 0, 1, 42))
        val picture =
            response.readDesktopPacket(true, targets::receivePrivacy) {
                fail("No ACK for a privacy reply")
            } as VideoFrame
        assertArrayEquals(byteArrayOf(42), picture.bytes)
        assertEquals(PrivacyStyle.Black, targets.state.value.privacy?.current)
        assertEquals(PrivacyStyle.Black, preferences.privacy.style)
        targets.present(sender, display, restarted)
        targets.changeQuality(CaptureLimit.Qhd)
        val changed = restarted.copy(epoch = 3, selection = 1, width = 2560, height = 1440)
        targets.configure(changed, sender)
        assertTrue(checkNotNull(targets.state.value.privacy).covered)
        repeat(3) { sender.writeNext(wire) }
        assertArrayEquals(byteArrayOf(8, 4, 6, 0, 0, 0, 2, 9, 2), wire.sent)
    }

    @Test
    fun qualityReleasesHeldInputAndIgnoresOldPicturesAndOversizedStaleCatalogs() = runTest {
        preferences.resolution = CaptureLimit.UltraHd
        val large = first.copy(width = 3840, height = 2160)
        targets.configure(large, sender)
        targets.enablePrivacy()
        targets.present(sender, DisplaySpec(3840, 2160, Avc), large)
        val old = checkNotNull(targets.state.value.input)
        old.beginDrag()
        sender.writeNext(wire)
        targets.changeQuality(CaptureLimit.Auto)
        targets.setPrivacy(PrivacyStyle.Work)
        targets.changeQuality(CaptureLimit.Qhd)
        old.key(42)
        targets.configure(large.copy(epoch = 2), sender)
        val fresh = first.copy(epoch = 3, selection = 1)
        assertTrue(runCatching { targets.configure(fresh.copy(width = 1921), sender) }.isFailure)
        targets.configure(fresh, sender)
        targets.present(sender, display, large)
        assertNull(targets.state.value.input)
        targets.present(sender, display, fresh)
        assertNull(checkNotNull(targets.state.value.input).control.value)
        assertEquals(CaptureLimit.Auto, preferences.resolution)
        repeat(2) { sender.writeNext(wire) }
        assertArrayEquals(byteArrayOf(3, 1, 7, -128, 4, 56, 3, 0, 7, -128, 4, 56, 9, 1), wire.sent)
    }

    @Test
    fun onlyConfirmedChoicesFollowTheComputerAndALocalLockReleasesControl() = runTest {
        val viewer = ComputerViewerState()
        fun connect(id: String, owner: ComputerViewerState = viewer): DesktopTargets {
            owner.close()
            owner.open(id, ComputerMode.Desktop)
            return DesktopTargets(checkNotNull(owner.page.value).attempt.desktop).apply {
                configure(first, sender)
                enablePrivacy()
                present(sender, display, first)
            }
        }
        val active = connect("mac")
        active.setPrivacy(PrivacyStyle.Cloud)
        active.receivePrivacy(PrivacyStyle.Off, PrivacyEvent.Unavailable)
        assertNull(active.state.value.privacy?.pending)
        active.setPrivacy(PrivacyStyle.Peek)
        active.receivePrivacy(PrivacyStyle.Peek, PrivacyEvent.Applied)
        val input = checkNotNull(active.state.value.input)
        active.receivePrivacy(PrivacyStyle.Peek, PrivacyEvent.LockFailed)
        assertTrue(checkNotNull(active.state.value.privacy).covered)
        assertNotNull(input.control.value)
        active.receivePrivacy(PrivacyStyle.Off, PrivacyEvent.Locked)
        assertNull(input.control.value)
        assertFalse(checkNotNull(active.state.value.privacy).covered)

        assertNull(connect("other").state.value.privacy?.pending)
        assertNull(connect("mac", ComputerViewerState()).state.value.privacy?.pending)
        val resumed = connect("mac")
        assertEquals(PrivacyStyle.Peek, resumed.state.value.privacy?.pending)
        assertFalse(checkNotNull(resumed.state.value.privacy).covered)
        resumed.receivePrivacy(PrivacyStyle.Off, PrivacyEvent.Unavailable)
        val retry = checkNotNull(resumed.state.value.privacy)
        assertFalse(retry.covered)
        assertEquals(PrivacyStyle.Peek, retry.last)
        resumed.setPrivacy(retry.last)
        resumed.receivePrivacy(PrivacyStyle.Peek, PrivacyEvent.Applied)
        resumed.setPrivacy(PrivacyStyle.Off)
        resumed.receivePrivacy(PrivacyStyle.Off, PrivacyEvent.Applied)
        assertNull(connect("mac").state.value.privacy?.pending)
        repeat(5) { sender.writeNext(wire) }
        assertArrayEquals(byteArrayOf(8, 2, 8, 3, 8, 3, 8, 3, 8, 0), wire.sent)
    }

    @Test
    fun unnegotiatedMalformedOrMismatchedStatusCannotConfirmCoverage() = runTest {
        targets.configure(first, sender)
        targets.enablePrivacy()
        targets.setPrivacy(PrivacyStyle.Black)
        suspend fun invalid(style: Int, event: Int, enabled: Boolean = true) {
            val packet =
                WireFixture(
                    byteArrayOf(6, 0, 0, 0, 2, style.toByte(), event.toByte(), 1, 0, 0, 0, 1, 42),
                )
            val error = runCatching {
                packet.readDesktopPacket(true, if (enabled) targets::receivePrivacy else null) {}
            }
                .exceptionOrNull()
            assertTrue(error is SessionException || error is IllegalArgumentException)
            assertFalse(checkNotNull(targets.state.value.privacy).covered)
            assertEquals(PrivacyStyle.Off, preferences.privacy.style)
        }
        invalid(4, 0, enabled = false)
        invalid(5, 0)
        invalid(4, 4)
        invalid(1, 0)
        invalid(4, 2)
        invalid(0, 3)
    }
}
