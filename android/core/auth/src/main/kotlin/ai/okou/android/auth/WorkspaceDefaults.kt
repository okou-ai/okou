package ai.okou.android.auth

import java.util.TimeZone

fun initialTimezone(id: String = TimeZone.getDefault().id): String? = id.takeIf {
    it in TimeZone.getAvailableIDs()
}
