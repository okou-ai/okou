package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.R as AppR
import ai.okou.android.settings.*
import android.content.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationTurnFeedbackTest : ActivityComposeFixture() {
    private fun setScaledContent(fontScale: () -> Float, content: @Composable () -> Unit) =
        compose.setContent {
            val density = Density(LocalDensity.current.density, fontScale())
            CompositionLocalProvider(LocalDensity provides density) { OkouTheme(content = content) }
        }

    private val message =
        HistoryMessage(
            "failed",
            "run",
            HistoryRole.Assistant,
            emptyList(),
            failureReason = "usage_limit",
        )
    // Keep the pair short enough to fit inline at the threshold.
    private val account = "a@b.test"
    private val data =
        FailureRecoveryData(
            RecoverySelection(CHAT_PERSONAL, "failed", "gpt-recovery", false),
            AssistantFailure.Run("failed", "usage_limit"),
            FailureClassification(FailureKind.Usage, RecoveryFramework.Codex),
            usage =
                RecoveryUsage(
                    account =
                        ModelAccountSubscription(
                            id = "account",
                            type = ModelAccountType.CODEX_OAUTH_TOKEN,
                            framework = ModelAccountFramework.CODEX,
                            createdAt = CHAT_DATE,
                            updatedAt = CHAT_DATE,
                            accountEmail = account,
                            subscriptionResetCredits = 2,
                            needsReconnect = false,
                            lastRefreshErrorCode = null,
                        ),
                ),
        )

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun recoveryDetailsStackBelow312DpOrAboveFontScale13() {
        val width = mutableStateOf(312.dp)
        val fontScale = mutableStateOf(1.3f)
        setScaledContent({ fontScale.value }) {
            Box(Modifier.width(width.value)) {
                ConversationFailureCard(message, information = { RecoveryInformation(data) })
            }
        }
        val label = unmergedText("Model account")
        val value = unmergedText(account)
        val nextLabel = unmergedText("Resets available")
        val regularLabel = label.bounds()
        val regularValue = value.bounds()
        assertEquals(12.dp, regularValue.left - regularLabel.right)
        // iOS `OkouValueRow`: the label and its value share one vertical centre.
        val expected = (regularLabel.top + regularLabel.bottom).value / 2f
        assertEquals(expected, (regularValue.top + regularValue.bottom).value / 2f, 1f)
        assertEquals(8.dp, nextLabel.bounds().top - maxOf(regularLabel.bottom, regularValue.bottom))
        fun assertStacked() {
            val stackedLabel = label.bounds()
            val stackedValue = value.bounds()
            assertEquals(2.dp, stackedValue.top - stackedLabel.bottom)
            assertEquals(stackedLabel.left, stackedValue.left)
            assertEquals(8.dp, nextLabel.bounds().top - stackedValue.bottom)
        }
        for ((nextWidth, nextScale) in listOf(311.dp to 1f, 312.dp to 1.31f)) {
            onIdle {
                width.value = nextWidth
                fontScale.value = nextScale
            }
            assertStacked()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h700dp")
    fun theUsageSummaryTakesThePlaceOfRecoveryWithoutMovingTheNextMessage() {
        var historical by mutableStateOf(false)
        var notice by mutableStateOf<ActionStatusNote?>(null)
        var large by mutableStateOf(false)
        setScaledContent({ if (large) 2f else 1f }) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (historical) ConversationFailureCard(message)
                else {
                    ConversationFailureCard(
                        message,
                        notice = notice,
                        information = { RecoveryInformation(data) },
                    ) {
                        ConversationActionButtons {
                            OkouActionButton("Switch model", onClick = {})
                            OkouActionButton("Try again", onClick = {})
                        }
                    }
                }
                Spacer(Modifier.size(8.dp).testTag("after"))
            }
        }

        val title = text("Model provider limit reached")
        val card = tag("conversation_failure_card")
        val next = tag("after")
        for (largeType in listOf(false, true)) {
            onIdle {
                large = largeType
                historical = false
            }
            val frame = card.bounds()
            val position = next.bounds().top
            val heading = title.bounds().top
            val retry = text("Try again").displayedBounds()
            val facts = unmergedText("Model account").bounds()
            if (largeType) {
                assertTrue(retry.bottom <= facts.top)
                unmergedText("2").performScrollTo().assertIsDisplayed()
                onIdle { notice = ActionStatusNote(AppR.string.recovery_failed, error = true) }
                text("Couldn’t finish recovery.", substring = true).assertIsDisplayed()
                text("Try again").performScrollTo().assertIsDisplayed()
                assertEquals(heading, title.bounds().top)
                assertEquals(position, next.bounds().top)
            } else {
                assertTrue(facts.bottom <= retry.top)
            }
            onIdle { historical = true }
            assertEquals(frame, card.bounds())
            assertEquals(position, next.bounds().top)
            assertTrue(title.bounds().top > heading)
            assertMissing("Switch model", "Try again", "Model account", account)
        }
    }

    @Test
    fun completionTimeRefreshesOnTimeZoneAndHourCycleChanges() {
        val completedAt = Instant.parse("2026-02-02T18:30:00Z").toEpochMilli()
        checkTimestampRefresh(compose.activity.applicationContext) {
            compose.setOkouContent {
                ConversationCompletionRow(completedAtMillis = completedAt, phraseSeed = 0)
            }
        }
    }

    @Test
    fun completionEndsEightDpUnderItsFinishMark() {
        compose.setOkouContent { ConversationCompletionRow(null, phraseSeed = 0) }
        val mark = tag("conversation_finish_mark").bounds()
        assertEquals(8.dp, tag(ConversationCompletionKey).bounds().bottom - mark.bottom)
    }
}
