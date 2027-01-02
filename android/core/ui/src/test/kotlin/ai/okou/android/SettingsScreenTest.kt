package ai.okou.android

import android.graphics.Insets
import android.view.WindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
class SettingsScreenTest : CoreUiActivityFixture() {
    @Test
    fun systemBarsAndKeyboardResizeTheEmptyItemWithoutRebuildingTheList() {
        var builds = 0
        compose.runOnUiThread { compose.activity.enableOkouEdgeToEdge() }
        compose.setOkouContent {
            LazySettingsPage(rememberLazyListState()) { viewportHeight ->
                builds++
                item {
                    Box(Modifier.fillMaxWidth().height(viewportHeight()).testTag("empty"))
                }
            }
        }

        fun resize(navigation: Int, keyboard: Int) = compose.updateAndSettle {
            val bars = WindowInsets.Type.navigationBars()
            val ime = WindowInsets.Type.ime()
            compose.activity.window.decorView.dispatchApplyWindowInsets(
                WindowInsets.Builder()
                    .setInsets(bars, Insets.of(0, 0, 0, navigation))
                    .setVisible(bars, navigation > 0)
                    .setInsets(ime, Insets.of(0, 0, 0, keyboard))
                    .setVisible(ime, keyboard > 0)
                    .build(),
            )
        }

        resize(navigation = 0, keyboard = 0)
        val empty = compose.onNodeWithTag("empty")
        val initialHeight = empty.bounds().height
        val initialBuilds = builds
        resize(navigation = 24, keyboard = 0)
        empty.assertHeightIsEqualTo(initialHeight - 24.dp)
        resize(navigation = 24, keyboard = 240)
        empty.assertHeightIsEqualTo(initialHeight - 240.dp)
        resize(navigation = 24, keyboard = 0)
        empty.assertHeightIsEqualTo(initialHeight - 24.dp)
        assertEquals(initialBuilds, builds)
    }
}
