package ai.okou.android

import ai.okou.android.chat.IntakeProbe
import ai.okou.android.share.IncomingShare
import ai.okou.android.share.extractIncomingShare
import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Process

/**
 * Trampoline entry for external ACTION_SEND / ACTION_SEND_MULTIPLE intents. Keeps MainActivity
 * singleTop in its own task while delegating validated content:// read grants to MainActivity.
 */
class ShareEntryActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        IntakeProbe.span("share") {
            try {
                if (savedInstanceState == null) {
                    val share = IntakeProbe.span("extract") { extractIncomingShare(this, intent) }
                    if (share != null) {
                        val app = application as OkouApplication
                        app.notificationTaps.clear()
                        app.appEntries.clear()
                        val inbox = app.incomingShares
                        inbox.submit(share)
                        try {
                            forwardToMainActivity(share)
                        } catch (failure: RuntimeException) {
                            inbox.consume(share.id)
                            throw failure
                        }
                    }
                }
            } finally {
                finish()
            }
        }
    }

    private fun forwardToMainActivity(share: IncomingShare) {
        // Keep unreadable sources in the inbox for inline attachment feedback. Only delegate
        // the URI read permissions held by this activity.
        val grantable =
            IntakeProbe.span("grant") {
                share.uris.filter { uri ->
                    try {
                        checkUriPermission(
                            uri,
                            Process.myPid(),
                            Process.myUid(),
                            Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        ) == PackageManager.PERMISSION_GRANTED
                    } catch (_: SecurityException) {
                        false
                    }
                }
            }
        try {
            startActivity(buildMainShareForwardIntent(this, share.copy(uris = grantable)))
        } catch (failure: SecurityException) {
            if (grantable.isEmpty()) throw failure
            // A sender can revoke the grant between the check and Activity launch.
            startActivity(buildMainShareForwardIntent(this, share.copy(uris = emptyList())))
        }
    }
}

internal fun buildMainShareForwardIntent(context: Context, share: IncomingShare): Intent =
    Intent(context, MainActivity::class.java).apply {
        addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
        if (share.uris.isNotEmpty()) {
            val clip = ClipData.newRawUri("shared", share.uris.first())
            for (index in 1 until share.uris.size) {
                clip.addItem(ClipData.Item(share.uris[index]))
            }
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
