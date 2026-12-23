package ai.okou.android.chat

import ai.okou.android.LocalActivityDates
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConversationDaysTest {
    private val now = millis("2026-12-22T09:00:00Z")

    @Test
    fun aChatThatBeginsTodayNamesNoDay() {
        val labels = labels(prompt("a", "2026-12-22T08:00:00Z"), reply("b", "2026-12-22T08:01:00Z"))
        assertEquals(emptyMap<String, String>(), labels)
    }

    @Test
    fun eachNewDayIsNamedOnceOnItsFirstMessageAndTodayFollowsYesterday() {
        val labels =
            labels(
                prompt("old", "2026-12-18T08:00:00Z"),
                reply("old-reply", "2026-12-18T08:01:00Z"),
                prompt("yesterday", "2026-12-21T08:00:00Z"),
                reply("late", "2026-12-22T00:10:00Z"),
                prompt("today", "2026-12-22T08:00:00Z"),
            )
        assertEquals(
            mapOf("old" to "Dec 18", "yesterday" to "Yesterday", "late" to "Today"),
            labels,
        )
    }

    @Test
    fun todayStaysUnnamedAfterAnOlderDay() {
        val labels =
            labels(prompt("old", "2026-12-18T08:00:00Z"), prompt("a", "2026-12-22T08:00:00Z"))
        assertEquals(mapOf("old" to "Dec 18"), labels)
    }

    @Test
    fun aStreamingReplyBelongsToToday() {
        val streaming = reply("live", null, streaming = true)
        val labels = labels(prompt("yesterday", "2026-12-21T23:59:00Z"), streaming)
        assertEquals(mapOf("yesterday" to "Yesterday", "live" to "Today"), labels)
    }

    /** Label by message id, for messages given oldest first. */
    private fun labels(vararg messages: ConversationMessage): Map<String, String> {
        val dates =
            LocalActivityDates(
                now,
                TimeZone.getTimeZone("UTC"),
                SimpleDateFormat("HH:mm", Locale.US),
                SimpleDateFormat("MMM d, yyyy", Locale.US),
                SimpleDateFormat("MMM d", Locale.US),
                "Today",
                "Yesterday",
            )
        val ids = messages.associate { it.key to it.message.id }
        return conversationDayLabels(messages.reversed(), dates, now).mapKeys { (key, _) ->
            ids.getValue(key)
        }
    }

    private fun prompt(id: String, at: String) = message(id, HistoryRole.User, at)

    private fun reply(id: String, at: String?, streaming: Boolean = false) =
        message(id, HistoryRole.Assistant, at, streaming)

    private fun message(id: String, role: HistoryRole, at: String?, streaming: Boolean = false) =
        ConversationMessage(
            HistoryMessage(
                id,
                "run",
                role,
                listOf(HistoryBlock(HistoryBlockKind.Text, id)),
                streaming = streaming,
                occurredAtMillis = at?.let(::millis),
            ),
        )

    private fun millis(at: String) = Instant.parse(at).toEpochMilli()
}
