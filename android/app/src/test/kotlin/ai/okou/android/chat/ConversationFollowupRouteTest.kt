package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.auth.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class ConversationFollowupRouteTest : ConversationRouteTestFixture() {
    @Test
    fun inlineOptionsRetireAnInFlightSuggestionForTheSameInput() {
        fixture.setHistoryEvents(CHAT_PERSONAL, completedTurn(1, "Choose.", PlanOptionsFence))
        val enabled = mutableStateOf(true)
        val requests = AtomicInteger()
        val delayed = CountDownLatch(1)
        fixture.followup = {
            val attempt = requests.incrementAndGet()
            if (attempt == 1)
                check(delayed.await(5, TimeUnit.SECONDS)) { "The card did not replace the code" }
            followupResponse("Suggestion $attempt")
        }
        releaseLatches(delayed) {
            val _ = openConversation(chatFormsEnabled = enabled) {}
            tag("conversation_finish_mark").assertIsDisplayed()
            assertEquals(0, requests.get())
            onIdle { enabled.value = false }
            waitIdle("follow-up request started for ordinary code", 5_000) { requests.get() == 1 }
            onIdle { enabled.value = true }
            onIdle { assertNull(composerLink.followup) }
        }
        // Returning to ordinary code must not reuse the request retired by the card.
        onIdle { enabled.value = false }
        awaitSuggestion("Suggestion 2")
        assertEquals(2, requests.get())
    }

    @Test
    fun narrowWidthAt200PercentFontScaleKeepsChooseFileWithinCardBounds() {
        compose.setOkouContent {
            val base = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(base.density, fontScale = 2f),
                LocalConversationAttachmentPicker provides {},
            ) {
                GmailAttachmentCard(modifier = Modifier.width(320.dp))
            }
        }
        val cardBounds = tag("gmail-attachment-card").bounds()
        val matcher =
            hasTestTag("gmail-attachment-choose-file") and
                hasClickAction() and
                inTag("gmail-attachment-card")
        val buttonBounds = node(matcher).bounds()
        assertTrue(buttonBounds.right <= cardBounds.right + 1.dp)
        assertTrue(buttonBounds.bottom <= cardBounds.bottom + 1.dp)
    }

    private fun eventId(sequence: Int) = scrollEventId(sequence.toLong())

    private fun followupResponse(
        prompt: String,
        userEventId: String = eventId(1),
        kind: String = "talk",
    ) =
        """{"userEventId":"$userEventId","followup":{"prompt":"$prompt","kind":"$kind"},"status":"available"}"""
            .toJsonResponse()

    private fun completedTurn(first: Int, input: String, reply: String, run: String = HISTORY_RUN) =
        listOf(
            promptEventWire(eventId(first), first.toLong(), input, run = run),
            replyEventWire(eventId(first + 1), first + 1L, reply, run = run),
            completedEventWire(eventId(first + 2), first + 2L, run = run),
        )

    private val composerLink = ConversationRunControlBridge()

    private fun awaitSuggestion(prompt: String) =
        compose.waitUntil("the composer is offered $prompt", 5_000) {
            onIdle { composerLink.followup == prompt }
        }

    private fun openConversation(
        readVisit: State<ConversationReadSession?>? = null,
        showing: State<Boolean>? = null,
        chatFormsEnabled: State<Boolean>? = null,
        onFollowup: ((String) -> Unit)? = null,
    ): WorkspaceChatModels = openRoute { model, list ->
        OkouTheme {
            if (showing?.value != false)
                ConversationRoute(
                    model.history,
                    CHAT_PERSONAL,
                    rememberWorkspaceConversationThreadState(list, CHAT_PERSONAL),
                    runControlHost = composerLink,
                    readVisit = readVisit,
                    chatFormsEnabled = chatFormsEnabled?.value == true,
                    onFollowup = onFollowup,
                )
        }
    }
}
