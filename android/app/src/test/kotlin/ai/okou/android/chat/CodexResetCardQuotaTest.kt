package ai.okou.android.chat

import ai.okou.android.ChatListApiFixture
import ai.okou.android.formatShortDateTime
import ai.okou.android.toJsonResponse
import android.text.format.DateFormat as AndroidDateFormat
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.waitUntilDoesNotExist
import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableSharedFlow
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class CodexResetCardQuotaTest : CodexResetCardFixture() {
    private val shortReset = "2099-12-25T12:00:00Z"
    private val weekReset = "2099-12-30T12:00:00Z"
    private val expectedShort by lazy { expectedQuotaResetLabel(shortReset) }
    private val expectedWeek by lazy { expectedQuotaResetLabel(weekReset) }
    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val payload = AtomicReference<MockResponse>()

    @Test
    fun resetCardAssociatesPerWindowRenewalTimesAndRetainsTimeOnlyWindows() =
        withResetFixture { fixture ->
            openQuota(fixture, usageJson(fiveHour = 20, weekly = 40))
            assertNotEquals(expectedShort, expectedWeek)
            compose.waitForCardText(expectedShort)
            compose.waitForCardText(expectedWeek)
            assertTimedWindows("20% remaining", "40% remaining")
            assertMissing("Usage resets")

            refreshQuota(fiveHour = null, weekly = 40)
            compose.waitUntilDoesNotExist(hasText("20% remaining") and inApprovalSheet, 10_000)
            assertTimedWindows(null, "40% remaining")
            assertMissing("Usage resets")
        }

    @Test
    fun resetCardHandlesSummaryOnlyDataAndExhaustedWeeklyWindows() = withResetFixture { fixture ->
        openQuota(fixture, "null")
        val expectedSummary = expectedSummaryResetDate(weekReset)
        compose.waitForCardText(expectedWeek)
        node(hasText("Weekly limit") and hasText(expectedWeek) and inApprovalSheet)
            .assertIsDisplayed()
        assertSingleSheetOccurrence(expectedWeek)
        assertMissing("Usage resets", "5-hour limit")

        refreshQuota(fiveHour = 20, weekly = 40, withTimes = false)
        compose.waitForCardText(expectedSummary)
        fun assertUntimedWindow(label: String, remaining: String) {
            node(
                    hasText(label) and
                        hasText(remaining) and
                        !hasText(expectedSummary) and
                        inApprovalSheet,
                )
                .assertIsDisplayed()
        }
        assertUntimedWindow("5-hour limit", "20% remaining")
        assertUntimedWindow("Weekly limit", "40% remaining")
        node(hasText("Usage resets") and hasText(expectedSummary) and inApprovalSheet)
            .assertIsDisplayed()
        assertSingleSheetOccurrence(expectedSummary)
        assertMissing(expectedWeek)

        refreshQuota(fiveHour = 20, weekly = 0)
        compose.waitForCardText("Limit reached")
        compose.waitForCardText(expectedShort)
        assertTimedWindows("Limit reached", "Limit reached")
        assertMissing("20% remaining", "Usage resets", expectedSummary)
    }

    private fun openQuota(fixture: ChatListApiFixture, usage: String) {
        payload.set(subscriptionResponse(usage))
        fixture.stubResetApi(onRead = { payload.get() })
        renderResetCard(fixture, fontScale = null, invalidations = changes)
        openReset()
    }

    private fun refreshQuota(fiveHour: Int?, weekly: Int, withTimes: Boolean = true) = onIdle {
        payload.set(subscriptionResponse(usageJson(fiveHour, weekly, withTimes)))
        check(changes.tryEmit(Unit))
    }

    private fun assertTimedWindows(shortStatus: String?, weeklyStatus: String) {
        fun assertWindow(label: String, status: String?, reset: String, other: String) {
            val row = if (status == null) hasText(label) else hasText(label) and hasText(status)
            node(row and hasText(reset) and !hasText(other) and inApprovalSheet).assertIsDisplayed()
        }
        assertWindow("5-hour limit", shortStatus, expectedShort, expectedWeek)
        assertWindow("Weekly limit", weeklyStatus, expectedWeek, expectedShort)
        assertSingleSheetOccurrence(expectedShort)
        assertSingleSheetOccurrence(expectedWeek)
    }

    private fun assertSingleSheetOccurrence(text: String) {
        compose
            .onAllNodes(hasText(text, substring = true) and inApprovalSheet, useUnmergedTree = true)
            .assertCountEquals(1)
    }

    private fun expectedQuotaResetLabel(iso: String): String {
        val context = compose.activity
        val locale = context.resources.configuration.locales[0]
        val hour = if (AndroidDateFormat.is24HourFormat(context)) "Hm" else "hm"
        val pattern = AndroidDateFormat.getBestDateTimePattern(locale, "MMMd$hour")
        val moment =
            SimpleDateFormat(pattern, locale)
                .apply { timeZone = TimeZone.getDefault() }
                .format(Date(chatTime(iso)))
        return "Resets $moment"
    }

    private fun expectedSummaryResetDate(iso: String): String {
        val context = compose.activity
        val locale = context.resources.configuration.locales[0]
        return formatShortDateTime(context, locale, chatTime(iso))
    }

    private fun usageJson(fiveHour: Int?, weekly: Int, withTimes: Boolean = true): String {
        fun window(remaining: Int?, time: String, seconds: Int): String {
            val used = remaining?.let { 100 - it }
            val reset = if (withTimes) """"$time"""" else "null"
            return """{"remainingPercent":$remaining,"usedPercent":$used,"resetAt":$reset,"windowSeconds":$seconds}"""
        }
        val week = window(weekly, weekReset, 604800)
        val short = window(fiveHour, shortReset, 18000)
        return """{"weekly":$week,"fiveHour":$short}"""
    }

    private fun subscriptionResponse(usage: String): MockResponse =
        """{"id":"$resetAccountId","type":"codex-oauth-token","framework":"codex","accountEmail":"$resetIdentity","createdAt":"2026-12-07T00:00:00Z","updatedAt":"2026-12-07T00:00:00Z","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionResetSupported":true,"subscriptionResetCredits":1,"subscriptionResetPeriod":"weekly","subscriptionNextResetAt":"$weekReset","subscriptionUsage":$usage}"""
            .toJsonResponse()
}
