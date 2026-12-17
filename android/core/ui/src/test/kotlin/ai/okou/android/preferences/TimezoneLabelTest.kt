package ai.okou.android.preferences

import ai.okou.android.OkouTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import java.util.Locale
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TimezoneLabelTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun timezoneOptionsIncludeCurrentZoneAndUtc() {
        val options = timezoneOptions("Asia/Shanghai", Locale.US, "UTC", atMillis = 0L)
        assertTrue(options.any { it.id == "Asia/Shanghai" })
        assertTrue(options.any { it.id == "Etc/UTC" && it.name == "UTC" && it.offsetMinutes == 0 })
    }

    @Test
    fun timezoneLabelFormatsHalfHourOffsetAndFallbackId() {
        compose.setContent {
            OkouTheme {
                Column {
                    Text(timezoneLabel(TimezoneOption("Asia/Kolkata", "Kolkata", 330)))
                    Text(timezoneLabel(TimezoneOption("Custom/Unknown", null, null)))
                }
            }
        }
        compose.onNodeWithText("Kolkata (UTC+5:30)").assertIsDisplayed()
        compose.onNodeWithText("Custom/Unknown").assertIsDisplayed()
    }
}
