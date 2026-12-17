package ai.okou.android.entry

import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], qualifiers = "en-rUS", application = TestOkouApplication::class)
class OkouQuickSettingsTileServiceTest {
    @Test
    fun newChatTileSetsInactiveStateLabelAndSubtitle() {
        val controller = Robolectric.buildService(OkouNewChatTileService::class.java)
        val service = controller.create().get()
        service.onStartListening()
        val tile = checkNotNull(service.qsTile)
        assertEquals(Tile.STATE_INACTIVE, tile.state)
        assertEquals(service.getString(R.string.qs_tile_new_chat_label), tile.label)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            assertEquals(service.getString(R.string.qs_tile_new_chat_subtitle), tile.subtitle)
        }
        controller.destroy()
    }

    @Test
    fun voiceTileSetsInactiveStateLabelAndSubtitle() {
        val controller = Robolectric.buildService(OkouVoiceTileService::class.java)
        val service = controller.create().get()
        service.onStartListening()
        val tile = checkNotNull(service.qsTile)
        assertEquals(Tile.STATE_INACTIVE, tile.state)
        assertEquals(service.getString(R.string.qs_tile_voice_label), tile.label)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            assertEquals(service.getString(R.string.qs_tile_voice_subtitle), tile.subtitle)
        }
        controller.destroy()
    }

    @Test
    fun unlockedClickLaunchesMatchingMainActivityEntryForBothTiles() {
        val cases =
            listOf(
                OkouNewChatTileService::class.java to ACTION_ENTRY_NEW_CHAT,
                OkouVoiceTileService::class.java to ACTION_ENTRY_VOICE_INPUT,
            )
        for ((serviceClass, expectedAction) in cases) {
            val controller = Robolectric.buildService(serviceClass)
            val service = controller.create().get()
            service.lockedCheck = { false }
            var launchedLegacy: Intent? = null
            var launchedPending: PendingIntent? = null
            service.legacyLauncher = { launchedLegacy = it }
            service.pendingIntentLauncher = { launchedPending = it }

            service.onClick()

            val intent =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    assertNotNull(launchedPending)
                    shadowOf(launchedPending).savedIntent
                } else {
                    launchedLegacy
                }
            assertNotNull(intent)
            assertEquals(expectedAction, intent?.action)
            assertEquals(ComponentName(service, MainActivity::class.java), intent?.component)
            controller.destroy()
        }
    }

    @Test
    fun lockedClickRequestsUnlockBeforeLaunchingEntryActivity() {
        val controller = Robolectric.buildService(OkouVoiceTileService::class.java)
        val service = controller.create().get()
        service.lockedCheck = { true }
        var unlockRunnable: Runnable? = null
        var launched = false
        service.unlockRunner = { unlockRunnable = it }
        service.legacyLauncher = { launched = true }
        service.pendingIntentLauncher = { launched = true }

        service.onClick()

        assertNotNull(unlockRunnable)
        assertTrue(!launched)
        checkNotNull(unlockRunnable).run()
        assertTrue(launched)
        controller.destroy()
    }
}
