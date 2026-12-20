package ai.okou.android

import android.app.Application
import android.os.Build
import org.robolectric.Shadows.shadowOf

internal fun prepareTestApplicationPermissions(app: Application) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        // Robolectric does not auto-grant Core's signature self-permission on API < 33.
        shadowOf(app)
            .grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
    }
}
