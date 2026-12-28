package ai.okou.android.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationDateTimeActionsTest {
    @Test
    fun builtInDateAndTimeConversionRoundTripsInCoreUi() {
        val millis = checkNotNull(isoDateMillis("2026-12-25"))
        assertEquals("2026-12-25", isoDateFromMillis(millis))
        assertEquals(IsoClockTime(14, 30, 0, 0), isoLocalTime("14:30"))
        assertEquals(null, isoLocalTime("25:00"))
    }
}
