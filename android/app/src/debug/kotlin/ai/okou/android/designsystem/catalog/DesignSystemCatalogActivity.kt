package ai.okou.android.designsystem.catalog

import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge

/**
 * Debug-only entry to the design system catalog: `adb shell am start -n
 * ai.okou.android.debug/ai.okou.android.designsystem.catalog.DesignSystemCatalogActivity`
 */
class DesignSystemCatalogActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val night =
            resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES
        setContent { OkouDesignSystemCatalog(initialDark = night) }
    }
}
