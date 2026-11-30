package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ComposerJournalStore
import android.os.Looper
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

class ForYouRootApplication : TestOkouApplication() {
    internal val feed = ForYouApiFixture()

    override fun onCreate() {
        chatService = feed.composer.service
        composerService = feed.composer.service
        forYouService = feed.service
        journalStore =
            ComposerJournalStore(this, noBackupFilesDir.resolve("feed-${UUID.randomUUID()}"))
        super.onCreate()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(application = ForYouRootApplication::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ForYouRootTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val feed
        get() = (compose.activity.application as ForYouRootApplication).feed

    @After
    fun close() {
        val fixture = feed
        val jobs = compose.runOnIdle {
            ViewModelProvider(compose.activity)[SessionModel::class.java]
                .uiState
                .value
                .ready
                ?.let { ready ->
                    listOfNotNull(
                        ready.chats.viewModelScope.coroutineContext[Job],
                        ready.composer.viewModelScope.coroutineContext[Job],
                        ready.forYou?.viewModelScope?.coroutineContext?.get(Job),
                    )
                }
                .orEmpty()
        }
        fixture.use {
            compose.activityRule.scenario.close()
            compose.waitUntil(10_000) { jobs.all { it.isCompleted } }
        }
    }

    @Test
    fun inboxCountFollowsVisibleCardsAndBackKeepsPosition() {
        val fixture = feed
        compose.waitUntil(10_000) {
            compose.onNodeWithTag("for_you_entry").fetchSemanticsNodeOrNull()?.config?.getOrElse(
                SemanticsProperties.StateDescription,
            ) {
                ""
            } == "3 unread cards"
        }
        assertEquals(0, fixture.listVisits)
        assertTrue(fixture.reads.isEmpty())
        compose.onNodeWithTag("for_you_entry").performClick()
        awaitText(FIRST_SUGGESTION_TITLE)
        compose.waitUntil(10_000) { fixture.reads == listOf(FIRST_SUGGESTION) }
        compose.onNodeWithContentDescription(label(R.string.for_you_next)).performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        compose.waitUntil(10_000) { fixture.reads == listOf(FIRST_SUGGESTION, NEXT_SUGGESTION) }
        compose.onNodeWithContentDescription(label(R.string.back)).performClick()
        compose.waitUntil(10_000) {
            compose.onNodeWithTag("for_you_entry").fetchSemanticsNodeOrNull()?.config?.getOrElse(
                SemanticsProperties.StateDescription,
            ) {
                ""
            } == "1 unread card"
        }
        compose
            .onNodeWithTag("for_you_entry")
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "1 unread card"),
            )
            .performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        assertEquals(listOf(FIRST_SUGGESTION, NEXT_SUGGESTION), fixture.reads)
    }

    @Test
    fun deletedCustomTargetCreatesAChatAndKeepsTheWorkspaceDraft() {
        val fixture = feed
        val path = "/api/chat-drafts/composer"
        val workspaceDraft = ai.okou.android.chat.plainDraftDocument("Keep these notes")
        fixture.composer.drafts[path] = workspaceDraft
        openFeed()
        compose.onNodeWithText(label(R.string.for_you_write)).performScrollTo().performClick()
        awaitText(label(R.string.for_you_target, "Personal chat"))
        compose.onNodeWithTag("message_input").performTextInput(SUGGESTION_NOTE)
        fixture.missingSource = true
        compose.onNodeWithContentDescription(label(R.string.composer_send)).performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        val thread = fixture.composer.created.single().getValue("clientThreadId")
        assertEquals(thread, fixture.composer.inputs.values.single()["threadId"])
        assertEquals(workspaceDraft, fixture.composer.drafts[path])
    }

    @Test
    fun feedbackRestoresFocusAndReusesReceiptIdAfterFailure() = withHardwareKeyboard {
        val fixture = feed
        fixture.failFeedback = true
        openFeed()
        val feedback = compose.onNodeWithText(label(R.string.for_you_feedback))
        feedback.performScrollTo().pressEnter()
        awaitText(label(R.string.for_you_feedback_title))
        compose.onNodeWithText(label(R.string.settings_cancel)).performScrollTo().pressEnter()
        feedback.assertIsFocused()
        // The title can remain above the viewport when the trigger was scrolled into view.
        compose.onNodeWithText(FIRST_SUGGESTION_TITLE).assertExists()
        assertTrue(fixture.feedback.isEmpty())
        feedback.performKeyInput { pressKey(Key.Enter) }
        compose
            .onNodeWithText(label(R.string.for_you_feedback_done))
            .performScrollTo()
            .performClick()
        awaitText(label(R.string.for_you_action_failed))
        fixture.failFeedback = false
        compose.onNodeWithText(label(R.string.retry)).performScrollTo().performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        assertEquals(2, fixture.feedback.size)
        assertEquals(fixture.feedback[0], fixture.feedback[1])
        assertNotNull(fixture.feedback[0]["snapshot"])
    }

    @Test
    fun customDirectionKeepsNoteAndRepairsFeedReceiptWithTheOriginalInput() {
        val fixture = feed
        fixture.composer.disconnectSend = true
        openFeed()
        val action = label(R.string.for_you_write)
        compose.onNodeWithText(action).performScrollTo().performClick()
        awaitText(label(R.string.for_you_target, "Personal chat"))
        compose.onNodeWithTag("message_input").performTextInput(SUGGESTION_NOTE)
        compose.onNodeWithContentDescription(label(R.string.for_you_hide_editor)).performClick()
        compose.onNodeWithText(action).performScrollTo().performClick()
        compose.onNodeWithTag("message_input").assertTextContains(SUGGESTION_NOTE)
        compose.onNodeWithContentDescription(label(R.string.composer_send)).performClick()
        awaitText(label(R.string.for_you_action_failed))
        fixture.composer.disconnectSend = false
        compose.onNodeWithText(label(R.string.retry)).performClick()
        awaitText(NEXT_SUGGESTION_TITLE)
        val send = fixture.composer.inputs.values.single()
        assertEquals(CHAT_PERSONAL, send.getValue("threadId").jsonPrimitive.content)
        val parts = send.getValue("userMessage").jsonObject.getValue("parts").jsonArray
        assertTrue(
            parts[0].jsonObject.getValue("text").jsonPrimitive.content.contains(FIRST_SUGGESTION),
        )
        assertEquals(
            SUGGESTION_NOTE,
            parts[1]
                .jsonObject
                .getValue("note")
                .jsonArray
                .single()
                .jsonObject
                .getValue("text")
                .jsonPrimitive
                .content,
        )
        assertTrue(fixture.consumes.isEmpty())
        val attempts = fixture.composer.requests.filter { it.path == "/api/chat/events" }
        assertEquals(2, attempts.size)
        assertEquals(attempts[0].body.clone().readUtf8(), attempts[1].body.clone().readUtf8())
    }

    @Test
    fun presetPreparesExistingDraftWithItsReferences() {
        val fixture = feed
        val path = "/api/chat-threads/$CHAT_PERSONAL/draft"
        fixture.composer.drafts[path] =
            kotlinx.serialization.json.Json.parseToJsonElement(
                    """
            {"draftUserMessage":{"version":1,"parts":[
              {"type":"text","text":"My next step"},
              {"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":"Project chat"},
              {"type":"file","fileId":"$CHAT_EVENT","filenameSnapshot":"notes.txt","contentType":"text/plain"}
            ]},"draftAttachments":[{"id":"$CHAT_EVENT","filename":"notes.txt","contentType":"text/plain","size":35,"url":"https://static.example.test/notes.txt"}]}
            """
                        .trimIndent(),
                )
                .jsonObject
        openFeed()
        compose.onNodeWithText("Continue in the original chat").performScrollTo().performClick()
        awaitText("Personal chat")
        compose
            .onNodeWithTag("message_input")
            .assertTextContains(
                "Sort the interview notes into next steps.\n\nMy next step",
            )
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            fixture.composer.drafts[path].toString().contains("Sort the interview notes")
        }
        val merged = checkNotNull(fixture.composer.drafts[path])
        assertTrue(merged.toString().contains("chat_thread"))
        assertTrue(merged.toString().contains("notes.txt"))
        assertEquals(1, fixture.consumes.size)
        assertTrue(fixture.composer.inputs.isEmpty())
    }

    private fun openFeed() {
        compose.waitUntil(10_000) {
            compose.onNodeWithTag("for_you_entry").fetchSemanticsNodeOrNull() != null
        }
        compose.onNodeWithTag("for_you_entry").performClick()
        awaitText(FIRST_SUGGESTION_TITLE)
    }

    private fun withHardwareKeyboard(run: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            run()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    private fun SemanticsNodeInteraction.pressEnter() =
        performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused().performKeyInput {
            pressKey(Key.Enter)
        }

    private fun label(id: Int, vararg args: Any) = compose.activity.getString(id, *args)

    private fun awaitText(text: String) {
        compose.waitUntil(10_000) {
            compose.onNodeWithText(text).fetchSemanticsNodeOrNull() != null
        }
        compose.onNodeWithText(text).assertIsDisplayed()
    }
}

private fun androidx.compose.ui.test.SemanticsNodeInteraction.fetchSemanticsNodeOrNull() =
    try {
        fetchSemanticsNode()
    } catch (_: AssertionError) {
        null
    }
