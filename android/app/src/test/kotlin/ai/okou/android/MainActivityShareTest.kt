package ai.okou.android

import ai.okou.android.auth.AuthenticationState
import ai.okou.android.auth.MembershipAccess
import ai.okou.android.auth.NativeSession
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.WorkspaceMembership
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatAttachmentService
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ChatDraftPreviewTarget
import ai.okou.android.chat.ChatDraftPreviewVisit
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.ServerDraftTarget
import ai.okou.android.chat.plainDraftDocument
import ai.okou.android.share.IncomingShare
import ai.okou.android.state.SavedStatePolicy
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import java.io.File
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
import org.junit.runners.model.MultipleFailureException
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w411dp-h731dp-notnight",
    application = ComposerRootApplication::class,
)
class MainActivityShareTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val app: ComposerRootApplication
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun closeFixture() {
        app.contextGate.countDown()
        app.sendGate.countDown()
        val failures = mutableListOf<Throwable>()
        for (cleanup in
            listOf<() -> Unit>(
                { runBlocking { checkNotNull(app.journalStore).close() } },
                { app.fixture.close() },
                { app.cacheSnapshot.restore() },
            )) {
            try {
                cleanup()
            } catch (error: Throwable) {
                failures += error
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun enableAttachmentFixture(uploadedNames: MutableList<String>) {
        val delegate = app.composerService
        val uploads =
            object : ChatAttachmentService {
                override suspend fun uploadChatAttachment(
                    file: File,
                    attachment: DraftChatAttachment,
                    progress: (Long) -> Unit,
                ): ChatAttachmentReference {
                    uploadedNames += attachment.filename
                    return ChatAttachmentReference(
                        attachment.key,
                        attachment.filename,
                        attachment.contentType,
                        file.length(),
                        "/artifacts/${attachment.key.replace("-", "")}.png",
                    )
                }

                override suspend fun saveAttachmentDraft(
                    target: ServerDraftTarget,
                    text: String,
                    attachments: List<ChatAttachmentReference>,
                ) {
                    app.fixture.drafts["/api/chat-drafts/composer"] =
                        plainDraftDocument(text, attachments)
                }
            }
        app.composerService =
            object : ChatComposerService by delegate {
                override val attachmentService: ChatAttachmentService = uploads
            }
    }

    private fun waitUntilIdle(timeoutMillis: Long = 5_000, condition: () -> Boolean) {
        compose.waitUntil(timeoutMillis) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }

    private fun waitNode(matcher: SemanticsMatcher) {
        waitUntilIdle { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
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
            app.sendGate.countDown()
            onFinally()
            scenario.close()
        }
    }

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
        onActivity { model = ViewModelProvider(it)[SessionModel::class.java] }
        return model
    }

    private fun ActivityScenario<MainActivity>.readyComposer(): ChatComposerModel? =
        sessionModel().uiState.value.ready?.composer

    private fun ActivityScenario<MainActivity>.awaitReadyAttachment() {
        waitUntilIdle {
            val attachment =
                readyComposer()?.uiState?.value?.attachments(ComposerTarget())?.singleOrNull()
            attachment?.staged == true && attachment.reference != null
        }
    }

    private fun assertComposerSelectionEnd(expected: Int) {
        assertEquals(
            TextRange(expected),
            compose
                .onNode(hasSetTextAction())
                .fetchSemanticsNode()
                .config[SemanticsProperties.TextSelectionRange],
        )
    }

    @Test
    fun coldStartShareShowsTextAndStagedAttachmentBeforeVerificationAndUploadsOnceReady() {
        val uploaded = CopyOnWriteArrayList<String>()
        enableAttachmentFixture(uploaded)
        val uri = registerSharedUri("content://com.external.gallery/screenshot.png", ByteArray(64))

        val auth = app.authentication as TestAuthentication
        val refreshGate = CompletableDeferred<Unit>()
        auth.state.value =
            testAuthenticationState()
                .copy(
                    membershipAccess = listOf(MembershipAccess("org-a", "org:member", emptyList())),
                )
        auth.refreshAction = { refreshGate.await() }

        val share = IncomingShare(text = "Explain this screenshot", uris = listOf(uri))
        app.incomingShares.submit(share)

        withActivity(
            intent = buildMainShareForwardIntent(app, share),
            onFinally = { refreshGate.complete(Unit) },
        ) { scenario ->
            compose.onNode(hasSetTextAction()).assertIsDisplayed()
            compose.onNodeWithText("Workflows").assertDoesNotExist()
            waitNode(hasSetTextAction() and hasText("Explain this screenshot"))
            waitNode(hasContentDescription("screenshot.png"))
            waitUntilIdle {
                val state = scenario.sessionModel().uiState.value
                val composer =
                    (state.opening as? OpeningWorkspace.Cached)?.draftComposer
                        ?: (state.opening as? OpeningWorkspace.CheckingAccess)?.draftComposer
                composer?.uiState?.value?.attachments(ComposerTarget())?.singleOrNull()?.staged ==
                    true
            }
            compose.onNodeWithContentDescription("screenshot.png").assertIsDisplayed()
            assertTrue(uploaded.isEmpty())
            assertNull(app.incomingShares.pending.value)

            refreshGate.complete(Unit)
            waitUntilIdle { uploaded.contains("screenshot.png") }
            assertEquals(listOf("screenshot.png"), uploaded)
        }
    }

    @Test
    fun warmShareFromSettingsNavigatesToNewChatAndRetainsSingleSessionModel() {
        withActivity { scenario ->
            waitNode(hasText("New chat"))
            val initialSession = scenario.sessionModel()
            waitNode(hasContentDescription("Settings"))
            compose.onNodeWithContentDescription("Settings").performClick()
            compose.onNodeWithText("Display mode").assertExists()

            app.incomingShares.submit(IncomingShare(text = "Shared while in Settings"))
            waitNode(hasSetTextAction() and hasText("Shared while in Settings"))
            compose.onNodeWithText("Display mode").assertDoesNotExist()
            assertSame(initialSession, scenario.sessionModel())
        }
    }

    @Test
    fun shareWaitsForInFlightOutsideProjectFirstSendThenOpensFreshNewChat() {
        // Hold the input before history can confirm it ahead of the send response.
        app.fixture.beforeCreateReturn = { app.sendGate.await() }
        withActivity(releaseSendGate = false) { scenario ->
            waitNode(hasText("New chat"))
            compose.onNodeWithText("New chat").performClick()
            compose.onNode(hasSetTextAction()).performTextInput("First question")
            waitNode(hasContentDescription("Send") and isEnabled())
            compose.onNodeWithContentDescription("Send").performClick()
            waitUntilIdle {
                scenario.readyComposer()?.uiState?.value?.entry(ComposerTarget())?.pending !=
                    null &&
                    app.fixture.requests.any { it.requestUrl?.encodedPath == "/api/chat/events" }
            }

            val share = IncomingShare(text = "Second shared question")
            app.incomingShares.submit(share)
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(share.id, app.incomingShares.pending.value?.id)

            app.sendGate.countDown()
            val sharedDraft = hasSetTextAction() and hasText(share.text)
            waitUntilIdle { compose.onAllNodes(sharedDraft).fetchSemanticsNodes().size == 1 }
            assertNull(app.incomingShares.pending.value)
            assertEquals(1, app.fixture.created.size)
        }
    }

    @Test
    fun shareReceivedDuringChooseWorkspaceAppliesAfterSelection() {
        configureChooseWorkspace()
        val share = IncomingShare(text = "Deferred until workspace selected")
        app.incomingShares.submit(share)

        withActivity(intent = buildMainShareForwardIntent(app, share)) {
            waitNode(hasText("Workspace B"))
            assertEquals(share.id, app.incomingShares.pending.value?.id)

            compose.onNodeWithText("Workspace B").performClick()
            waitNode(hasSetTextAction() and hasText("Deferred until workspace selected"))
            assertNull(app.incomingShares.pending.value)
        }
    }

    @Test
    fun signOutFromChooseWorkspaceClearsPendingShareWithoutConsumingIt() {
        configureChooseWorkspace()
        val share = IncomingShare(text = "Must be cleared on sign out")
        app.incomingShares.submit(share)

        withActivity(intent = buildMainShareForwardIntent(app, share)) { scenario ->
            waitNode(hasText("Workspace B"))
            assertEquals(share.id, app.incomingShares.pending.value?.id)

            scenario.onActivity { activity ->
                val sessionModel = ViewModelProvider(activity)[SessionModel::class.java]
                sessionModel.signOut(sessionModel.uiState.value.generation)
            }
            waitUntilIdle { app.incomingShares.pending.value == null }
        }
    }

    @Test
    fun largeSharedTextStaysWithinActivitySavedStatePolicyBudget() {
        val largeText = "Shared paragraph content. ".repeat(3_000)
        assertTrue(largeText.toByteArray().size > SavedStatePolicy.ACTIVITY_BYTES)

        val share = IncomingShare(text = largeText)
        app.incomingShares.submit(share)

        withActivity(intent = buildMainShareForwardIntent(app, share)) { scenario ->
            waitUntilIdle {
                scenario.readyComposer()?.uiState?.value?.entry(ComposerTarget())?.text == largeText
            }
            compose.waitForIdle()
            // MainActivity.onSaveInstanceState runs SavedStatePolicy.verify(outState) in Debug.
            scenario.recreate()
            waitUntilIdle {
                scenario.readyComposer()?.uiState?.value?.entry(ComposerTarget())?.text == largeText
            }
            compose.waitForIdle()
            assertComposerSelectionEnd(largeText.length)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w840dp-h900dp-notnight")
    fun warmShareOnWideScreenDismissesWorkspaceChooserAndDraftImageViewer() {
        enableAttachmentFixture(CopyOnWriteArrayList())
        val uri = registerSharedUri("content://com.external.gallery/first.png", ByteArray(64))

        withActivity { scenario ->
            waitNode(hasContentDescription("Switch workspace", substring = true))
            app.incomingShares.submit(IncomingShare(text = "First", uris = listOf(uri)))
            scenario.awaitReadyAttachment()
            compose
                .onNodeWithContentDescription("Switch workspace", substring = true)
                .performClick()
            compose.onNodeWithText("Switch workspace").assertIsDisplayed()
            scenario.onActivity { activity ->
                val composer =
                    checkNotNull(
                        ViewModelProvider(activity)[SessionModel::class.java]
                            .uiState
                            .value
                            .ready
                            ?.composer,
                    )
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

            app.incomingShares.submit(IncomingShare(text = "Second wide share"))
            waitNode(hasSetTextAction() and hasText("Second wide share", substring = true))
            compose.onNodeWithText("Switch workspace").assertDoesNotExist()
            assertComposerSelectionEnd("First\n\nSecond wide share".length)
            assertNull(checkNotNull(scenario.readyComposer()).draftPreviewVisit)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w411dp-h360dp-notnight")
    fun returningToNewChatAfterSharePreservesReopenedDraftAttachmentsSheet() {
        enableAttachmentFixture(CopyOnWriteArrayList())
        val uri = registerSharedUri("content://com.external.docs/note.txt", "note".toByteArray())

        app.incomingShares.submit(IncomingShare(text = "Compact share", uris = listOf(uri)))
        withActivity { scenario ->
            scenario.awaitReadyAttachment()
            scenario.onActivity { activity ->
                val composer =
                    checkNotNull(
                        ViewModelProvider(activity)[SessionModel::class.java]
                            .uiState
                            .value
                            .ready
                            ?.composer,
                    )
                val key = composer.uiState.value.attachments(ComposerTarget()).single().key
                assertTrue(composer.attachmentFile(key).delete())
            }
            waitNode(hasContentDescription("Attachment count 1"))
            compose.onNodeWithContentDescription("Attachment count 1").performClick()
            compose.onNodeWithText("Done").assertIsDisplayed()
            compose.onNodeWithContentDescription("note.txt").performClick()

            waitUntilIdle { compose.onAllNodes(hasText("Done")).fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithContentDescription("Back").performClick()
            waitNode(hasText("Done"))
            compose.onNodeWithContentDescription("note.txt").assertIsDisplayed()
        }
    }
}
