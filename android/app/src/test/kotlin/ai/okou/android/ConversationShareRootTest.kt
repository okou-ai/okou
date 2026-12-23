package ai.okou.android

import ai.okou.android.api.generated.CreateConversationShareRequestAudience
import ai.okou.android.api.generated.UpdateConversationShareVisibilityRequestAudience
import ai.okou.android.chat.HistoryEvent
import ai.okou.android.chat.conversationShareUrl
import ai.okou.android.chat.recapEvent
import ai.okou.android.push.NotificationDestination
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.provider.Settings
import android.view.KeyEvent
import androidx.activity.ComponentDialog
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h780dp",
    application = ChatListDraftApplication::class,
)
internal class ConversationShareRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun backFromShareSelectionClosesTheSelectionOnRelease() {
        startSelection()
        val selection = text("0 selected").assertIsDisplayed()
        val bounds = selection.bounds()
        val back = PredictiveBackGesture(compose)
        back.start()
        assertEquals(bounds, selection.bounds())
        back.commit()
        selection.assertDoesNotExist()
        tag("conversation").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h720dp")
    fun narrowChatOffersItsModelInTheComposerOnlyOutsideShareSelection() {
        ConversationShareApiFixture(app.fixture)
        DefaultModelApiFixture(app.fixture)
        openConversation()
        val selector = hasTestTag("composer-model")
        tag("message_input").performClick()
        waitExists(selector and isEnabled())
        compose.onNode(selector).assertIsDisplayed()
        startShareSelection()
        compose.onNode(selector).assertDoesNotExist()
        text("0 selected").assertIsDisplayed()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        tag("message_input").performClick()
        waitExists(selector and isEnabled())
        compose.onNode(selector).performClick()
        waitExists(hasTestTag("model-picker"))
    }

    @Test
    @Config(sdk = [32, 35], shadows = [ConversationClipboardShadow::class])
    fun copyingAConversationLinkKeepsThePanelUsableAfterRejection() {
        if (Build.VERSION.SDK_INT == 32) {
            shadowOf(app)
                .grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        }
        val sharing = openReplyLink()
        val url = conversationShareUrl(checkNotNull(sharing.creates.single().id)).toString()
        val clipboard = compose.runOnIdle {
            checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java)).apply {
                setPrimaryClip(ClipData.newPlainText(null, "previous"))
            }
        }
        val shadow = Shadow.extract<ConversationClipboardShadow>(clipboard)
        val copy = panelAction("Copy link").performScrollTo()
        val error = text("Couldn’t copy link.")
        val done = panelAction("Done")
        val doneBounds = done.bounds()
        fun tryCopy(rejection: RuntimeException?) {
            compose.runOnIdle { shadow.rejection = rejection }
            copy.performClick()
        }
        fun clipText() = compose.runOnIdle { clipboard.primaryClip?.getItemAt(0)?.text }
        tryCopy(CancellationException("Copy cancelled"))
        error.assertDoesNotExist()
        text(url).assertIsDisplayed()
        tryCopy(SecurityException("Clipboard write rejected"))
        assertShown("Couldn’t copy link.", url)
        assertEquals(doneBounds, done.bounds())
        assertEquals("previous", clipText())
        tryCopy(null)
        error.assertDoesNotExist()
        assertEquals(url, clipText())
        val confirmation = text("Link copied")
        if (Build.VERSION.SDK_INT == 32) confirmation.assertIsDisplayed()
        else confirmation.assertDoesNotExist()
    }

    @Test
    fun shareReplyPreviewsItsOwnMessagesAndReturnsToTheOriginalChat() {
        val sharing = ConversationShareApiFixture(app.fixture)
        openConversation()
        val reply = text(SHARE_ANSWER)
        val bounds = reply.bounds()
        desc("Share reply").performClick()
        assertScopeDescriptions()
        text("Select all").assertDoesNotExist()
        createAndAwaitLink()
        val created = sharing.creates.single()
        assertEquals(listOf(SHARE_QUESTION_ID, SHARE_ANSWER_ID), created.eventIds)
        assertEquals(CreateConversationShareRequestAudience.PRIVATE, created.audience)
        closeToDraft()
        assertEquals(bounds, reply.bounds())
        startShareSelection()
        listOf("Share reply", "Copy reply", "Good response", "Bad response").forEach {
            desc(it).assertDoesNotExist()
        }
    }

    @Test
    fun sharingShowsLiteralWorkspacePathsAndCopyDisclosures() =
        checkWorkspacePreviews(unsupportedNote = false)

    @Test
    fun sharingWarnsAboutSelectedUnsupportedNotesAlongsideWorkspacePaths() =
        checkWorkspacePreviews(unsupportedNote = true)

    private fun checkWorkspacePreviews(unsupportedNote: Boolean) {
        val sharing = ConversationShareApiFixture(app.fixture)
        val path = "Reports/artifacts/ab12cd34ef.pdf"
        val part =
            """{"type":"workspace_file","workspaceId":"$CHAT_PERSONAL","entryKind":"file","path":"$path"}"""
        val skill =
            """{"type":"workspace_skill","workspaceId":"$CHAT_PERSONAL","scope":"workspace","path":"internal/SKILL.md","name":"review"}"""
        val extra = if (unsupportedNote) """,{"type":"future","data":"hidden"}""" else ""
        val feedback =
            """{"type":"feedback","quote":"Next steps","note":[{"type":"text","text":"Use "},$skill$extra]}"""
        val payload = """{"userMessage":{"version":1,"parts":[$part,$feedback]}}"""
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(SHARE_QUESTION_ID, 1, type = "input.prompt", payload = payload),
                historyEventWire(SHARE_ANSWER_ID, 2, payload = """{"content":"$SHARE_ANSWER"}"""),
                historyEventWire(HISTORY_LAST_EVENT, 3, type = "run.completed", payload = "null"),
            ),
        )
        openConversation()
        assertShown("@$path", "Use /review")
        val warning = text(app.getString(R.string.conversation_share_incomplete))
        fun checkWarning() {
            if (unsupportedNote) warning.assertIsDisplayed() else warning.assertDoesNotExist()
        }
        desc("Share reply").performClick()
        awaitText("Who can view")
        text("Only me").assertIsSelected()
        checkWarning()
        assertPreviewMessages(
            app.getString(R.string.conversation_share_snapshot_hint),
            "@$path",
            "Use /review",
        )
        listOf("internal/SKILL.md", "hidden").forEach {
            text(it, substring = true).assertDoesNotExist()
        }
        panelBack().performClick()
        startShareSelection()
        text("Select all").performClick()
        checkWarning()
        tag("conversation_share_choice_$SHARE_QUESTION_ID").performClick()
        warning.assertDoesNotExist()
        assertTrue(sharing.creates.isEmpty())
    }

    @Test
    fun closingSingleReplyShareReturnsKeyboardFocusToShareReply() {
        ConversationShareApiFixture(app.fixture)
        withEnvironment(nonTouch = true) {
            openConversation()
            val trigger = desc("Share reply")
            trigger.requestFocus().assertIsFocused().performClick()
            awaitText("Who can view")
            text("Only me").assertIsFocused()
            panelBack().performClick()
            tag("conversation_share_panel").assertDoesNotExist()
            trigger.assertIsFocused()
        }
    }

    @Test
    fun sharingKeepsTheReadingPositionWhenAWorkflowReplySplitsIntoChoices() {
        ConversationShareApiFixture(app.fixture)
        val work = recapEvent(11, "Preparing")
        val card = recapEvent(12)
        val confirmation = recapEvent(13, "Workflow saved")
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            (1L..10L).map { RecoveryApiFixture.input(it) } +
                listOf(
                    work.archiveJson(),
                    card.archiveJson(),
                    confirmation.archiveJson(),
                    RecoveryApiFixture.input(14),
                    historyEventWire(
                        SHARE_ANSWER_ID,
                        15,
                        payload = """{"content":"$SHARE_ANSWER"}""",
                    ),
                    historyEventWire(
                        HISTORY_LAST_EVENT,
                        16,
                        type = "run.completed",
                        payload = "null",
                    ),
                ),
        )
        openConversation()
        tag("conversation").performScrollToKey(work.id)
        text("Workflow saved").assertIsDisplayed()
        startShareSelection()
        waitExists(hasText("Select all") and isEnabled())
        tag("conversation_share_choice_${confirmation.id}").assertIsDisplayed()
        tag("conversation_share_choice_${card.id}").assertIsDisplayed()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        text("Workflow saved").assertIsDisplayed()
    }

    @Test
    fun closingShareSelectionKeepsTheFirstWorkflowReplyInPlace() {
        ConversationShareApiFixture(app.fixture)
        val prompt = RecoveryApiFixture.input(1)
        val card = recapEvent(2)
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(prompt, card.archiveJson()) +
                (3L..18L).map { RecoveryApiFixture.input(it) } +
                listOf(
                    recapEvent(19, SHARE_ANSWER).archiveJson(),
                    historyEventWire(
                        HISTORY_LAST_EVENT,
                        20,
                        type = "run.completed",
                        payload = "null",
                    ),
                ),
        )
        openConversation()
        tag("conversation").performScrollToKey(HistoryEvent.decode(prompt).id)
        val title = text("Morning digest").assertIsDisplayed()
        val before = title.bounds()
        startShareSelection()
        waitExists(hasText("Select all") and isEnabled())
        tag("conversation_share_choice_${card.id}").assertIsDisplayed()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        awaitText("Keep this draft")
        assertEquals(before, title.assertIsDisplayed().bounds())
    }

    @Test
    fun filteringAFailedRunFromShareSelectionKeepsItsNotificationAnchorAvailable() {
        ConversationShareApiFixture(app.fixture)
        val failedRun = "43185000-0000-4000-8000-000000000001"
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                RecoveryApiFixture.input(),
                historyEventWire(SHARE_ANSWER_ID, 2, payload = """{"content":"$SHARE_ANSWER"}"""),
                historyEventWire(HISTORY_LAST_EVENT, 3, type = "run.completed", payload = "null"),
                RecoveryApiFixture.failure("provider_request_timeout", seq = 4, run = failedRun),
            ),
        )
        app.responseGate.countDown()
        val dest =
            NotificationDestination(
                userId = "user-a",
                workspaceId = "org-a",
                threadId = CHAT_PERSONAL,
                runId = failedRun,
                notificationId = "$failedRun:failed",
            )
        compose.runOnIdle { app.notificationTaps.submit(dest) }
        val failure = "The model response timed out"
        val missingRun = app.getString(R.string.chat_search_message_unavailable)
        awaitText(failure)
        text(missingRun).assertDoesNotExist()
        startShareSelection()
        waitExists(hasTestTag("conversation_share_choice_$SHARE_ANSWER_ID"), 5_000)
        assertMissing(failure, missingRun)
    }

    @Test
    fun createsALinkFromTheSelectionEditsAccessAndReturnsToTheDraft() {
        val sharing = startSelection()
        val create = tag("conversation_share_create").assertIsNotEnabled()
        text("Only selected messages are included").assertIsDisplayed()
        tag("conversation_share_choice_$SHARE_QUESTION_ID").performClick().assertIsOn()
        awaitText("1 selected")
        text("Select all").performClick()
        awaitText("2 selected")
        // The audience stands beside the button that makes the link.
        val audience = tag("conversation_share_audience").assertTextEquals("Only me")
        audience.performClick()
        text("Anyone with the link").performClick()
        audience.assertTextEquals("Anyone with the link").performClick()
        compose.onNode(hasText("Only me") and hasClickAction()).performClick()
        audience.assertTextEquals("Only me")
        create.assertIsEnabled().performClick()
        awaitText("Link created")
        val created = sharing.creates.single()
        val url = conversationShareUrl(checkNotNull(created.id)).toString()
        assertShown(url)
        linkAccess("Only me").assertIsDisplayed()
        text("Share link").assertDoesNotExist()
        assertEquals(listOf(SHARE_QUESTION_ID, SHARE_ANSWER_ID), created.eventIds)
        assertEquals(CreateConversationShareRequestAudience.PRIVATE, created.audience)
        assertTrue(sharing.visibilityReads.isEmpty())
        openAccess()
        assertScopeDescriptions()
        text("Current access · Only me").assertIsDisplayed()
        scrollClick("People in this workspace")
        val finishSave = CountDownLatch(1)
        interceptSharedThreadPut { req, respond ->
            check(finishSave.await(15, TimeUnit.SECONDS))
            respond(req)
        }
        releaseLatches(finishSave) {
            val action = panelAction("Save")
            val bounds = action.bounds()
            action.performClick()
            awaitText("Saving…")
            assertEquals(bounds, panelAction("Saving…").assertIsNotEnabled().bounds())
            text("Current access · Only me").assertIsDisplayed()
        }
        awaitText("Link created")
        linkAccess("People in this workspace · Workspace A").assertIsDisplayed()
        assertShown(url, "Share link")
        assertEquals(
            UpdateConversationShareVisibilityRequestAudience.ORGANIZATION,
            sharing.edits.single().audience,
        )
        closeToDraft()
        desc("Chat actions").assertIsDisplayed()
        assertEquals(1, sharing.creates.size)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideSharePanelKeepsOnlyTheActiveStepAndReturnsKeyboardFocusOnBack() {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val setting = Settings.Global.ANIMATOR_DURATION_SCALE
        val originalScale = Settings.Global.getString(resolver, setting)
        withEnvironment(nonTouch = true, recreate = false) {
            try {
                Settings.Global.putFloat(resolver, setting, 1f)
                compose.activityRule.scenario.recreate()
                openReplyLink()
                val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }
                val back = panelBack().assertIsFocused()
                val currentAccess = text("Current access · Only me")
                val linkRow = tag("conversation_share_access")
                val linkBounds = linkRow.bounds()
                for (scale in listOf(1f, 0f)) {
                    compose.runOnIdle { Settings.Global.putFloat(resolver, setting, scale) }
                    compose.waitForIdle()
                    compose.runWithManualClock {
                        linkRow.performScrollTo().performClick()
                        compose.mainClock.advanceTimeBy(48)
                        text("Copy link").assertDoesNotExist()
                        val enteringLeft = currentAccess.bounds().left
                        compose.mainClock.advanceTimeBy(300)
                        val settledLeft = currentAccess.bounds().left
                        if (scale == 0f) assertEquals(settledLeft, enteringLeft)
                        else assertTrue(enteringLeft > settledLeft)
                        text("Only me").assertIsFocused()
                        back.performClick()
                        compose.mainClock.advanceTimeBy(48)
                        currentAccess.assertDoesNotExist()
                        val popLeft = linkRow.bounds().left
                        if (scale == 0f) assertEquals(linkBounds.left, popLeft)
                        else assertTrue(popLeft < linkBounds.left)
                        compose.mainClock.advanceTimeBy(300)
                        assertEquals(linkBounds, linkRow.bounds())
                        back.assertIsFocused()
                    }
                }
                openAccess(awaitTitle = true)
                compose.runOnIdle {
                    (dialog as ComponentDialog).onBackPressedDispatcher.onBackPressed()
                }
                awaitText("Link created")
                compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()) }
                back.assertIsFocused()
                openAccess(awaitTitle = true)
                compose.runOnIdle {
                    val activeDialog = ShadowDialog.getLatestDialog()
                    listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).forEach {
                        activeDialog.dispatchKeyEvent(KeyEvent(it, KeyEvent.KEYCODE_ESCAPE))
                    }
                }
                tag("conversation_share_panel").assertDoesNotExist()
                awaitText("Keep this draft")
            } finally {
                Settings.Global.putString(resolver, setting, originalScale)
            }
        }
    }

    @Test
    fun phoneManageAccessBackStaysInSheetAndSheetDismissClosesToChat() {
        openReplyLink()
        val sheetDialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }
        openAccess(awaitTitle = true)
        compose.runOnIdle { assertSame(sheetDialog, ShadowDialog.getLatestDialog()) }
        // Header Back returns to Link created inside the same expanded bottom sheet.
        panelBack().performClick()
        awaitText("Link created")
        text("Copy link").assertIsDisplayed()
        compose.runOnIdle { assertSame(sheetDialog, ShadowDialog.getLatestDialog()) }
        // Dismissing the bottom sheet from Manage access closes directly to the chat.
        openAccess(awaitTitle = true)
        compose
            .onNode(
                hasContentDescription("Drag handle") and
                    SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss),
            )
            .performSemanticsAction(SemanticsActions.Dismiss)
        tag("conversation_share_panel").assertDoesNotExist()
        awaitText("Keep this draft")
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h460dp")
    fun largeTextPreviewKeepsTheMessagesScrollableAndCreateLinkReachable() {
        ConversationShareApiFixture(app.fixture)
        withEnvironment(fontScale = 2f) {
            openReplyPreview()
            text("Only you can open this link.", useUnmergedTree = true).assertIsDisplayed()
            assertPreviewMessages(SHARE_ANSWER)
            panelAction("Create link").assertIsDisplayed().performClick()
            awaitText("Link created")
            tag("conversation_share_review_content").assertDoesNotExist()
            panelAction("Done").assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h460dp")
    fun returningToThePreviewChoicesKeepsFocusOnTheCurrentAction() {
        ConversationShareApiFixture(
            app.fixture,
            precedingPrompts = List(8) { "Earlier request ${it + 1}" },
        )
        withEnvironment(nonTouch = true, fontScale = 2f) {
            openReplyPreview()
            val onlyMe = text("Only me").assertIsFocused()
            val action = panelAction("Create link").requestFocus().assertIsFocused()
            assertPreviewMessages(SHARE_ANSWER)
            onlyMe.assertIsNotDisplayed()
            action.assertIsFocused()
            tag("conversation_share_review_content").performScrollToIndex(0)
            onlyMe.assertIsDisplayed()
            action.assertIsFocused()
        }
    }

    @Test
    fun creatingAndCheckingKeepThePreviewActionBoundsAndKeyboardFocus() {
        val sharing = ConversationShareApiFixture(app.fixture).apply { createStatus = 503 }
        val create = CountDownLatch(1)
        val readback = CountDownLatch(1)
        interceptCommands { request, respond ->
            val path = request.requestUrl?.encodedPath.orEmpty()
            when {
                request.method == "POST" && path.endsWith("/shared-threads/visibility") ->
                    check(create.await(15, TimeUnit.SECONDS))
                request.method == "GET" && path.startsWith("/api/shared-threads/") ->
                    check(readback.await(15, TimeUnit.SECONDS))
            }
            respond(request)
        }
        withEnvironment(create, readback, nonTouch = true) {
            openReplyPreview()
            text("Only me").assertIsSelected().assertIsFocused()
            val action = panelAction("Create link")
            val bounds = action.bounds()
            action.requestFocus().assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            fun assertPending(label: String) {
                awaitText(label)
                assertEquals(
                    bounds,
                    panelAction(label).assertIsNotEnabled().assertIsFocused().bounds(),
                )
            }
            assertPending("Creating link…")
            create.countDown()
            assertPending("Checking…")
            readback.countDown()
            awaitText("Link created")
            assertEquals(listOf(sharing.creates.single().id), sharing.visibilityReads.toList())
        }
    }

    @Test
    fun createLinkChecksTheOriginalIdWhenTheReceiptWasLost() {
        val sharing =
            ConversationShareApiFixture(app.fixture).apply {
                createStatus = 503
                linkAvailable = false
            }
        openShareSelection(selectAll = true)
        tag("conversation_share_create").performClick()
        awaitText("Couldn’t confirm link creation. Use Create link to check the original request.")
        // The original request keeps its messages, so the selection can no longer change.
        tag("conversation_share_choice_$SHARE_QUESTION_ID").performClick().assertIsOn()
        sharing.linkAvailable = true
        createAndAwaitLink()
        assertEquals(listOf(sharing.creates.single().id), sharing.visibilityReads.toList())
    }

    @Test
    fun lostAccessReceiptWithholdsLinkActionsUntilSaveConfirmsTheSameLink() {
        val sharing = ConversationShareApiFixture(app.fixture)
        interceptSharedThreadPut { req, respond ->
            val _ = respond(req)
            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
        }
        openReplyLink(sharing)
        openAccess()
        scrollClick("Anyone with the link")
        panelAction("Save").performClick()
        awaitText("Couldn’t confirm access.")
        text("Anyone with the link").assertIsSelected()
        text("Current access · Only me").assertDoesNotExist()
        panelBack().performClick()
        awaitText("Link created")
        text("Last confirmed access · Only me").assertIsDisplayed()
        assertMissing("Copy link", "Share link")
        openAccess()
        text("Anyone with the link").assertIsSelected()
        panelAction("Save").performClick()
        awaitText("Link created")
        linkAccess("Anyone with the link").assertIsDisplayed()
        assertShown("Copy link", "Share link")
        assertEquals(1, sharing.edits.size)
        assertEquals(1, sharing.creates.size)
    }

    @Test
    fun aDeletedLinkClearsLinkActionsAndKeepsTheChatDraftAvailable() {
        val sharing = startSelection(selectAll = true)
        tag("conversation_share_create").performClick()
        awaitText("Link created")
        openAccess()
        sharing.linkAvailable = false
        scrollClick("People in this workspace")
        text("Save").performClick()
        awaitText("Link access is unavailable.")
        text("Copy link").assertDoesNotExist()
        closeToDraft()
        desc("Chat actions").assertIsDisplayed()
        assertTrue(sharing.edits.isEmpty())
    }

    private fun tag(tag: String) = compose.onNodeWithTag(tag)

    private fun text(label: String, substring: Boolean = false, useUnmergedTree: Boolean = false) =
        compose.onNodeWithText(label, substring = substring, useUnmergedTree = useUnmergedTree)

    private fun desc(label: String) = compose.onNodeWithContentDescription(label)

    private fun waitExists(matcher: SemanticsMatcher, timeoutMillis: Long = 10_000) =
        compose.waitUntilExactlyOneExists(matcher, timeoutMillis)

    private val inPanel = hasAnyAncestor(hasTestTag("conversation_share_panel"))

    private fun panelBack() = compose.onNode(hasContentDescription("Back") and inPanel)

    private fun assertShown(vararg labels: String) = labels.forEach { text(it).assertIsDisplayed() }

    private fun assertMissing(vararg labels: String) = labels.forEach {
        text(it).assertDoesNotExist()
    }

    private fun scrollClick(label: String) = text(label).performScrollTo().performClick()

    private fun interceptCommands(
        handler: (RecordedRequest, (RecordedRequest) -> MockResponse?) -> MockResponse?,
    ) {
        val previous = app.fixture.commandResponse
        app.fixture.commandResponse = { request -> handler(request, previous) }
    }

    private fun interceptSharedThreadPut(
        handler: (RecordedRequest, (RecordedRequest) -> MockResponse?) -> MockResponse?,
    ) = interceptCommands { req, respond ->
        val path = req.requestUrl?.encodedPath.orEmpty()
        if (req.method == "PUT" && path.startsWith("/api/shared-threads/")) handler(req, respond)
        else respond(req)
    }

    private fun withEnvironment(
        vararg latches: CountDownLatch,
        nonTouch: Boolean = false,
        fontScale: Float? = null,
        recreate: Boolean = true,
        block: () -> Unit,
    ) {
        fun runBody() =
            releaseLatches(*latches) {
                if (recreate) compose.activityRule.scenario.recreate()
                block()
            }
        fun runWithScale() =
            if (fontScale != null) withTestFontScale(fontScale) { runBody() } else runBody()
        if (nonTouch) withTouchModeDisabled { runWithScale() } else runWithScale()
    }

    private fun openAccess(awaitTitle: Boolean = false) {
        tag("conversation_share_access").performScrollTo().performClick()
        if (awaitTitle) awaitText("Manage access")
    }

    private fun createAndAwaitLink() {
        text("Create link").performClick()
        awaitText("Link created")
    }

    private fun closeToDraft() {
        text("Done").performClick()
        awaitText("Keep this draft")
    }

    private fun openReplyLink(
        sharing: ConversationShareApiFixture = ConversationShareApiFixture(app.fixture),
    ): ConversationShareApiFixture = sharing.also {
        openReplyPreview()
        panelAction("Create link").performClick()
        awaitText("Link created")
    }

    private fun openReplyPreview() {
        openConversation()
        desc("Share reply").performClick()
        // The reply preview prepares its selection off the main thread.
        awaitText("Create link")
    }

    private fun linkAccess(scope: String) =
        compose.onNode(hasTestTag("conversation_share_access") and hasText(scope))

    private fun assertPreviewMessages(vararg labels: String) {
        val preview = tag("conversation_share_review_content")
        val ancestor = hasAnyAncestor(hasTestTag("conversation_share_review_content"))
        labels.forEach {
            preview.performScrollToNode(hasText(it))
            compose.onNode(hasText(it) and ancestor).assertIsDisplayed()
        }
    }

    private fun panelAction(label: String) =
        compose.onNode(hasText(label) and hasClickAction() and inPanel)

    private fun assertScopeDescriptions() {
        awaitText("Who can view")
        listOf(
                "Only me" to "Only you can open this link.",
                "People in this workspace" to "Members of Workspace A can open this link.",
                "Anyone with the link" to "Anyone with this link can open it.",
            )
            .forEach { (scope, desc) ->
                compose
                    .onNode(hasText(scope) and hasText(desc))
                    .performScrollTo()
                    .assertIsDisplayed()
            }
    }

    private fun startSelection(selectAll: Boolean = false) =
        ConversationShareApiFixture(app.fixture).also { openShareSelection(selectAll) }

    private fun openShareSelection(selectAll: Boolean = false) {
        openConversation()
        startShareSelection()
        if (selectAll) text("Select all").performClick()
    }

    private fun openConversation() {
        app.responseGate.countDown()
        awaitText("Personal chat")
        text("Personal chat").performClick()
        awaitText(SHARE_ANSWER, partial = true)
        awaitText("Keep this draft")
    }

    private fun startShareSelection() {
        desc("Chat actions").performClick()
        text("Share chat").performClick()
        awaitText("0 selected")
    }
}

private fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()

private fun SemanticsNodeInteraction.requestFocus() =
    performSemanticsAction(SemanticsActions.RequestFocus)
