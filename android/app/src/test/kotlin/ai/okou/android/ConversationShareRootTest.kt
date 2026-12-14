package ai.okou.android

import ai.okou.android.api.generated.CreateConversationShareRequestAudience
import ai.okou.android.api.generated.UpdateConversationShareVisibilityRequestAudience
import ai.okou.android.chat.conversationShareUrl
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
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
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
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import okhttp3.mockwebserver.MockResponse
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
        ConversationShareApiFixture(app.fixture)
        openShareSelection()
        val selection = compose.onNodeWithText("Selected: 0").assertIsDisplayed()
        val bounds = selection.getUnclippedBoundsInRoot()
        val back = PredictiveBackGesture(compose)
        back.start()
        assertEquals(bounds, selection.getUnclippedBoundsInRoot())
        back.commit()
        selection.assertDoesNotExist()
        compose.onNodeWithTag("conversation").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h720dp")
    fun narrowChatTitleOnlyOpensTheModelPickerOutsideShareSelection() {
        ConversationShareApiFixture(app.fixture)
        DefaultModelApiFixture(app.fixture)
        openConversation()
        val selector = hasTestTag("chat-model-selector")
        compose.waitUntilExactlyOneExists(selector and isEnabled(), 10_000)
        compose.onNode(selector).assertIsDisplayed()

        startShareSelection()
        compose.onNode(selector).assertDoesNotExist()
        compose.onNodeWithText("Share conversation").assertIsDisplayed()

        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntilExactlyOneExists(selector and isEnabled(), 10_000)
        compose.onNode(selector).performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("model-picker"), 10_000)
    }

    @Test
    @Config(sdk = [32, 35], shadows = [ConversationClipboardShadow::class])
    fun copyingAConversationLinkKeepsThePanelUsableAfterRejection() {
        if (Build.VERSION.SDK_INT == 32) {
            shadowOf(app)
                .grantPermissions("${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        }
        val sharing = ConversationShareApiFixture(app.fixture)
        openConversation()
        createReplyLink()
        val url = conversationShareUrl(checkNotNull(sharing.creates.single().id)).toString()
        val clipboard = compose.runOnIdle {
            checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java)).apply {
                setPrimaryClip(ClipData.newPlainText(null, "previous"))
            }
        }
        val shadow = Shadow.extract<ConversationClipboardShadow>(clipboard)
        val copy = panelAction("Copy link").performScrollTo()
        val error = compose.onNodeWithText("Couldn’t copy link.")
        val done = panelAction("Done")
        val doneBounds = done.getUnclippedBoundsInRoot()

        compose.runOnIdle { shadow.rejection = CancellationException("Copy cancelled") }
        copy.performClick()
        error.assertDoesNotExist()
        compose.onNodeWithText(url).assertIsDisplayed()

        compose.runOnIdle { shadow.rejection = SecurityException("Clipboard write rejected") }
        copy.performClick()
        error.assertIsDisplayed()
        compose.onNodeWithText(url).assertIsDisplayed()
        assertEquals(doneBounds, done.getUnclippedBoundsInRoot())
        assertEquals("previous", compose.runOnIdle { clipboard.primaryClip?.getItemAt(0)?.text })

        compose.runOnIdle { shadow.rejection = null }
        copy.performClick()
        error.assertDoesNotExist()
        assertEquals(url, compose.runOnIdle { clipboard.primaryClip?.getItemAt(0)?.text })
        val confirmation = compose.onNodeWithText("Link copied")
        if (Build.VERSION.SDK_INT == 32) confirmation.assertIsDisplayed()
        else confirmation.assertDoesNotExist()
    }

    @Test
    fun shareReplyUsesTheSamePreviewAndReturnsToTheOriginalChat() {
        val sharing = ConversationShareApiFixture(app.fixture)
        openConversation()
        val reply = compose.onNodeWithText(SHARE_ANSWER)
        val bounds = reply.getUnclippedBoundsInRoot()
        compose.onNodeWithContentDescription("Share reply").performClick()
        assertScopeDescriptions()
        compose.onNodeWithText("Select all").assertDoesNotExist()
        compose.onNodeWithText("Create link").performClick()
        awaitText("Link created")
        val created = sharing.creates.single()
        assertEquals(listOf(SHARE_QUESTION_ID, SHARE_ANSWER_ID), created.eventIds)
        assertEquals(CreateConversationShareRequestAudience.PRIVATE, created.audience)
        compose.onNodeWithText("Done").performClick()
        awaitText("Keep this draft")
        assertEquals(bounds, reply.getUnclippedBoundsInRoot())

        startShareSelection()
        compose.onNodeWithContentDescription("Share reply").assertDoesNotExist()
        compose.onNodeWithContentDescription("Copy reply").assertDoesNotExist()
    }

    @Test
    fun bothPreviewsShowLiteralWorkspacePathsAndCopyDisclosures() {
        checkWorkspacePreviews(unsupportedNote = false)
    }

    @Test
    fun bothPreviewsWarnAboutSelectedUnsupportedNotesAlongsideWorkspacePaths() {
        checkWorkspacePreviews(unsupportedNote = true)
    }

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
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                historyEventWire(
                    SHARE_QUESTION_ID,
                    1,
                    type = "input.prompt",
                    payload = """{"userMessage":{"version":1,"parts":[$part,$feedback]}}""",
                ),
                historyEventWire(SHARE_ANSWER_ID, 2, payload = """{"content":"$SHARE_ANSWER"}"""),
                historyEventWire(HISTORY_LAST_EVENT, 3, type = "run.completed", payload = "null"),
            ),
        )
        openConversation()
        compose.onNodeWithText("@$path").assertIsDisplayed()
        compose.onNodeWithText("Use /review").assertIsDisplayed()
        val warning = compose.onNodeWithText(app.getString(R.string.conversation_share_incomplete))
        val preview = compose.onNodeWithTag("conversation_share_review_content")
        fun checkPreview() {
            awaitText("Who can view")
            compose.onNodeWithText("Only me").assertIsSelected()
            if (unsupportedNote) warning.assertIsDisplayed() else warning.assertDoesNotExist()
            for (label in
                listOf(
                    app.getString(R.string.conversation_share_snapshot_hint),
                    "@$path",
                    "Use /review",
                )) {
                preview.performScrollToNode(hasText(label))
                previewMessage(label).assertIsDisplayed()
            }
            compose.onNodeWithText("internal/SKILL.md", substring = true).assertDoesNotExist()
            compose.onNodeWithText("hidden", substring = true).assertDoesNotExist()
            compose
                .onNode(
                    hasContentDescription("Back") and
                        hasAnyAncestor(hasTestTag("conversation_share_panel")),
                )
                .performClick()
        }
        compose.onNodeWithContentDescription("Share reply").performClick()
        checkPreview()
        startShareSelection()
        compose.onNodeWithText("Select all").performClick()
        val review = compose.onNodeWithTag("conversation_share_preview")
        review.performClick()
        checkPreview()
        compose.onNodeWithTag("conversation_share_choice_$SHARE_QUESTION_ID").performClick()
        review.performClick()
        awaitText("Who can view")
        warning.assertDoesNotExist()
        assertTrue(sharing.creates.isEmpty())
    }

    @Test
    fun closingSingleReplyShareReturnsKeyboardFocusToShareReply() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            ConversationShareApiFixture(app.fixture)
            compose.activityRule.scenario.recreate()
            openConversation()

            val trigger = compose.onNodeWithContentDescription("Share reply")
            trigger.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            trigger.performClick()
            awaitText("Who can view")
            compose.onNodeWithText("Only me").assertIsFocused()

            compose
                .onNode(
                    hasContentDescription("Back") and
                        hasAnyAncestor(hasTestTag("conversation_share_panel")),
                )
                .performClick()
            compose.onNodeWithTag("conversation_share_panel").assertDoesNotExist()
            trigger.assertIsFocused()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun filteringAFailedRunFromShareSelectionKeepsItsNotificationAnchorAvailable() {
        ConversationShareApiFixture(app.fixture)
        val failedRun = "43185000-0000-4000-8000-000000000001"
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                RecoveryApiFixture.input(),
                historyEventWire(
                    SHARE_ANSWER_ID,
                    2,
                    payload = """{"content":"$SHARE_ANSWER"}""",
                ),
                historyEventWire(HISTORY_LAST_EVENT, 3, type = "run.completed", payload = "null"),
                RecoveryApiFixture.failure("provider_request_timeout", seq = 4, run = failedRun),
            ),
        )
        app.responseGate.countDown()
        compose.runOnIdle {
            app.notificationTaps.submit(
                NotificationDestination(
                    userId = "user-a",
                    workspaceId = "org-a",
                    threadId = CHAT_PERSONAL,
                    runId = failedRun,
                    notificationId = "$failedRun:failed",
                ),
            )
        }
        val failure = "The model response timed out"
        val missingRun = app.getString(R.string.chat_search_message_unavailable)
        awaitText(failure)
        compose.onNodeWithText(missingRun).assertDoesNotExist()

        startShareSelection()
        compose.waitUntilExactlyOneExists(
            hasTestTag("conversation_share_choice_$SHARE_ANSWER_ID"),
            5_000,
        )
        compose.onNodeWithText(failure).assertDoesNotExist()
        compose.onNodeWithText(missingRun).assertDoesNotExist()
    }

    @Test
    fun createsAReviewedLinkEditsAccessAndReturnsToTheDraft() {
        val sharing = ConversationShareApiFixture(app.fixture)
        openShareSelection()
        val title = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Share conversation").performSemanticsAction(
            SemanticsActions.GetTextLayoutResult,
        ) {
            assertTrue(it(title))
        }
        assertEquals(OkouTypography.titleLarge.fontSize, title.single().layoutInput.style.fontSize)
        compose.onNodeWithTag("conversation_share_preview").assertIsNotEnabled()
        compose.onNodeWithTag("conversation_share_choice_$SHARE_QUESTION_ID").performClick()
        awaitText("Selected: 1")
        compose.onNodeWithText("Select all").performClick()
        awaitText("Selected: 2")
        compose.onNodeWithTag("conversation_share_preview").performClick()
        assertScopeDescriptions()
        compose.onNodeWithText("Only me").assertIsSelected()
        val radioText = compose.onNodeWithText("Only me", useUnmergedTree = true)
        assertEquals(
            radioText.getUnclippedBoundsInRoot().left,
            compose.onNodeWithText("Who can view").getUnclippedBoundsInRoot().left,
        )
        val preview = compose.onNodeWithTag("conversation_share_review_content")
        preview.performScrollToNode(hasText(SHARE_QUESTION))
        previewMessage(SHARE_QUESTION).assertIsDisplayed()
        preview.performScrollToNode(hasText(SHARE_ANSWER))
        previewMessage(SHARE_ANSWER).assertIsDisplayed()
        compose.onNodeWithText("Create link").performClick()
        awaitText("Link created")
        compose.onNodeWithText("Current access · Only me").assertIsDisplayed()
        val created = sharing.creates.single()
        val url = conversationShareUrl(checkNotNull(created.id)).toString()
        compose.onNodeWithText(url).assertIsDisplayed()
        compose.onNodeWithText("Share link").assertDoesNotExist()
        assertEquals(listOf(SHARE_QUESTION_ID, SHARE_ANSWER_ID), created.eventIds)
        assertEquals(CreateConversationShareRequestAudience.PRIVATE, created.audience)
        assertTrue(sharing.visibilityReads.isEmpty())

        compose.onNodeWithText("Manage access").performScrollTo().performClick()
        assertScopeDescriptions()
        compose.onNodeWithText("Current access · Only me").assertIsDisplayed()
        compose.onNodeWithText("Workspace members").performScrollTo().performClick()
        val finishSave = CountDownLatch(1)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            if (
                request.method == "PUT" &&
                    request.requestUrl?.encodedPath?.startsWith("/api/shared-threads/") == true
            ) {
                check(finishSave.await(15, TimeUnit.SECONDS))
            }
            respond(request)
        }
        try {
            val action = panelAction("Save")
            val bounds = action.getUnclippedBoundsInRoot()
            action.performClick()
            awaitText("Saving…")
            val saving = panelAction("Saving…").assertIsNotEnabled()
            assertEquals(bounds, saving.getUnclippedBoundsInRoot())
            compose.onNodeWithText("Current access · Only me").assertIsDisplayed()
        } finally {
            finishSave.countDown()
        }
        awaitText("Current access · Workspace members · Workspace A")
        compose.onNodeWithText(url).assertIsDisplayed()
        compose.onNodeWithText("Share link").assertIsDisplayed()
        assertEquals(
            UpdateConversationShareVisibilityRequestAudience.ORGANIZATION,
            sharing.edits.single().audience,
        )
        compose.onNodeWithText("Done").performClick()
        awaitText("Keep this draft")
        compose.onNodeWithContentDescription("Chat actions").assertIsDisplayed()
        assertEquals(1, sharing.creates.size)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideSharePanelKeepsOnlyTheActiveStepAndReturnsKeyboardFocusOnBack() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val setting = Settings.Global.ANIMATOR_DURATION_SCALE
        val originalScale = Settings.Global.getString(resolver, setting)
        instrumentation.setInTouchMode(false)
        try {
            Settings.Global.putFloat(resolver, setting, 1f)
            ConversationShareApiFixture(app.fixture)
            compose.activityRule.scenario.recreate()
            openConversation()
            createReplyLink()

            val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }
            val back =
                compose.onNode(
                    hasContentDescription("Back") and
                        hasAnyAncestor(hasTestTag("conversation_share_panel")),
                )
            val manage = compose.onNodeWithText("Manage access")
            val copy = compose.onNodeWithText("Copy link")
            val currentAccess = compose.onNodeWithText("Current access · Only me")
            val linkBounds = currentAccess.getUnclippedBoundsInRoot()
            back.assertIsFocused()
            for (scale in listOf(1f, 0f)) {
                compose.runOnIdle { Settings.Global.putFloat(resolver, setting, scale) }
                compose.waitForIdle()
                compose.mainClock.autoAdvance = false
                try {
                    manage.performScrollTo().performClick()
                    compose.mainClock.advanceTimeBy(48)
                    copy.assertDoesNotExist()
                    val enteringLeft = currentAccess.getUnclippedBoundsInRoot().left
                    compose.mainClock.advanceTimeBy(300)
                    val settledLeft = currentAccess.getUnclippedBoundsInRoot().left
                    if (scale == 0f) assertEquals(settledLeft, enteringLeft)
                    else assertTrue(enteringLeft > settledLeft)
                    compose.onNodeWithText("Only me").assertIsFocused()

                    back.performClick()
                    compose.mainClock.advanceTimeBy(48)
                    compose.onNodeWithText("Who can view").assertDoesNotExist()
                    val popLeft = currentAccess.getUnclippedBoundsInRoot().left
                    if (scale == 0f) assertEquals(linkBounds.left, popLeft)
                    else assertTrue(popLeft < linkBounds.left)
                    compose.mainClock.advanceTimeBy(300)
                    assertEquals(linkBounds, currentAccess.getUnclippedBoundsInRoot())
                    back.assertIsFocused()
                } finally {
                    compose.mainClock.autoAdvance = true
                }
            }

            manage.performScrollTo().performClick()
            awaitText("Who can view")
            compose.runOnIdle {
                (dialog as ComponentDialog).onBackPressedDispatcher.onBackPressed()
            }
            awaitText("Link created")
            compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()) }
            back.assertIsFocused()

            manage.performScrollTo().performClick()
            awaitText("Who can view")
            compose.runOnIdle {
                val activeDialog = ShadowDialog.getLatestDialog()
                activeDialog.dispatchKeyEvent(
                    KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE),
                )
                activeDialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE))
            }
            compose.onNodeWithTag("conversation_share_panel").assertDoesNotExist()
            awaitText("Keep this draft")
        } finally {
            try {
                Settings.Global.putString(resolver, setting, originalScale)
            } finally {
                instrumentation.resetInTouchMode()
            }
        }
    }

    @Test
    fun phoneManageAccessBackStaysInSheetAndSheetDismissClosesToChat() {
        ConversationShareApiFixture(app.fixture)
        openConversation()
        createReplyLink()

        val sheetDialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }
        compose.onNodeWithText("Manage access").performScrollTo().performClick()
        awaitText("Who can view")
        compose.runOnIdle { assertSame(sheetDialog, ShadowDialog.getLatestDialog()) }

        // Header Back returns to Link created inside the same expanded bottom sheet.
        compose
            .onNode(
                hasContentDescription("Back") and
                    hasAnyAncestor(hasTestTag("conversation_share_panel")),
            )
            .performClick()
        awaitText("Link created")
        compose.onNodeWithText("Copy link").assertIsDisplayed()
        compose.runOnIdle { assertSame(sheetDialog, ShadowDialog.getLatestDialog()) }

        // Dismissing the bottom sheet from Manage access closes directly to the chat.
        compose.onNodeWithText("Manage access").performScrollTo().performClick()
        awaitText("Who can view")
        compose
            .onNode(
                hasContentDescription("Drag handle") and
                    SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss),
            )
            .performSemanticsAction(SemanticsActions.Dismiss)
        compose.onNodeWithTag("conversation_share_panel").assertDoesNotExist()
        awaitText("Keep this draft")
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h460dp")
    fun largeTextPreviewKeepsTheMessagesScrollableAndCreateLinkReachable() {
        val originalScale = RuntimeEnvironment.getApplication().resources.configuration.fontScale
        RuntimeEnvironment.setFontScale(2f)
        try {
            ConversationShareApiFixture(app.fixture)
            compose.activityRule.scenario.recreate()
            openShareSelection()
            compose.onNodeWithText("Select all").performClick()
            compose.onNodeWithTag("conversation_share_preview").performClick()
            compose
                .onNodeWithText("Only you can open this link.", useUnmergedTree = true)
                .assertIsDisplayed()
            val preview = compose.onNodeWithTag("conversation_share_review_content")
            preview.performScrollToNode(hasText(SHARE_ANSWER))
            previewMessage(SHARE_ANSWER).assertIsDisplayed()
            panelAction("Create link").assertIsDisplayed().performClick()
            awaitText("Link created")
            preview.assertDoesNotExist()
            panelAction("Done").assertIsDisplayed()
        } finally {
            RuntimeEnvironment.setFontScale(originalScale)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h460dp")
    fun returningToThePreviewChoicesKeepsFocusOnTheCurrentAction() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val originalScale = RuntimeEnvironment.getApplication().resources.configuration.fontScale
        instrumentation.setInTouchMode(false)
        RuntimeEnvironment.setFontScale(2f)
        try {
            ConversationShareApiFixture(
                app.fixture,
                precedingPrompts = List(8) { index -> "Earlier request ${index + 1}" },
            )
            compose.activityRule.scenario.recreate()
            openShareSelection()
            compose.onNodeWithText("Select all").performClick()
            compose.onNodeWithTag("conversation_share_preview").performClick()
            val onlyMe = compose.onNodeWithText("Only me")
            onlyMe.assertIsFocused()
            val action = panelAction("Create link")
            action.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()

            val preview = compose.onNodeWithTag("conversation_share_review_content")
            preview.performScrollToNode(hasText(SHARE_ANSWER))
            previewMessage(SHARE_ANSWER).assertIsDisplayed()
            onlyMe.assertIsNotDisplayed()
            action.assertIsFocused()
            preview.performScrollToIndex(0)
            onlyMe.assertIsDisplayed()
            action.assertIsFocused()
        } finally {
            RuntimeEnvironment.setFontScale(originalScale)
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun creatingAndCheckingKeepThePreviewActionBoundsAndKeyboardFocus() {
        val sharing = ConversationShareApiFixture(app.fixture).apply { createStatus = 503 }
        val create = CountDownLatch(1)
        val readback = CountDownLatch(1)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath.orEmpty()
            when {
                request.method == "POST" && path.endsWith("/shared-threads/visibility") ->
                    check(create.await(15, TimeUnit.SECONDS))
                request.method == "GET" && path.startsWith("/api/shared-threads/") ->
                    check(readback.await(15, TimeUnit.SECONDS))
            }
            respond(request)
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            openShareSelection()
            compose.onNodeWithText("Select all").performClick()
            compose.onNodeWithTag("conversation_share_preview").performClick()
            compose.onNodeWithText("Only me").assertIsSelected().assertIsFocused()
            val action = panelAction("Create link")
            val bounds = action.getUnclippedBoundsInRoot()
            action.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            action.performKeyInput { pressKey(Key.Enter) }

            awaitText("Creating link…")
            val creating = panelAction("Creating link…").assertIsNotEnabled().assertIsFocused()
            assertEquals(bounds, creating.getUnclippedBoundsInRoot())

            create.countDown()
            awaitText("Checking…")
            val checking = panelAction("Checking…").assertIsNotEnabled().assertIsFocused()
            assertEquals(bounds, checking.getUnclippedBoundsInRoot())

            readback.countDown()
            awaitText("Link created")
            assertEquals(listOf(sharing.creates.single().id), sharing.visibilityReads.toList())
        } finally {
            create.countDown()
            readback.countDown()
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun createLinkChecksTheOriginalIdWhenTheReceiptWasLost() {
        val sharing = ConversationShareApiFixture(app.fixture)
        sharing.createStatus = 503
        sharing.linkAvailable = false
        openShareSelection()
        compose.onNodeWithText("Select all").performClick()
        compose.onNodeWithTag("conversation_share_preview").performClick()
        compose.onNodeWithText("Create link").performClick()
        awaitText("Couldn’t confirm link creation. Use Create link to check the original request.")
        compose.onNodeWithText("Try again").assertDoesNotExist()

        sharing.linkAvailable = true
        compose.onNodeWithText("Create link").performClick()
        awaitText("Link created")
        assertEquals(listOf(sharing.creates.single().id), sharing.visibilityReads.toList())
    }

    @Test
    fun lostAccessReceiptWithholdsLinkActionsUntilSaveConfirmsTheSameLink() {
        val sharing = ConversationShareApiFixture(app.fixture)
        val respond = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            val response = respond(request)
            if (
                request.method == "PUT" &&
                    request.requestUrl?.encodedPath?.startsWith("/api/shared-threads/") == true
            )
                MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            else response
        }
        openConversation()
        compose.onNodeWithContentDescription("Share reply").performClick()
        panelAction("Create link").performClick()
        awaitText("Link created")
        compose.onNodeWithText("Manage access").performScrollTo().performClick()
        compose.onNodeWithText("Anyone with the link").performScrollTo().performClick()
        panelAction("Save").performClick()
        awaitText("Couldn’t confirm access.")
        compose.onNodeWithText("Anyone with the link").assertIsSelected()
        compose.onNodeWithText("Current access · Only me").assertDoesNotExist()
        compose
            .onNode(
                hasContentDescription("Back") and
                    hasAnyAncestor(hasTestTag("conversation_share_panel")),
            )
            .performClick()
        awaitText("Link created")
        compose.onNodeWithText("Last confirmed access · Only me").assertIsDisplayed()
        compose.onNodeWithText("Copy link").assertDoesNotExist()
        compose.onNodeWithText("Share link").assertDoesNotExist()
        compose.onNodeWithText("Manage access").performScrollTo().performClick()
        compose.onNodeWithText("Anyone with the link").assertIsSelected()
        panelAction("Save").performClick()
        awaitText("Current access · Anyone with the link")
        compose.onNodeWithText("Copy link").assertIsDisplayed()
        compose.onNodeWithText("Share link").assertIsDisplayed()
        assertEquals(1, sharing.edits.size)
        assertEquals(1, sharing.creates.size)
    }

    @Test
    fun aDeletedLinkClearsLinkActionsAndKeepsTheChatDraftAvailable() {
        val sharing = ConversationShareApiFixture(app.fixture)
        openShareSelection()
        compose.onNodeWithText("Select all").performClick()
        compose.onNodeWithTag("conversation_share_preview").performClick()
        compose.onNodeWithText("Create link").performClick()
        awaitText("Link created")
        compose.onNodeWithText("Manage access").performScrollTo().performClick()
        sharing.linkAvailable = false
        compose.onNodeWithText("Workspace members").performScrollTo().performClick()
        compose.onNodeWithText("Save").performClick()

        awaitText("Link access is unavailable.")
        compose.onNodeWithText("Copy link").assertDoesNotExist()
        compose.onNodeWithText("Done").performClick()
        awaitText("Keep this draft")
        compose.onNodeWithContentDescription("Chat actions").assertIsDisplayed()
        assertTrue(sharing.edits.isEmpty())
    }

    private fun createReplyLink() {
        compose.onNodeWithContentDescription("Share reply").performClick()
        // The reply preview prepares its selection off the main thread.
        awaitText("Create link")
        panelAction("Create link").performClick()
        awaitText("Link created")
    }

    private fun previewMessage(text: String) =
        compose.onNode(
            hasText(text) and hasAnyAncestor(hasTestTag("conversation_share_review_content")),
        )

    private fun panelAction(label: String) =
        compose.onNode(
            hasText(label) and
                hasClickAction() and
                hasAnyAncestor(hasTestTag("conversation_share_panel")),
        )

    private fun assertScopeDescriptions() {
        awaitText("Who can view")
        for ((scope, description) in
            listOf(
                "Only me" to "Only you can open this link.",
                "Workspace members" to "Members of Workspace A can open this link.",
                "Anyone with the link" to "Anyone with this link can open it.",
            )) {
            compose
                .onNode(hasText(scope) and hasText(description))
                .performScrollTo()
                .assertIsDisplayed()
        }
    }

    private fun openShareSelection() {
        openConversation()
        startShareSelection()
    }

    private fun openConversation() {
        app.responseGate.countDown()
        awaitText("Personal chat")
        compose.onNodeWithText("Personal chat").performClick()
        awaitText(SHARE_ANSWER, partial = true)
        awaitText("Keep this draft")
    }

    private fun startShareSelection() {
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Share conversation").performClick()
        awaitText("Selected: 0")
    }
}
