package ai.okou.android.entry

import ai.okou.android.R
import ai.okou.android.core.ui.R as UiR
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.StringRes

private const val REQUEST_CODE_NEW_CHAT_TILE = 7401
private const val REQUEST_CODE_VOICE_TILE = 7402

abstract class OkouQuickSettingsTileService(
    internal val entryAction: AppEntryAction,
    private val requestCode: Int,
    @param:StringRes private val labelRes: Int,
    @param:StringRes private val subtitleRes: Int,
) : TileService() {
    internal var lockedCheck: () -> Boolean = { isLocked }
    internal var unlockRunner: (Runnable) -> Unit = { unlockAndRun(it) }
    internal var legacyLauncher: (Intent) -> Unit = { launchLegacyIntent(it) }
    internal var pendingIntentLauncher: (PendingIntent) -> Unit = { launchPendingIntent(it) }

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        tile.state = Tile.STATE_INACTIVE
        tile.label = getString(labelRes)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = getString(subtitleRes)
        }
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val launch = Runnable { launchEntryActivity() }
        if (lockedCheck()) {
            unlockRunner(launch)
        } else {
            launch.run()
        }
    }

    internal fun launchEntryActivity() {
        val intent = buildAppEntryIntent(this, entryAction)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent =
                PendingIntent.getActivity(
                    this,
                    requestCode,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            pendingIntentLauncher(pendingIntent)
        } else {
            legacyLauncher(intent)
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun launchLegacyIntent(intent: Intent) {
        startActivityAndCollapse(intent)
    }

    private fun launchPendingIntent(pendingIntent: PendingIntent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(pendingIntent)
        }
    }
}

class OkouNewChatTileService :
    OkouQuickSettingsTileService(
        entryAction = AppEntryAction.NewChat,
        requestCode = REQUEST_CODE_NEW_CHAT_TILE,
        labelRes = R.string.qs_tile_new_chat_label,
        subtitleRes = UiR.string.composer_new,
    )

class OkouVoiceTileService :
    OkouQuickSettingsTileService(
        entryAction = AppEntryAction.VoiceInput,
        requestCode = REQUEST_CODE_VOICE_TILE,
        labelRes = R.string.qs_tile_voice_label,
        subtitleRes = R.string.qs_tile_voice_subtitle,
    )
