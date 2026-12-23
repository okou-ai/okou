package ai.okou.android

import ai.okou.android.auth.AuthenticationState
import ai.okou.android.auth.MembershipAccess
import ai.okou.android.auth.NativeSession
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.WorkspaceMembership
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatDraftPreviewTarget
import ai.okou.android.chat.ChatDraftPreviewVisit
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.share.IncomingShare
import ai.okou.android.state.SavedStatePolicy
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextRange
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w411dp-h731dp-notnight",
    application = ComposerRootApplication::class,
)
internal class MainActivityShareTest : ComposeRuleFixture {
    @get:Rule override val compose = createEmptyComposeRule()

    private val app: ComposerRootApplication
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun closeFixture() {
        app.contextGate.countDown()
        app.sendGate.countDown()
        runAllCleanups(
            { runBlocking { checkNotNull(app.journalStore).close() } },
            { app.fixture.close() },
            { app.cacheSnapshot.restore() },
        )
    }

    private fun withActivity(
        intent: Intent? = null,
        releaseSendGate: Boolean = true,
        onFinally: () -> Unit = {},
        block: (ActivityScenario<MainActivity>) -> Unit,
    ) {
        app.contextGate.countDown()
        if (releaseSendGate) app.sendGate.countDown()
        val scenario =
            if (intent != null) {
                ActivityScenario.launch<MainActivity>(intent)
            } else {
                ActivityScenario.launch(MainActivity::class.java)
            }
        try {
            block(scenario)
        } finally {
            try {
                app.sendGate.countDown()
                onFinally()
            } finally {
                scenario.close()
            }
        }
    }

    private fun submitShare(text: String, uris: List<Uri> = emptyList()): IncomingShare =
        IncomingShare(text = text, uris = uris).also(app.incomingShares::submit)

    private fun forwardShare(
        share: IncomingShare,
        onFinally: () -> Unit = {},
        block: (ActivityScenario<MainActivity>) -> Unit,
    ) =
        withActivity(
            intent = buildMainShareForwardIntent(app, share),
            onFinally = onFinally,
            block = block,
        )

    private fun registerSharedUri(uriString: String, bytes: ByteArray): Uri {
        val uri = Uri.parse(uriString)
        shadowOf(app.contentResolver).registerInputStream(uri, bytes.inputStream())
        return uri
    }

    private fun configureChooseWorkspace() {
        val auth = app.authentication as TestAuthentication
        auth.state.value =
            AuthenticationState(
                initialized = true,
                complete = false,
                session =
                    NativeSession(
                        userId = "user-a",
                        sessionId = "session-a",
                        workspaceId = null,
                        active = false,
                        choosingWorkspace = true,
                    ),
            )
        auth.available =
            listOf(
                WorkspaceMembership("org-a", "Workspace A", "org:member"),
                WorkspaceMembership("org-b", "Workspace B", "org:member"),
            )
    }

    private fun ActivityScenario<MainActivity>.sessionModel(): SessionModel {
        lateinit var model: SessionModel
        onActivity { model = it.sessionModel() }
        return model
    }

    private fun ActivityScenario<MainActivity>.readyComposer(): ChatComposerModel? =
        sessionModel().uiState.value.ready?.composer

    private fun ActivityScenario<MainActivity>.awaitReadyAttachment() {
        waitMainIdle(5_000) {
            val attachment =
                readyComposer()?.uiState?.value?.attachments(ComposerTarget())?.singleOrNull()
            attachment?.staged == true && attachment.reference != null
        }
    }

    private fun assertComposerSelectionEnd(expected: Int) {
        assertEquals(TextRange(expected), node(hasSetTextAction()).selectionRange())
    }

    @Test
    fun coldStartShareShowsTextAndStagedAttachmentBeforeVerificationAndUploadsOnceReady() {
        val uploaded = CopyOnWriteArrayList<String>()
        app.enableAttachmentFixture(uploaded, extension = "png")
        val uri = registerSharedUri("content://com.external.gallery/screenshot.png", ByteArray(64))

        val auth = app.authentication as TestAuthentication
        val refreshGate = CompletableDeferred<Unit>()
        auth.state.value =
            testAuthenticationState()
                .copy(
                    membershipAccess = listOf(MembershipAccess("org-a", "org:member", emptyList())),
                )
        auth.refreshAction = { refreshGate.await() }

        val share = submitShare("Explain this screenshot", listOf(uri))

        forwardShare(share, onFinally = { refreshGate.complete(Unit) }) { scenario ->
            node(hasSetTextAction()).assertIsDisplayed()
            text("Workflows").assertDoesNotExist()
            waitMainNode(hasSetTextAction() and hasText("Explain this screenshot"), 5_000)
            waitMainNode(hasContentDescription("screenshot.png"), 5_000)
            waitMainIdle(5_000) {
                val state = scenario.sessionModel().uiState.value
                val composer =
                    (state.opening as? OpeningWorkspace.Cached)?.draftComposer
                        ?: (state.opening as? OpeningWorkspace.CheckingAccess)?.draftComposer
                composer?.uiState?.value?.attachments(ComposerTarget())?.singleOrNull()?.staged ==
                    true
            }
            desc("screenshot.png").assertIsDisplayed()
            assertTrue(uploaded.isEmpty())
            assertNull(app.incomingShares.pending.value)

            refreshGate.complete(Unit)
            waitMainIdle(5_000) { uploaded.contains("screenshot.png") }
            assertEquals(listOf("screenshot.png"), uploaded)
        }
    }

    @Test
    fun warmShareFromSettingsNavigatesToNewChatAndRetainsSingleSessionModel() {
        withActivity { scenario ->
            waitMainText("New Message", timeoutMillis = 5_000)
            val initialSession = scenario.sessionModel()
            waitMainNode(hasContentDescription("Settings"), 5_000)
            desc("Settings").performClick()
            text("Appearance").assertExists()

            submitShare("Shared while in Settings")
            waitMainNode(hasSetTextAction() and hasText("Shared while in Settings"), 5_000)
            text("Appearance").assertDoesNotExist()
            assertSame(initialSession, scenario.sessionModel())
        }
    }

    @Test
    fun shareWaitsForInFlightOutsideProjectFirstSendThenOpensFreshNewChat() {
        // Hold the input before history can confirm it ahead of the send response.
        app.fixture.beforeCreateReturn = { app.sendGate.await() }
        withActivity(releaseSendGate = false) { scenario ->
            waitMainText("New Message", timeoutMillis = 5_000)
            text("New Message").performClick()
            node(hasSetTextAction()).performTextInput("First question")
            waitMainNode(hasContentDescription("Send") and isEnabled(), 5_000)
            desc("Send").performClick()
            waitMainIdle(5_000) {
                scenario.readyComposer()?.uiState?.value?.entry(ComposerTarget())?.pending !=
                    null &&
                    app.fixture.requests.any { it.requestUrl?.encodedPath == "/api/chat/events" }
            }

            val share = submitShare("Second shared question")
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(share.id, app.incomingShares.pending.value?.id)

            app.sendGate.countDown()
            val sharedDraft = hasSetTextAction() and hasText(share.text)
            waitMainIdle(5_000) { compose.onAllNodes(sharedDraft).fetchSemanticsNodes().size == 1 }
            assertNull(app.incomingShares.pending.value)
            assertEquals(1, app.fixture.created.size)
        }
    }

    @Test
    fun shareReceivedDuringChooseWorkspaceAppliesAfterSelection() {
        configureChooseWorkspace()
        val share = submitShare("Deferred until workspace selected")

        forwardShare(share) {
            waitMainText("Workspace B", timeoutMillis = 5_000)
            assertEquals(share.id, app.incomingShares.pending.value?.id)

            text("Workspace B").performClick()
            waitMainNode(hasSetTextAction() and hasText("Deferred until workspace selected"), 5_000)
            assertNull(app.incomingShares.pending.value)
        }
    }

    @Test
    fun signOutFromChooseWorkspaceClearsPendingShareWithoutConsumingIt() {
        configureChooseWorkspace()
        val share = submitShare("Must be cleared on sign out")

        forwardShare(share) { scenario ->
            waitMainText("Workspace B", timeoutMillis = 5_000)
            assertEquals(share.id, app.incomingShares.pending.value?.id)

            val sessionModel = scenario.sessionModel()
            scenario.onActivity { sessionModel.signOut(sessionModel.uiState.value.generation) }
            waitMainIdle(5_000) { app.incomingShares.pending.value == null }
        }
    }

    @Test
    fun largeSharedTextStaysWithinActivitySavedStatePolicyBudget() {
        val largeText = "Shared paragraph content. ".repeat(3_000)
        assertTrue(largeText.toByteArray().size > SavedStatePolicy.ACTIVITY_BYTES)

        val share = submitShare(largeText)

        forwardShare(share) { scenario ->
            waitMainIdle(5_000) {
                scenario.readyComposer()?.uiState?.value?.entry(ComposerTarget())?.text == largeText
            }
            compose.waitForIdle()
            // MainActivity.onSaveInstanceState runs SavedStatePolicy.verify(outState) in Debug.
            scenario.recreate()
            waitMainIdle(5_000) {
                scenario.readyComposer()?.uiState?.value?.entry(ComposerTarget())?.text == largeText
            }
            compose.waitForIdle()
            assertComposerSelectionEnd(largeText.length)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w840dp-h900dp-notnight")
    fun warmShareOnWideScreenDismissesWorkspaceChooserAndDraftImageViewer() {
        app.enableAttachmentFixture(CopyOnWriteArrayList(), extension = "png")
        val uri = registerSharedUri("content://com.external.gallery/first.png", ByteArray(64))

        withActivity { scenario ->
            waitMainNode(hasContentDescription("Switch workspace", substring = true), 5_000)
            submitShare("First", listOf(uri))
            scenario.awaitReadyAttachment()
            desc("Switch workspace", substring = true).performClick()
            waitMainNode(hasTestTag("workspace_popup"), 5_000)
            val composer = checkNotNull(scenario.readyComposer())
            scenario.onActivity {
                val key = composer.uiState.value.attachments(ComposerTarget()).single().key
                composer.showDraftPreview(
                    ChatDraftPreviewVisit(
                        targetKey = "new:",
                        draftKey = "new:",
                        target = ChatDraftPreviewTarget.Images(listOf(key), 0),
                        restoreKeyboard = false,
                    ),
                )
            }

            submitShare("Second wide share")
            waitMainNode(
                hasSetTextAction() and hasText("Second wide share", substring = true),
                5_000,
            )
            compose.onNodeWithTag("workspace_popup").assertDoesNotExist()
            assertComposerSelectionEnd("First\n\nSecond wide share".length)
            assertNull(checkNotNull(scenario.readyComposer()).draftPreviewVisit)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w411dp-h360dp-notnight")
    fun returningToNewChatAfterSharePreservesReopenedDraftAttachmentsSheet() {
        app.enableAttachmentFixture(CopyOnWriteArrayList(), extension = "png")
        val uri = registerSharedUri("content://com.external.docs/note.txt", "note".toByteArray())

        submitShare("Compact share", listOf(uri))
        withActivity { scenario ->
            scenario.awaitReadyAttachment()
            val composer = checkNotNull(scenario.readyComposer())
            scenario.onActivity {
                val key = composer.uiState.value.attachments(ComposerTarget()).single().key
                assertTrue(composer.attachmentFile(key).delete())
            }
            waitMainNode(hasContentDescription("Attachment count 1"), 5_000)
            desc("Attachment count 1").performClick()
            text("Done").assertIsDisplayed()
            desc("note.txt").performClick()

            waitMainIdle(5_000) { !hasAny(hasText("Done")) }
            desc("Back").performClick()
            waitMainText("Done", timeoutMillis = 5_000)
            desc("note.txt").assertIsDisplayed()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(
        qualifiers = "en-rUS-w400dp-h800dp",
        application = ComposerReceiveContentApplication::class,
    )
    fun pastingDuringWorkspacePreparingStagesLocallyAndAutoUploadsWhenReady() {
        val receiveApp = app as ComposerReceiveContentApplication
        val auth = receiveApp.authentication as TestAuthentication
        val refreshGate = CompletableDeferred<Unit>()
        auth.state.value =
            testAuthenticationState()
                .copy(
                    membershipAccess = listOf(MembershipAccess("org-a", "org:member", emptyList())),
                )
        auth.refreshAction = { refreshGate.await() }

        val uri =
            registerTestContentProvider(
                context = receiveApp,
                authority = "com.external.ui.preparing",
                path = "early.png",
                displayName = "early.png",
                mimeType = "image/png",
                bytes = testPngBytes(),
            )

        withActivity(onFinally = { refreshGate.complete(Unit) }) { scenario ->
            waitMainText("New Message")
            text("New Message").performClick()
            val input = tag("message_input").assertIsDisplayed()
            input.performClick()

            receiveApp.clipboardManager().setPrimaryClip(imageClip(uri))
            input.performSemanticsAction(SemanticsActions.PasteText)

            waitDesc("early.png")
            waitMainIdle {
                val state = scenario.sessionModel().uiState.value
                val composer =
                    (state.opening as? OpeningWorkspace.Cached)?.draftComposer
                        ?: (state.opening as? OpeningWorkspace.CheckingAccess)?.draftComposer
                val item = composer?.uiState?.value?.attachments(ComposerTarget())?.singleOrNull()
                item?.staged == true && item.reference == null
            }
            assertTrue(receiveApp.uploadedFilenames.isEmpty())

            refreshGate.complete(Unit)
            waitMainIdle { receiveApp.uploadedFilenames.contains("early.png") }
            waitMainIdle {
                val item =
                    scenario
                        .readyComposer()
                        ?.uiState
                        ?.value
                        ?.attachments(ComposerTarget())
                        ?.singleOrNull()
                item?.reference != null && item.failure == null
            }
            assertEquals(listOf("early.png"), receiveApp.uploadedFilenames.toList())
        }
    }
}
