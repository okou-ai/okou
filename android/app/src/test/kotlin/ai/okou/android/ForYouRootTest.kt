package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.composer.R as ComposerR
import ai.okou.android.feature.foryou.R as ForYouR
import ai.okou.android.foryou.*
import android.content.ClipData
import android.content.pm.ProviderInfo
import android.net.Uri
import android.text.format.Formatter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowContentResolver

@Config(qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ForYouChromeAndNavigationRootTest : ForYouRootFixture() {
    private val notesAttachment
        get() = desc("notes.txt")

    @Test
    @KeyboardInput
    fun sourceReturnRestoresSourceButtonFocusAfterPredictiveBackCommit() {
        openFeed()
        val source = sourceChip
        source.performScrollTo().focus(assertSuccess = false)
        source.assertIsFocused().press(Key.Enter)
        val conversation = tag("conversation")
        compose.waitUntil(10_000) { conversation.fetchSemanticsNodeOrNull() != null }
        val back = PredictiveBackGesture(compose)
        back.start()
        back.cancel()
        conversation.assertIsDisplayed()
        back.assertSlides(conversation)
        back.commit()
        awaitText(FIRST_SUGGESTION_TITLE)
        conversation.assertDoesNotExist()
        sourceChip.assertIsFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideForYouStaysStillUntilBackReleases() {
        openFeed()
        val title = text(FIRST_SUGGESTION_TITLE)
        val bounds = title.bounds()
        val backGesture = PredictiveBackGesture(compose)
        backGesture.start()
        assertEquals(bounds, title.bounds())
        backGesture.commit()
        assertDisplayedWithout(tag("chat_list"), title)
    }

    @Test
    fun lostResponseKeepsTheDraftLockedUntilTheSameMessageIsConfirmed() {
        val fixture = feed.composer
        ComposerWorkflowApiFixture(fixture)
        fixture.disconnectSend = true
        fixture.inputDisposition = "unavailable"
        val readLatches = List(2) { CountDownLatch(1) }
        val releases = List(2) { CountDownLatch(1) }
        val reads = AtomicInteger()
        fixture.beforeInputStatusReturn = {
            val idx = reads.getAndIncrement()
            if (idx < 2) {
                readLatches[idx].countDown()
                releases[idx].await()
            }
        }
        releaseLatches(*releases.toTypedArray()) {
            startDirectionDraft(withAttachment = true)
            closeDirection()
            openDirectionEditor()
            input.assertTextContains(SUGGESTION_NOTE)
            val options = optionsButton.assertIsEnabled()
            val optionsBounds = options.bounds()
            val inputBounds = input.bounds()
            val originalTap =
                checkNotNull(send.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            send.clickAndExpect { waitUntilMainIdle(200) { readLatches[0].count == 0L } }
            assertChecking()
            assertEquals(optionsBounds, options.bounds())
            assertEquals(inputBounds, input.bounds())
            onIdle {
                val _ = originalTap()
            }
            assertEquals(1, sentRequests().size)
            fixture.rejectSend = true
            releases[0].countDown()
            waitUntilMainIdle(200) { readLatches[1].count == 0L }
            assertChecking()
            fixture.rejectSend = false
            fixture.disconnectSend = false
            fixture.inputDisposition = "queued"
        }
        awaitText(NEXT_SUGGESTION_TITLE)
        input.assertDoesNotExist()
        assertNoSnackbar()
        val attempts = sentRequests()
        assertEquals(3, attempts.size)
        assertEquals(1, attempts.distinct().size)
        val (event, accepted) = fixture.inputs.entries.single()
        val statusPaths =
            fixture.requests.mapNotNull {
                it.path?.takeIf { p -> p.endsWith("/status") && "/inputs/" in p }
            }
        val expectedList = List(2) { "/api/chat-threads/$CHAT_PERSONAL/inputs/$event/status" }
        assertEquals(expectedList, statusPaths)
        assertEquals(CHAT_PERSONAL, accepted.str("threadId"))
        assertEquals(SUGGESTION_NOTE, accepted.note())
        assertTrue(accepted.parts().first().str("text").contains(FIRST_SUGGESTION))
        assertTrue(feed.consumes.isEmpty())
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h800dp")
    fun tappingOutsideKeepsAFileOnlyDirectionOpenDuringAndAfterTheRead() {
        openFeed()
        openDirectionEditor()
        val gate = LatchGate()
        val provider =
            object : StubContentProvider() {
                override fun getType(uri: Uri): String {
                    gate.hold(30)
                    return "text/plain"
                }
            }
        fun checkOutsideTap() {
            input.assertIsFocused().assertRawDraft("")
            tapBesideCard()
            input.assertIsDisplayed().assertIsNotFocused()
            send.assertIsNotEnabled()
        }
        addUploadedAttachment { uri ->
            val authority = checkNotNull(uri.authority)
            provider.attachInfo(application, ProviderInfo().apply { this.authority = authority })
            ShadowContentResolver.registerProviderInternal(authority, provider)
            releaseLatches(gate.release) {
                compose.activity.clipboardManager().setPrimaryClip(ClipData.newRawUri("notes", uri))
                input.performSemanticsAction(SemanticsActions.PasteText)
                waitUntilMainIdle { gate.started.count == 0L }
                checkOutsideTap()
            }
        }
        input.performClick()
        checkOutsideTap()
        notesAttachment.assertIsDisplayed()
    }

    private fun startDirectionDraft(
        destination: String? = "Personal chat",
        withAttachment: Boolean = false,
        checkFocus: Boolean = false,
    ) {
        openFeed()
        openDirectionEditor(destination)
        if (checkFocus) input.assertIsFocused()
        input.performTextInput(SUGGESTION_NOTE)
        if (withAttachment) {
            val target = ComposerTarget(suggestionId = FIRST_SUGGESTION)
            addUploadedAttachment { uri ->
                withComposer { it.addAttachments(DraftInput(target.key), listOf(uri)) }
            }
        }
    }

    private fun overrideChatResponse(handler: (RecordedRequest) -> MockResponse?): () -> Unit {
        val chat = feed.composer.chats
        val previous = chat.commandResponse
        chat.commandResponse = { req -> handler(req) ?: previous(req) }
        return { chat.commandResponse = previous }
    }

    private fun <T> withComposer(block: (ChatComposerModel) -> T) = onIdle {
        val session = compose.activity.sessionModel()
        block(checkNotNull(session.uiState.value.ready?.composer))
    }

    private fun assertChecking() {
        assertNoSnackbar()
        text(str(UiR.string.okou_retry)).assertDoesNotExist()
        awaitDestination("Personal chat")
        input.assertIsNotEnabled().assertTextContains(SUGGESTION_NOTE)
        send.assertIsNotEnabled()
        optionsButton.assertIsDisplayed().assertIsNotEnabled()
        notesAttachment.assertIsDisplayed()
        desc(str(ComposerR.string.chat_attachment_remove, "notes.txt")).assertIsNotEnabled()
    }

    private fun sentRequests() =
        feed.composer.requests
            .filter { it.path == "/api/chat/events" }
            .map { it.body.clone().readUtf8() }

    private fun JsonObject.note() =
        parts()
            .single { it.str("type") == "feedback" }
            .getValue("note")
            .jsonArray
            .single()
            .jsonObject
            .str("text")

    private fun addUploadedAttachment(select: (Uri) -> Unit) {
        val upload = feed.composer.chats.server.url("/put/notes")
        val content = "Interview notes".toByteArray()
        val meta =
            """"id":"$CHAT_EVENT","filename":"notes.txt","contentType":"text/plain","size":${content.size},"url":"/artifacts/66666666666646668666666666666666.txt""""
        val _ = overrideChatResponse { req ->
            when (req.path) {
                "/api/uploads/prepare" ->
                    """{$meta,"uploadUrl":"$upload","uploadHeaders":{}}""".toJsonResponse()
                "/put/notes" -> "".toJsonResponse()
                "/api/uploads/complete" -> "{$meta}".toJsonResponse()
                else -> null
            }
        }
        val uri = Uri.parse("content://test-document/notes.txt")
        shadowOf(application.contentResolver).registerInputStream(uri, content.inputStream())
        select(uri)
        notesAttachment.awaitStateDescription(
            Formatter.formatShortFileSize(compose.activity, content.size.toLong()),
        )
        notesAttachment.assertIsDisplayed()
    }
}

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ForYouRootTest : ForYouRootFixture() {
    @Test
    fun aClickRetainedFromThePreviousCardCannotSubmitFeedbackForTheCurrentCard() {
        openFeed()
        val model = compose.runOnIdle { forYouModel() }
        dockDismiss.performClick()
        val later = text(label(ForYouR.string.for_you_later)).performScrollTo()
        val laterClick =
            checkNotNull(later.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        // Later settles the first card; a second Later from the same panel arrives once the next
        // card is in front, before recomposition can update the click targets.
        compose.runWithManualClock {
            compose.runOnIdle { assertTrue(laterClick()) }
            waitUntilMainIdle {
                val state = model.state.value
                state.currentSuggestion?.id == NEXT_SUGGESTION && !state.busy
            }
            compose.runOnIdle { assertTrue(laterClick()) }
        }
        awaitText(NEXT_SUGGESTION_TITLE)
        dockDismiss.performClick()
        text(label(ForYouR.string.for_you_feedback_done)).scrollAndClick()
        awaitText(label(ForYouR.string.for_you_automation_paused))
        assertNoSnackbar()
        assertEquals(
            listOf(FIRST_SUGGESTION to "later", NEXT_SUGGESTION to "already_done"),
            feed.feedback.map { it.getValue("snapshot").jsonObject.str("id") to it.str("kind") },
        )
    }

    @Test
    fun aLateSourceReadCannotRestoreAConfirmedRemovedChat() {
        val earlierLookup = CompletableDeferred<Job>()
        val releaseEarlierLookup = CompletableDeferred<Unit>()
        application.afterSourceResponse = { source ->
            if (source != null && earlierLookup.complete(currentCoroutineContext().job))
                releaseEarlierLookup.await()
        }
        val source = sourceChip
        completeOnExit(releaseEarlierLookup) {
            openFeed()
            waitUntilMainIdle { earlierLookup.isCompleted }
            feed.missingSource = true
            source.scrollAndClick()
            awaitText(label(ForYouR.string.for_you_chat_failed))
            text(label(UiR.string.okou_retry)).assertDoesNotExist()
            assertMissing(source, text("Continue in the original chat"))
        }
        val earlierJob = runBlocking { earlierLookup.await() }
        waitUntilMainIdle { earlierJob.isCompleted }
        source.assertDoesNotExist()
        text("Start a new chat and send").assertExists()
    }

    @Test
    fun deletedCustomTargetCreatesAChatAndKeepsTheWorkspaceDraft() {
        val fixture = feed
        val path = "/api/chat-drafts/composer"
        val workspaceDraft = ai.okou.android.chat.plainDraftDocument("Keep these notes")
        fixture.composer.drafts[path] = workspaceDraft
        openFeed()
        dockWrite.clickAndExpect { awaitDestination("Personal chat") }
        tag("message_input").performTextInput(SUGGESTION_NOTE)
        fixture.missingSource = true
        desc(label(UiR.string.composer_send)).clickAndExpect { awaitText(NEXT_SUGGESTION_TITLE) }
        val thread = fixture.composer.created.single().getValue("clientThreadId")
        assertEquals(thread, fixture.composer.inputs.values.single()["threadId"])
        assertEquals(workspaceDraft, fixture.composer.drafts[path])
    }
}

@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ForYouDirectionRootTest : ForYouRootFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun changingOnlyTheBackgroundRejectsTheOldSendAndKeepsTheNote() {
        openFeed()
        openDirectionEditor()
        input.performTextInput(SUGGESTION_NOTE)
        val previousSend = send.clickAction()
        val quote = "The latest interviews highlighted notification settings."
        compose.runWithManualClock {
            val model = refreshDirectionQuote(quote)
            onIdle {
                assertTrue(previousSend())
                assertFalse(model.state.value.busy)
            }
        }

        input.assertTextContains(SUGGESTION_NOTE)
        assertTrue(feed.composer.inputs.isEmpty())
        send.assertIsEnabled().clickAndExpect { awaitText(NEXT_SUGGESTION_TITLE) }
        val accepted = feed.composer.inputs.values.single()
        assertEquals(CHAT_PERSONAL, accepted.str("threadId"))
        assertEquals(SUGGESTION_NOTE, accepted.str("prompt"))
        assertEquals(quote, accepted.parts()[1].str("quote"))
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun aNewBackgroundRequiresANewAttachmentConfirmation() {
        openFeed()
        openDirectionEditor()
        input.performTextInput(SUGGESTION_NOTE)
        val attachment = addUnreadableDirectionAttachment()
        val title = str(ComposerR.string.composer_skip_attachments_title)
        val confirm = text(str(ComposerR.string.composer_skip_attachments_send))
        send.clickAndExpect { awaitText(title) }
        confirm.assertIsEnabled()

        val quote = "Use the revised setup notes."
        refreshDirectionQuote(quote)
        waitGone(hasText(title), 8_000)
        confirm.assertDoesNotExist()
        input.assertTextContains(SUGGESTION_NOTE)
        attachment.assertIsDisplayed()
        assertTrue(feed.composer.requests.none { it.path == "/api/chat/events" })

        send.clickAndExpect { awaitText(title) }
        confirm.clickAndExpect { awaitText(NEXT_SUGGESTION_TITLE) }
        val accepted = feed.composer.inputs.values.single()
        assertEquals(quote, accepted.parts()[1].str("quote"))
        assertEquals(SUGGESTION_NOTE, accepted.str("prompt"))
        assertTrue(accepted.parts().none { it.str("type") == "file" })
    }

    private fun refreshDirectionQuote(quote: String): ForYouModel {
        val previous = compose.runOnIdle { forYouModel().state.value.currentSuggestion }
        feed.revisedDirectionQuote = quote
        val model = reloadFeed()
        waitUntilMainIdle { model.state.value.currentSuggestion != previous }
        return model
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun aRetainedPresetClickCannotSendAnOutdatedOption() {
        val fixture = feed
        fixture.firstPresetThread = null
        openFeed()
        val option = node(hasText("Continue in the original chat") and isEnabled())
        option.performScrollTo()
        val outdatedClick =
            checkNotNull(option.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        fixture.firstPresetThread = CHAT_PERSONAL
        fixture.firstSuggestionTitle = "Updated interview follow-up"
        // Deliver the old click after the model refreshes but before recomposition rebinds it.
        compose.runWithManualClock {
            val model = reloadFeed()
            waitUntilMainIdle {
                model.state.value.currentSuggestion?.title == fixture.firstSuggestionTitle
            }
            text(FIRST_SUGGESTION_TITLE).assertExists()
            compose.runOnIdle { assertTrue(outdatedClick()) }
        }
        awaitText(fixture.firstSuggestionTitle)
        compose.waitUntil(10_000) { option.fetchSemanticsNodeOrNull() != null }
        assertTrue(fixture.consumes.isEmpty())
        option.scrollAndClick()
        waitUntilMainIdle { fixture.consumes.isNotEmpty() || fixture.composer.inputs.isNotEmpty() }
        assertAllTrue(fixture.composer.inputs.isEmpty(), fixture.composer.created.isEmpty())
        awaitConversation("Personal chat")
        input.assertTextContains("Sort the interview notes into next steps.")
    }

    private fun addUnreadableDirectionAttachment(): SemanticsNodeInteraction {
        val selection = Uri.parse("content://unavailable-test-document/unavailable.txt")
        shadowOf(application.contentResolver)
            .registerInputStream(
                selection,
                object : InputStream() {
                    override fun read(): Int = throw IOException("The file is unreadable")
                },
            )
        val target = ComposerTarget(threadId = CHAT_PERSONAL, suggestionId = FIRST_SUGGESTION)
        onIdle {
            checkNotNull(compose.activity.sessionModel().uiState.value.ready?.composer)
                .addAttachments(DraftInput(target.key), listOf(selection))
        }
        val attachment = desc("unavailable.txt")
        attachment.awaitStateDescription(label(ComposerR.string.chat_attachment_unavailable))
        return attachment
    }
}
