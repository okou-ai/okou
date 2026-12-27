package ai.okou.android.designsystem.catalog

import ai.okou.android.OkouActivityTheme
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouThemeMode
import ai.okou.android.enableOkouEdgeToEdge
import ai.okou.android.state.rememberSavedBoolean
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

/** MainActivity opens this private catalog when launched with the `okou.design_system` extra. */
class DesignSystemCatalogActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableOkouEdgeToEdge()
        setContent {
            var dark by rememberSavedBoolean(isSystemInDarkTheme())
            val mode = if (dark) OkouThemeMode.DARK else OkouThemeMode.LIGHT
            OkouActivityTheme(mode, OkouColorPalette.DEFAULT) {
                OkouDesignSystemCatalog { dark = it }
            }
        }
    }
}
