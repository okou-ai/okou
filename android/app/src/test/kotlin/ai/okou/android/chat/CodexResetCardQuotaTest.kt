package ai.okou.android.chat

import ai.okou.android.ActivityComposeFixture
import ai.okou.android.ChatListApiFixture
import ai.okou.android.formatShortDateTime
import ai.okou.android.toJsonResponse
import ai.okou.android.waitMainIdle
import android.text.format.DateFormat as AndroidDateFormat
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.waitUntilDoesNotExist
import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class CodexResetCardQuotaTest : ActivityComposeFixture() {

    private val resetThreadId = "10000000-0000-7000-8000-000000000001"
    private val resetAccountId = "22222222-2222-4222-8222-222222222222"
    private val resetKey = "33333333-3333-4333-8333-333333333333"
    private val resetIdentity = "codex-team-account@example.test"
    private val resetLink = "/subscriptions/$resetAccountId/reset?idempotencyKey=$resetKey"
    private val activeCardsJob = AtomicReference<Job?>(null)

    @Test
    fun resetCardAssociatesPerWindowRenewalTimesAndRetainsTimeOnlyWindows() =
        withResetFixture { fixture ->
            val shortReset = "2099-12-25T12:00:00Z"
            val weekReset = "2099-12-30T12:00:00Z"
            val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
            val payload =
                AtomicReference(
                    subscriptionResponse(
                        subscriptionUsageJson =
                            usageJson(
                                fiveHour = windowJson(20, 80, shortReset, 18000),
                                weekly = windowJson(40, 60, weekReset, 604800),
                            ),
                        subscriptionResetPeriod = "weekly",
                        subscriptionNextResetAt = weekReset,
                    ),
                )
            fixture.stubResetRead { payload.get() }
            renderResetCard(fixture, changes)
            compose.openApproval("conversation_codex_reset")
            val expectedShort = expectedQuotaResetLabel(shortReset)
            val expectedWeek = expectedQuotaResetLabel(weekReset)
            assertNotEquals(expectedShort, expectedWeek)
            compose.waitForCardText(expectedShort)
            compose.waitForCardText(expectedWeek)
            node(
                    hasText("5-hour limit") and
                        hasText("20% remaining") and
                        hasText(expectedShort) and
                        !hasText(expectedWeek) and
                        inApprovalSheet,
                )
                .assertIsDisplayed()
            node(
                    hasText("Weekly limit") and
                        hasText("40% remaining") and
                        hasText(expectedWeek) and
                        !hasText(expectedShort) and
                        inApprovalSheet,
                )
                .assertIsDisplayed()
            assertSingleSheetOccurrence(expectedShort)
            assertSingleSheetOccurrence(expectedWeek)
            assertMissing("Usage resets")

            onIdle {
                payload.set(
                    subscriptionResponse(
                        subscriptionUsageJson =
                            usageJson(
                                fiveHour = windowJson(null, null, shortReset, 18000),
                                weekly = windowJson(40, 60, weekReset, 604800),
                            ),
                        subscriptionResetPeriod = "weekly",
                        subscriptionNextResetAt = weekReset,
                    ),
                )
                check(changes.tryEmit(Unit))
            }
            compose.waitUntilDoesNotExist(hasText("20% remaining") and inApprovalSheet, 10_000)
            node(
                    hasText("5-hour limit") and
                        hasText(expectedShort) and
                        !hasText(expectedWeek) and
                        inApprovalSheet,
                )
                .assertIsDisplayed()
            node(
                    hasText("Weekly limit") and
                        hasText("40% remaining") and
                        hasText(expectedWeek) and
                        !hasText(expectedShort) and
                        inApprovalSheet,
                )
                .assertIsDisplayed()
            assertSingleSheetOccurrence(expectedShort)
            assertSingleSheetOccurrence(expectedWeek)
            assertMissing("Usage resets")
        }

    @Test
    fun resetCardHandlesSummaryOnlyDataAndExhaustedWeeklyWindows() = withResetFixture { fixture ->
        val shortReset = "2099-12-25T12:00:00Z"
        val weekReset = "2099-12-30T12:00:00Z"
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val payload =
            AtomicReference(
                subscriptionResponse(
                    subscriptionUsageJson = "null",
                    subscriptionResetPeriod = "weekly",
                    subscriptionNextResetAt = weekReset,
                ),
            )
        fixture.stubResetRead { payload.get() }
        renderResetCard(fixture, changes)
        compose.openApproval("conversation_codex_reset")
        val expectedShort = expectedQuotaResetLabel(shortReset)
        val expectedWeek = expectedQuotaResetLabel(weekReset)
        val expectedSummary = expectedSummaryResetDate(weekReset)
        compose.waitForCardText(expectedWeek)
        node(hasText("Weekly limit") and hasText(expectedWeek) and inApprovalSheet)
            .assertIsDisplayed()
        assertSingleSheetOccurrence(expectedWeek)
        assertMissing("Usage resets", "5-hour limit")

        onIdle {
            payload.set(
                subscriptionResponse(
                    subscriptionUsageJson =
                        usageJson(
                            fiveHour = windowJson(20, 80, null, 18000),
                            weekly = windowJson(40, 60, null, 604800),
                        ),
                    subscriptionResetPeriod = "weekly",
                    subscriptionNextResetAt = weekReset,
                ),
            )
            check(changes.tryEmit(Unit))
        }
        compose.waitForCardText(expectedSummary)
        node(
                hasText("5-hour limit") and
                    hasText("20% remaining") and
                    !hasText(expectedSummary) and
                    inApprovalSheet,
            )
            .assertIsDisplayed()
        node(
                hasText("Weekly limit") and
                    hasText("40% remaining") and
                    !hasText(expectedSummary) and
                    inApprovalSheet,
            )
            .assertIsDisplayed()
        node(hasText("Usage resets") and hasText(expectedSummary) and inApprovalSheet)
            .assertIsDisplayed()
        assertSingleSheetOccurrence(expectedSummary)
        assertMissing(expectedWeek)

        onIdle {
            payload.set(
                subscriptionResponse(
                    subscriptionUsageJson =
                        usageJson(
                            fiveHour = windowJson(20, 80, shortReset, 18000),
                            weekly = windowJson(0, 100, weekReset, 604800),
                        ),
                    subscriptionResetPeriod = "weekly",
                    subscriptionNextResetAt = weekReset,
                ),
            )
            check(changes.tryEmit(Unit))
        }
        compose.waitForCardText("Limit reached")
        compose.waitForCardText(expectedShort)
        node(
                hasText("5-hour limit") and
                    hasText("Limit reached") and
                    hasText(expectedShort) and
                    !hasText(expectedWeek) and
                    inApprovalSheet,
            )
            .assertIsDisplayed()
        node(
                hasText("Weekly limit") and
                    hasText("Limit reached") and
                    hasText(expectedWeek) and
                    !hasText(expectedShort) and
                    inApprovalSheet,
            )
            .assertIsDisplayed()
        assertSingleSheetOccurrence(expectedShort)
        assertSingleSheetOccurrence(expectedWeek)
        assertMissing("20% remaining", "Usage resets", expectedSummary)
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

    private fun windowJson(
        remainingPercent: Int?,
        usedPercent: Int?,
        resetAt: String?,
        windowSeconds: Int,
    ): String {
        val resetJson = resetAt?.let { """"$it"""" } ?: "null"
        return """{"remainingPercent":$remainingPercent,"usedPercent":$usedPercent,"resetAt":$resetJson,"windowSeconds":$windowSeconds}"""
    }

    private fun usageJson(fiveHour: String? = null, weekly: String? = null): String =
        """{"weekly":${weekly ?: "null"},"fiveHour":${fiveHour ?: "null"}}"""

    private fun ChatListApiFixture.stubResetRead(onRead: () -> MockResponse): Unit =
        interceptCommand { request ->
            if (request.path == "/api/me/subscriptions/$resetAccountId") onRead() else null
        }

    private fun withResetFixture(block: (ChatListApiFixture) -> Unit): Unit =
        ChatListApiFixture().use { fixture ->
            activeCardsJob.set(null)
            try {
                block(fixture)
            } finally {
                try {
                    compose.activityRule.scenario.close()
                } finally {
                    activeCardsJob.getAndSet(null)?.let { job ->
                        compose.runOnUiThread { job.cancel() }
                        waitMainIdle("codex reset cards cancellation to complete") {
                            job.isCompleted
                        }
                    }
                }
            }
        }

    private fun renderResetCard(fixture: ChatListApiFixture, invalidations: Flow<Unit>): Unit =
        compose.renderMarkdownActionCard(
            threadId = resetThreadId,
            markdown = "[Reset usage]($resetLink)",
            invalidations = invalidations.map { ChatChanges(runModels = true) },
            includeOverlayHost = true,
        ) { scope ->
            activeCardsJob.set(scope.coroutineContext.job)
            val codexResets = CodexResetModel(fixture.service.conversationActions, {}, scope)
            ConversationActionCardStores(codexResets = codexResets)
        }

    private fun subscriptionResponse(
        subscriptionUsageJson: String,
        subscriptionResetPeriod: String?,
        subscriptionNextResetAt: String?,
    ): MockResponse {
        val periodJson = subscriptionResetPeriod?.let { """"$it"""" } ?: "null"
        val nextResetJson = subscriptionNextResetAt?.let { """"$it"""" } ?: "null"
        return """{"id":"$resetAccountId","type":"codex-oauth-token","framework":"codex","accountEmail":"$resetIdentity","createdAt":"2026-12-07T00:00:00Z","updatedAt":"2026-12-07T00:00:00Z","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionResetSupported":true,"subscriptionResetCredits":1,"subscriptionResetPeriod":$periodJson,"subscriptionNextResetAt":$nextResetJson,"subscriptionUsage":$subscriptionUsageJson}"""
            .toJsonResponse()
    }
}
