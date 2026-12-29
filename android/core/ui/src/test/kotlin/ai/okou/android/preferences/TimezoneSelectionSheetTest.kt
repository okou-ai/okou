package ai.okou.android.preferences

import ai.okou.android.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
class TimezoneSelectionSheetTest : CoreUiActivityFixture() {
    @Test
    fun cooperativeCancellationMidCatalogBuildStopsPromptly() {
        var steps = 0
        var cancelled = false
        try {
            buildCanonicalTimezoneCatalog(Locale.US, UTC_EN, WINTER_MILLIS) {
                if (++steps >= 10) throw CancellationException("cancelled mid-build")
            }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(10, steps)
    }

    private companion object {
        const val TRIGGER_TAG = "timezone_picker_trigger"
        const val UTC_EN = "Coordinated Universal Time"
        const val UTC_ZH = "协调世界时"
        val LOCALE_ZH_HANS: Locale = Locale.forLanguageTag("zh-Hans")
        val WINTER_MILLIS = Instant.parse("2026-01-15T12:00:00Z").toEpochMilli()
        val SUMMER_MILLIS = Instant.parse("2026-07-15T12:00:00Z").toEpochMilli()
        val LONDON_REPEATED_FIRST_MILLIS = Instant.parse("2026-10-25T00:15:00Z").toEpochMilli()
        val LONDON_REPEATED_SECOND_MILLIS = Instant.parse("2026-10-25T01:15:00Z").toEpochMilli()
    }
}
