package ai.okou.android

import ai.okou.android.auth.AuthenticationState
import ai.okou.android.auth.MembershipAccess
import ai.okou.android.auth.NativeSession
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.WorkspaceMembership
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatAttachmentService
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ChatDraftPreviewTarget
import ai.okou.android.chat.ChatDraftPreviewVisit
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.ServerDraftTarget
import ai.okou.android.chat.plainDraftDocument
import ai.okou.android.share.IncomingShare
import ai.okou.android.state.SavedStatePolicy
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsProperties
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

    @Test
    fun coldStartShareShowsTextAndStagedAttachmentBeforeVerificationAndUploadsOnceReady() {
        val uploaded = CopyOnWriteArrayList<String>()
        enableAttachmentFixture(uploaded)
        val uri = Uri.parse("content://com.external.gallery/screenshot.png")
        shadowOf(app.contentResolver).registerInputStream(uri, ByteArray(64).inputStream())

        val auth = app.authentication as TestAuthentication
        val refreshGate = CompletableDeferred<Unit>()
        auth.state.value =
            testAuthenticationState()
                .copy(
                    membershipAccess = listOf(MembershipAccess("org-a", "org:member", emptyList())),
                )
        auth.refreshAction = { refreshGate.await() }
        app.contextGate.countDown()
        app.sendGate.countDown()

        val share = IncomingShare(text = "Explain this screenshot", uris = listOf(uri))
        app.incomingShares.submit(share)

        val scenario =
            ActivityScenario.launch<MainActivity>(buildMainShareForwardIntent(app, share))
        try {
            compose.onNode(hasSetTextAction()).assertIsDisplayed()
            compose.onNodeWithText("Workflows").assertDoesNotExist()
            waitUntilIdle {
                compose
                    .onAllNodes(hasSetTextAction() and hasText("Explain this screenshot"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            waitUntilIdle {
                compose
                    .onAllNodes(hasContentDescription("screenshot.png"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            waitUntilIdle {
                var staged = false
                scenario.onActivity { activity ->
                    val state = ViewModelProvider(activity)[SessionModel::class.java].uiState.value
                    val composer =
                        (state.opening as? OpeningWorkspace.Cached)?.draftComposer
                            ?: (state.opening as? OpeningWorkspace.CheckingAccess)?.draftComposer
                    staged =
                        composer
                            ?.uiState
                            ?.value
                            ?.attachments(ComposerTarget())
                            ?.singleOrNull()
                            ?.staged == true
                }
                staged
            }
            compose.onNodeWithContentDescription("screenshot.png").assertIsDisplayed()
            assertTrue(uploaded.isEmpty())
            assertNull(app.incomingShares.pending.value)

            refreshGate.complete(Unit)
            waitUntilIdle { uploaded.contains("screenshot.png") }
            assertEquals(listOf("screenshot.png"), uploaded)
        } finally {
            refreshGate.complete(Unit)
            scenario.close()
        }
    }

    @Test
    fun warmShareFromSettingsNavigatesToNewChatAndRetainsSingleSessionModel() {
        app.contextGate.countDown()
        app.sendGate.countDown()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            waitUntilIdle {
                compose.onAllNodes(hasText("New chat")).fetchSemanticsNodes().isNotEmpty()
            }
            lateinit var initialSession: SessionModel
            scenario.onActivity { activity ->
                initialSession = ViewModelProvider(activity)[SessionModel::class.java]
            }
            waitUntilIdle {
                compose
                    .onAllNodes(hasContentDescription("Settings"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithContentDescription("Settings").performClick()
            compose.onNodeWithText("Display mode").assertExists()

            val share = IncomingShare(text = "Shared while in Settings")
            app.incomingShares.submit(share)
            waitUntilIdle {
                compose
                    .onAllNodes(hasSetTextAction() and hasText("Shared while in Settings"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithText("Display mode").assertDoesNotExist()
            scenario.onActivity { activity ->
                assertSame(initialSession, ViewModelProvider(activity)[SessionModel::class.java])
            }
        } finally {
            scenario.close()
        }
    }

    @Test
    fun shareWaitsForInFlightOutsideProjectFirstSendThenOpensFreshNewChat() {
        // Hold the input before history can confirm it ahead of the send response.
        app.fixture.beforeCreateReturn = { app.sendGate.await() }
        app.contextGate.countDown()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            waitUntilIdle {
                compose.onAllNodes(hasText("New chat")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("New chat").performClick()
            compose.onNode(hasSetTextAction()).performTextInput("First question")
            waitUntilIdle {
                compose
                    .onAllNodes(hasContentDescription("Send") and isEnabled())
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithContentDescription("Send").performClick()
            waitUntilIdle {
                var pending = false
                scenario.onActivity { activity ->
                    pending =
                        ViewModelProvider(activity)[SessionModel::class.java]
                            .uiState
                            .value
                            .ready
                            ?.composer
                            ?.uiState
                            ?.value
                            ?.entry(ComposerTarget())
                            ?.pending != null
                }
                pending &&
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
        } finally {
            app.sendGate.countDown()
            scenario.close()
        }
    }

    @Test
    fun shareReceivedDuringChooseWorkspaceAppliesAfterSelection() {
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
        app.contextGate.countDown()
        app.sendGate.countDown()

        val share = IncomingShare(text = "Deferred until workspace selected")
        app.incomingShares.submit(share)

        val scenario =
            ActivityScenario.launch<MainActivity>(buildMainShareForwardIntent(app, share))
        try {
            waitUntilIdle {
                compose.onAllNodes(hasText("Workspace B")).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(share.id, app.incomingShares.pending.value?.id)

            compose.onNodeWithText("Workspace B").performClick()
            waitUntilIdle {
                compose
                    .onAllNodes(hasSetTextAction() and hasText("Deferred until workspace selected"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            assertNull(app.incomingShares.pending.value)
        } finally {
            scenario.close()
        }
    }

    @Test
    fun signOutFromChooseWorkspaceClearsPendingShareWithoutConsumingIt() {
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
        app.contextGate.countDown()
        app.sendGate.countDown()

        val share = IncomingShare(text = "Must be cleared on sign out")
        app.incomingShares.submit(share)

        val scenario =
            ActivityScenario.launch<MainActivity>(buildMainShareForwardIntent(app, share))
        try {
            waitUntilIdle {
                compose.onAllNodes(hasText("Workspace B")).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(share.id, app.incomingShares.pending.value?.id)

            scenario.onActivity { activity ->
                val sessionModel = ViewModelProvider(activity)[SessionModel::class.java]
                sessionModel.signOut(sessionModel.uiState.value.generation)
            }
            waitUntilIdle { app.incomingShares.pending.value == null }
        } finally {
            scenario.close()
        }
    }

    @Test
    fun largeSharedTextStaysWithinActivitySavedStatePolicyBudget() {
        app.contextGate.countDown()
        app.sendGate.countDown()
        val largeText = "Shared paragraph content. ".repeat(3_000)
        assertTrue(largeText.toByteArray().size > SavedStatePolicy.ACTIVITY_BYTES)

        val share = IncomingShare(text = largeText)
        app.incomingShares.submit(share)

        val scenario =
            ActivityScenario.launch<MainActivity>(buildMainShareForwardIntent(app, share))
        try {
            waitUntilIdle {
                var text: String? = null
                scenario.onActivity { activity ->
                    val model = ViewModelProvider(activity)[SessionModel::class.java]
                    text =
                        model.uiState.value.ready
                            ?.composer
                            ?.uiState
                            ?.value
                            ?.entry(ComposerTarget())
                            ?.text
                }
                text == largeText
            }
            compose.waitForIdle()
            // MainActivity.onSaveInstanceState runs SavedStatePolicy.verify(outState) in Debug.
            scenario.recreate()
            waitUntilIdle {
                var restoredText: String? = null
                scenario.onActivity { activity ->
                    val model = ViewModelProvider(activity)[SessionModel::class.java]
                    restoredText =
                        model.uiState.value.ready
                            ?.composer
                            ?.uiState
                            ?.value
                            ?.entry(ComposerTarget())
                            ?.text
                }
                restoredText == largeText
            }
            compose.waitForIdle()
            assertEquals(
                TextRange(largeText.length),
                compose
                    .onNode(hasSetTextAction())
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.TextSelectionRange],
            )
        } finally {
            scenario.close()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w840dp-h900dp-notnight")
    fun warmShareOnWideScreenDismissesWorkspaceChooserAndDraftImageViewer() {
        val uploaded = CopyOnWriteArrayList<String>()
        enableAttachmentFixture(uploaded)
        val uri = Uri.parse("content://com.external.gallery/first.png")
        shadowOf(app.contentResolver).registerInputStream(uri, ByteArray(64).inputStream())
        app.contextGate.countDown()
        app.sendGate.countDown()

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            waitUntilIdle {
                compose
                    .onAllNodes(hasContentDescription("Switch workspace", substring = true))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            app.incomingShares.submit(IncomingShare(text = "First", uris = listOf(uri)))
            waitUntilIdle {
                var readyAttachment = false
                scenario.onActivity { activity ->
                    val attachment =
                        ViewModelProvider(activity)[SessionModel::class.java]
                            .uiState
                            .value
                            .ready
                            ?.composer
                            ?.uiState
                            ?.value
                            ?.attachments(ComposerTarget())
                            ?.singleOrNull()
                    readyAttachment = attachment?.staged == true && attachment.reference != null
                }
                readyAttachment
            }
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
            waitUntilIdle {
                compose
                    .onAllNodes(
                        hasSetTextAction() and hasText("Second wide share", substring = true),
                    )
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithText("Switch workspace").assertDoesNotExist()
            assertEquals(
                TextRange("First\n\nSecond wide share".length),
                compose
                    .onNode(hasSetTextAction())
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.TextSelectionRange],
            )
            scenario.onActivity { activity ->
                val composer =
                    checkNotNull(
                        ViewModelProvider(activity)[SessionModel::class.java]
                            .uiState
                            .value
                            .ready
                            ?.composer,
                    )
                assertNull(composer.draftPreviewVisit)
            }
        } finally {
            scenario.close()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w411dp-h360dp-notnight")
    fun returningToNewChatAfterSharePreservesReopenedDraftAttachmentsSheet() {
        val uploaded = CopyOnWriteArrayList<String>()
        enableAttachmentFixture(uploaded)
        val uri = Uri.parse("content://com.external.docs/note.txt")
        shadowOf(app.contentResolver).registerInputStream(uri, "note".byteInputStream())
        app.contextGate.countDown()
        app.sendGate.countDown()

        app.incomingShares.submit(IncomingShare(text = "Compact share", uris = listOf(uri)))
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            waitUntilIdle {
                var readyAttachment = false
                scenario.onActivity { activity ->
                    val attachment =
                        ViewModelProvider(activity)[SessionModel::class.java]
                            .uiState
                            .value
                            .ready
                            ?.composer
                            ?.uiState
                            ?.value
                            ?.attachments(ComposerTarget())
                            ?.singleOrNull()
                    readyAttachment = attachment?.staged == true && attachment.reference != null
                }
                readyAttachment
            }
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
            waitUntilIdle {
                compose
                    .onAllNodes(hasContentDescription("Attachment count 1"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.onNodeWithContentDescription("Attachment count 1").performClick()
            compose.onNodeWithText("Done").assertIsDisplayed()
            compose.onNodeWithContentDescription("note.txt").performClick()

            waitUntilIdle { compose.onAllNodes(hasText("Done")).fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithContentDescription("Back").performClick()
            waitUntilIdle { compose.onAllNodes(hasText("Done")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription("note.txt").assertIsDisplayed()
        } finally {
            scenario.close()
        }
    }
}
