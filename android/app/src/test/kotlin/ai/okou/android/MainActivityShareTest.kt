package ai.okou.android

import ai.okou.android.auth.*
import ai.okou.android.chat.*
import ai.okou.android.share.IncomingShare
import ai.okou.android.state.SavedStatePolicy
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.test.core.app.*
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w411dp-h731dp-notnight",
    application = ComposerRootApplication::class,
)
internal class MainActivityShareTest : EmptyComposeFixture() {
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
            if (intent != null) ActivityScenario.launch<MainActivity>(intent)
            else ActivityScenario.launch(MainActivity::class.java)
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
    ) = withActivity(buildMainShareForwardIntent(app, share), onFinally = onFinally, block = block)

    private fun registerSharedUri(uriString: String, bytes: ByteArray): Uri {
        val uri = Uri.parse(uriString)
        shadowOf(app.contentResolver).registerInputStream(uri, bytes.inputStream())
        return uri
    }

    private fun configureChooseWorkspace() {
        val auth = app.authentication as TestAuthentication
        val nativeSession =
            NativeSession(
                userId = "user-a",
                sessionId = "session-a",
                workspaceId = null,
                active = false,
                choosingWorkspace = true,
            )
        auth.state.value = AuthenticationState(initialized = true, session = nativeSession)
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

    private fun ActivityScenario<MainActivity>.awaitReadyAttachment() =
        waitMainIdle(5_000) {
            val attachment =
                readyComposer()?.uiState?.value?.attachments(ComposerTarget())?.singleOrNull()
            attachment?.staged == true && attachment.reference != null
        }

    private fun assertComposerSelectionEnd(expected: Int) =
        assertEquals(TextRange(expected), node(hasSetTextAction()).selectionRange())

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
            assertMissing("Workflows")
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
            assertTrue(app.incomingShares.pending.value.isEmpty())
            refreshGate.complete(Unit)
            waitMainIdle(5_000) { uploaded.contains("screenshot.png") }
            assertEquals(listOf("screenshot.png"), uploaded)
        }
    }

    @Test
    fun warmShareFromSettingsNavigatesToNewChatAndRetainsSingleSessionModel() =
        withActivity { scenario ->
            waitMainText("New Message", timeoutMillis = 5_000)
            val initialSession = scenario.sessionModel()
            waitMainNode(hasContentDescription("Settings"), 5_000)
            desc("Settings").clickAndExpect { text("Credit balance").assertIsDisplayed() }
            submitShare("Shared while in Settings")
            waitMainNode(hasSetTextAction() and hasText("Shared while in Settings"), 5_000)
            assertMissing("Credit balance")
            assertSame(initialSession, scenario.sessionModel())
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
            assertEquals(listOf(share.id), app.incomingShares.pending.value.map { it.id })
            app.sendGate.countDown()
            val sharedDraft = hasSetTextAction() and hasText(share.text)
            waitMainIdle(5_000) { nodeCount(sharedDraft) == 1 }
            assertTrue(app.incomingShares.pending.value.isEmpty())
            assertEquals(1, app.fixture.created.size)
        }
    }

    @Test
    fun consecutiveSharesDuringInFlightFirstSendPopulateFreshDraftInOrder() {
        val uploaded = CopyOnWriteArrayList<String>()
        app.enableAttachmentFixture(uploaded, extension = "png")
        val uri = registerSharedUri("content://com.external.gallery/first.png", ByteArray(64))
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
            val firstShare = submitShare("First shared note", listOf(uri))
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(firstShare.id), app.incomingShares.pending.value.map { it.id })

            val secondShare = submitShare("Second shared note")
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                listOf(firstShare.id, secondShare.id),
                app.incomingShares.pending.value.map { it.id },
            )

            app.sendGate.countDown()
            val expectedText = "First shared note\n\nSecond shared note"
            waitMainIdle(5_000) {
                val composer = scenario.readyComposer()?.uiState?.value
                val attachment = composer?.attachments(ComposerTarget())?.singleOrNull()
                composer?.entry(ComposerTarget())?.text == expectedText &&
                    attachment?.filename == "first.png" &&
                    attachment.reference != null &&
                    app.incomingShares.pending.value.isEmpty()
            }
            waitMainNode(hasSetTextAction() and hasText(expectedText), 5_000)
            desc("first.png").assertIsDisplayed()
            assertEquals(listOf("first.png"), uploaded.toList())
            assertEquals(1, app.fixture.created.size)
            assertEquals(1, app.fixture.inputs.size)
            val createdThreadId = app.fixture.created.single().str("clientThreadId")
            val createdDraft =
                scenario.readyComposer()?.uiState?.value?.entry(ComposerTarget(createdThreadId))
            assertEquals("", createdDraft?.text)
        }
    }

    @Test
    fun shareReceivedDuringChooseWorkspaceAppliesAfterSelection() {
        configureChooseWorkspace()
        val share = submitShare("Deferred until workspace selected")
        forwardShare(share) {
            waitMainText("Workspace B", timeoutMillis = 5_000)
            assertEquals(listOf(share.id), app.incomingShares.pending.value.map { it.id })
            text("Workspace B").performClick()
            waitMainNode(hasSetTextAction() and hasText("Deferred until workspace selected"), 5_000)
            assertTrue(app.incomingShares.pending.value.isEmpty())
        }
    }

    @Test
    fun consecutiveSharesDuringChooseWorkspaceApplyInOrderAfterSelection() {
        val uploaded = CopyOnWriteArrayList<String>()
        app.enableAttachmentFixture(uploaded, extension = "png")
        val uri = registerSharedUri("content://com.external.gallery/chooser.png", ByteArray(64))
        configureChooseWorkspace()
        val firstShare = submitShare("First chooser share", listOf(uri))
        forwardShare(firstShare) { scenario ->
            waitMainText("Workspace B", timeoutMillis = 5_000)
            assertEquals(listOf(firstShare.id), app.incomingShares.pending.value.map { it.id })

            val secondShare = submitShare("Second chooser share")
            compose.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                listOf(firstShare.id, secondShare.id),
                app.incomingShares.pending.value.map { it.id },
            )

            text("Workspace B").performClick()
            val expectedText = "First chooser share\n\nSecond chooser share"
            waitMainIdle(5_000) {
                val composer = scenario.readyComposer()?.uiState?.value
                val attachment = composer?.attachments(ComposerTarget())?.singleOrNull()
                composer?.entry(ComposerTarget())?.text == expectedText &&
                    attachment?.filename == "chooser.png" &&
                    attachment.reference != null &&
                    app.incomingShares.pending.value.isEmpty()
            }
            waitMainNode(hasSetTextAction() and hasText(expectedText), 5_000)
            desc("chooser.png").assertIsDisplayed()
            assertEquals(listOf("chooser.png"), uploaded.toList())
            assertTrue(app.fixture.created.isEmpty())
            assertTrue(app.fixture.inputs.isEmpty())
        }
    }

    @Test
    fun signOutFromChooseWorkspaceClearsPendingShareWithoutConsumingIt() {
        configureChooseWorkspace()
        val firstShare = submitShare("Must be cleared on sign out")
        val secondShare = submitShare("Second share also cleared on sign out")
        forwardShare(firstShare) { scenario ->
            waitMainText("Workspace B", timeoutMillis = 5_000)
            assertEquals(
                listOf(firstShare.id, secondShare.id),
                app.incomingShares.pending.value.map { it.id },
            )
            val sessionModel = scenario.sessionModel()
            scenario.onActivity { sessionModel.signOut(sessionModel.uiState.value.generation) }
            waitMainIdle(5_000) { app.incomingShares.pending.value.isEmpty() }
        }
    }

    @Test
    fun largeSharedTextStaysWithinActivitySavedStatePolicyBudget() {
        val largeText = "Shared paragraph content. ".repeat(3_000)
        assertTrue(largeText.toByteArray().size > SavedStatePolicy.ACTIVITY_BYTES)
        forwardShare(submitShare(largeText)) { scenario ->
            waitMainIdle(5_000) {
                scenario.readyComposer()?.uiState?.value?.entry(ComposerTarget())?.text == largeText
            }
            compose.waitForIdle()
            // MainActivity.onSaveInstanceState runs SavedStatePolicy.verify(outState) in Debug.
            scenario.recreate()
            waitMainIdle(5_000) {
                scenario.readyComposer()?.uiState?.value?.entry(ComposerTarget())?.text == largeText
            }
            compose.expectAfterIdle { assertComposerSelectionEnd(largeText.length) }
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
                val chatDraftPreviewVisit =
                    ChatDraftPreviewVisit(
                        targetKey = "new:",
                        draftKey = "new:",
                        target = ChatDraftPreviewTarget.Images(listOf(key), 0),
                        restoreKeyboard = false,
                    )
                composer.showDraftPreview(chatDraftPreviewVisit)
            }
            submitShare("Second wide share")
            val matcher = hasSetTextAction() and hasText("Second wide share", substring = true)
            waitMainNode(matcher, 5_000)
            tag("workspace_popup").assertDoesNotExist()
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
            desc("Attachment count 1").clickAndExpect { assertDisplayed("Done") }
            desc("note.txt").clickAndExpect { waitMainIdle(5_000) { !hasAny(hasText("Done")) } }
            clickBackAndExpect { waitMainText("Done", timeoutMillis = 5_000) }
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
