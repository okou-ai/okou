package ai.okou.android.entry

import ai.okou.android.OkouApplication
import ai.okou.android.buildMainActivityIntent
import android.app.Activity
import android.os.Bundle

/** Only publisher-owned shortcuts, tiles and widget actions can submit quick entries. */
class AppEntryActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            if (savedInstanceState != null) return
            val request = extractAppEntryRequest(intent) ?: return
            val app = application as OkouApplication
            // Enqueue the launch first so a failed start leaves all inboxes untouched.
            startActivity(buildMainActivityIntent(this))
            app.notificationTaps.clear()
            app.incomingShares.clear()
            app.appEntries.submit(request)
        } finally {
            finish()
        }
    }
}
