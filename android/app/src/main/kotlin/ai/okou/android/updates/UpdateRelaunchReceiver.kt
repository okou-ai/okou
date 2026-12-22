package ai.okou.android.updates

import ai.okou.android.MainActivity
import ai.okou.android.readInstalledVersion
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller

class UpdateRelaunchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != updateResultAction(context.packageName)) return
        val status =
            intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status != PackageInstaller.STATUS_SUCCESS) return
        if (intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME) != context.packageName)
            return
        if (intent.getStringExtra(EXTRA_UPDATE_VERSION) != readInstalledVersion(context).name)
            return

        val launch =
            Intent.makeMainActivity(ComponentName(context, MainActivity::class.java))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(launch)
        } catch (_: ActivityNotFoundException) {
            // The launcher activity is unavailable.
        } catch (_: SecurityException) {
            // Android can deny a background start even after a successful update.
        }
    }
}
