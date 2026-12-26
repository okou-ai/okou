package ai.okou.android.settings

import ai.okou.android.SettingsTestApplication
import ai.okou.android.errorResponse
import ai.okou.android.testAccountProfile
import java.util.concurrent.atomic.AtomicBoolean

class SettingsFeedbackApplication : SettingsTestApplication() {
    internal val failAccounts = AtomicBoolean(false)
    override val accountProfile = testAccountProfile

    override fun onCreate() {
        transport.interceptCommand { request ->
            if (
                failAccounts.get() &&
                    request.requestUrl?.encodedPath == "/api/me/3rd-party-subscriptions"
            )
                errorResponse("UNAVAILABLE", "Unavailable", 400)
            else null
        }
        super.onCreate()
    }
}
