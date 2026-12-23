package ai.okou.android

import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatAttachmentPicker
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatAttachmentService
import ai.okou.android.chat.ChatComposerField
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ComposerInlineContent
import ai.okou.android.chat.ComposerInlineMention
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerMentionTarget
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ComposerTextController
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.MentionToken
import ai.okou.android.chat.ServerDraftTarget
import ai.okou.android.chat.StubContentProvider
import ai.okou.android.chat.insertMention
import ai.okou.android.chat.replaceSelection
import ai.okou.android.entry.PendingComposerEntry
import ai.okou.android.entry.PendingComposerEntryKind
import ai.okou.android.state.JournalEditor
import android.content.ClipData
import android.content.ClipDescription
import android.content.ContentResolver
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.provider.OpenableColumns
import android.view.DragEvent
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver

open class ComposerReceiveContentApplication : ComposerRootApplication() {
    val uploadedFilenames = CopyOnWriteArrayList<String>()

    override fun onCreate() {
        super.onCreate()
        enableAttachmentFixture(uploadedFilenames, extension = null)
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ComposerReceiveContentApplication::class,
)
internal class ChatComposerReceiveContentRootTest : ChatComposerRootTestFixture() {
    @Test
    fun pastingMediaOnlyClipAttachesImageAndPreservesDraftTextAndSelection() {
        val uri = registerExternalFile("com.external.ui.paste", "pasted.png")
        val input = openFocusedInput("Keep this draft")
        input.performTextInputSelection(TextRange(5, 9))

        pasteClip(input, imageClip(uri))

        val attachment = awaitUploadedAttachment("pasted.png")
        assertEquals("pasted.png", attachment.filename)
        assertEquals("image/png", attachment.contentType)
        assertNotNull(attachment.reference)
        input.assertTextContains("Keep this draft")
        assertEquals("Keep this draft", draftText())
        assertEquals(TextRange(5, 9), input.selectionRange())
    }

    @Test
    fun pastingMixedAndSingleItemClipsAttachesFilesAndInsertsRemainingText() {
        val pdfUri =
            registerExternalFile(
                "com.external.ui.mixed",
                "spec.pdf",
                "application/pdf",
                "PDF bytes".toByteArray(),
            )
        val captionUri = registerExternalFile("com.external.ui.singlemixed", "caption.png")
        val input = openFocusedInput()
        val mixed =
            ClipData(
                    ClipDescription("mixed", arrayOf("text/plain", "application/pdf")),
                    ClipData.Item("Please review"),
                )
                .apply { addItem(ClipData.Item(pdfUri)) }

        pasteClip(input, mixed)

        val pdfAttachment = awaitUploadedAttachment("spec.pdf")
        input.assertTextContains("Please review")
        assertEquals("Please review", draftText())
        assertEquals("spec.pdf", pdfAttachment.filename)
        assertEquals("application/pdf", pdfAttachment.contentType)

        val singleItemMixed =
            ClipData(
                ClipDescription("single-mixed", arrayOf("text/plain", "image/png")),
                ClipData.Item(" — Photo caption", null, captionUri),
            )
        pasteClip(input, singleItemMixed)

        val imageAttachment = awaitUploadedAttachment("caption.png")
        assertEquals("image/png", imageAttachment.contentType)
        input.assertTextContains("Please review — Photo caption")
        assertEquals("Please review — Photo caption", draftText())
    }

    @Test
    fun imeCommitContentAttachesExternalImageAndRejectsUnsafeUri() {
        val validUri = registerExternalFile("com.external.ui.ime", "sticker.png")
        val unsafeUri =
            Uri.parse(
                "content://${compose.activity.application.packageName}.chat-attachments/secret.png",
            )

        openFocusedInput()
        val connection = compose.runOnIdle { focusedInputConnection(compose.activity) }

        assertTrue(
            compose.runOnIdle {
                connection.commitImage(
                    validUri,
                    "sticker",
                    InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
                )
            },
        )
        assertFalse(compose.runOnIdle { connection.commitImage(unsafeUri, "unsafe") })

        awaitUploadedAttachment("sticker.png")
        assertEquals(1, checkNotNull(editor).uiState.value.attachments(ComposerTarget()).size)
    }

    @Test
    fun dragAndDropAttachesExternalPdfWithoutLeakingRawUriText() {
        val pdfUri =
            registerExternalFile(
                "com.external.ui.drop",
                "dropped.pdf",
                "application/pdf",
                "Dropped PDF".toByteArray(),
            )
        val input = openFocusedInput("Notes: ")
        val node = input.fetchSemanticsNode()

        compose.runOnIdle {
            assertTrue(
                dispatchDropOnNode(
                    compose.activity,
                    node,
                    "application/pdf",
                    ClipData.Item(pdfUri.toString(), null, pdfUri),
                ),
            )
        }

        awaitUploadedAttachment("dropped.pdf")
        input.assertTextContains("Notes: ")
        assertEquals("Notes: ", draftText())
    }

    @Test
    fun pastingRawUriClipWithoutProviderTypeSniffsPngInsteadOfUriListMime() {
        val uri =
            registerTestContentProvider(
                context = compose.activity.application,
                authority = "com.external.ui.rawuri",
                path = "photo",
                displayName = null,
                mimeType = null,
                bytes = testPngBytes(),
                contentResolver = compose.activity.contentResolver,
            )
        val input = openFocusedInput()

        pasteClip(input, ClipData.newRawUri("photo", uri))

        val attachment = awaitUploadedAttachment("photo.png")
        assertEquals("photo.png", attachment.filename)
        assertEquals("image/png", attachment.contentType)
    }

    @Test
    fun hardwareCtrlVPastesMediaOnlyClipAndAttachesImage() {
        val uri = registerExternalFile("com.external.ui.ctrlv", "shortcut.png")
        openFocusedInput("Draft")

        compose.activity.clipboardManager().setPrimaryClip(imageClip(uri))
        compose.runOnIdle {
            val composeView = findAndroidComposeView(compose.activity.window.decorView)
            // Robolectric's ShadowKeyCharacterMap ignores META_CTRL_ON and returns 'v', which
            // Compose treats as a typed character; real Android KeyCharacterMap returns 0.
            val meta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
            fun ctrlV(action: Int): KeyEvent =
                object :
                    KeyEvent(
                        0L,
                        0L,
                        action,
                        KeyEvent.KEYCODE_V,
                        0,
                        meta,
                        KeyCharacterMap.VIRTUAL_KEYBOARD,
                        0,
                        0,
                        InputDevice.SOURCE_KEYBOARD,
                    ) {
                    override fun getUnicodeChar(): Int = 0

                    override fun getUnicodeChar(metaState: Int): Int = 0
                }
            assertTrue(composeView.dispatchKeyEvent(ctrlV(KeyEvent.ACTION_DOWN)))
            composeView.dispatchKeyEvent(ctrlV(KeyEvent.ACTION_UP))
        }

        val attachment = awaitUploadedAttachment("shortcut.png")
        assertEquals("shortcut.png", attachment.filename)
        assertEquals("image/png", attachment.contentType)
        assertEquals("Draft", draftText())
    }

    private fun openFocusedInput(draft: String? = null): SemanticsNodeInteraction {
        (compose.activity.application as ComposerRootApplication).contextGate.countDown()
        compose.onNode(hasText("New Message") and hasClickAction()).performClick()
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        return compose.onNodeWithTag("message_input").assertIsDisplayed().apply {
            performClick()
            if (draft != null) performTextInput(draft)
        }
    }

    private fun pasteClip(input: SemanticsNodeInteraction, clip: ClipData) {
        compose.activity.clipboardManager().setPrimaryClip(clip)
        input.performSemanticsAction(SemanticsActions.PasteText)
    }

    private fun awaitUploadedAttachment(filename: String) = run {
        waitExists(hasContentDescription(filename))
        awaitConversation {
            editor
                ?.uiState
                ?.value
                ?.attachments(ComposerTarget())
                ?.firstOrNull { it.filename == filename }
                ?.reference != null
        }
        checkNotNull(editor).uiState.value.attachments(ComposerTarget()).single {
            it.filename == filename
        }
    }

    private fun draftText(): String =
        checkNotNull(editor).uiState.value.entry(ComposerTarget()).text

    private fun registerExternalFile(
        authority: String,
        filename: String,
        mimeType: String = "image/png",
        bytes: ByteArray = testPngBytes(),
    ): Uri =
        registerTestContentProvider(
            context = compose.activity.application,
            authority = authority,
            path = filename,
            displayName = filename,
            mimeType = mimeType,
            bytes = bytes,
            contentResolver = compose.activity.contentResolver,
        )
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = TestOkouApplication::class,
)
internal class ChatComposerReceiveContentLockTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun lockedComposerLeavesDroppedRichContentUntouchedAndAddsNoAttachment() {
        val target = ComposerTarget()
        val uri =
            registerFile("com.external.ui.locked", "locked.pdf", "application/pdf", "pdfbytes")

        withComposer { model ->
            compose.setOkouContent {
                ChatComposerField(model = model, target = target, editAvailable = false)
            }
            val node = tag("message_input").assertIsNotEnabled().fetchSemanticsNode()

            compose.runOnIdle {
                assertFalse(
                    dispatchDropOnNode(
                        compose.activity,
                        node,
                        "application/pdf",
                        ClipData.Item(uri),
                    ),
                )
            }
            compose.runOnIdle {
                assertTrue(model.uiState.value.attachments(target).isEmpty())
                assertEquals("", model.uiState.value.entry(target).text)
            }
        }
    }

    @Test
    fun unlockingComposerReenablesReceiveContent() {
        val target = ComposerTarget()
        val uri = registerFile("com.external.ui.unlock", "unlocked.png", "image/png", "pngbytes")
        var editable by mutableStateOf(false)

        withComposer { model ->
            compose.setOkouContent {
                ChatComposerField(model = model, target = target, editAvailable = editable)
            }
            waitMainIdle(5_000) { model.uiState.value.journal != null }
            tag("message_input").assertIsNotEnabled()
            compose.runOnIdle { editable = true }
            tag("message_input").assertIsDisplayed().performClick()
            val editorInfo = EditorInfo()
            val connection = compose.runOnIdle {
                focusedInputConnection(compose.activity, editorInfo)
            }
            assertTrue(EditorInfoCompat.getContentMimeTypes(editorInfo).isNotEmpty())
            assertTrue(compose.runOnIdle { connection.commitImage(uri) })
            waitMainIdle(5_000) {
                model.uiState.value.attachments(target).singleOrNull()?.reference != null
            }
            assertEquals("unlocked.png", model.uiState.value.attachments(target).single().filename)
        }
    }

    @Test
    fun takePhotoPendingEntrySkipsCameraUnavailableWhenLockedOrPickerMissing() {
        val target = ComposerTarget()
        val snackbar = SnackbarHostState()
        val handled = mutableListOf<String>()
        var editable by mutableStateOf(false)
        var picker by mutableStateOf<ChatAttachmentPicker?>(null)
        var pending by
            mutableStateOf<PendingComposerEntry?>(
                PendingComposerEntry("entry-locked", PendingComposerEntryKind.TakePhoto),
            )

        fun awaitIdle(condition: () -> Boolean) =
            waitIdle(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                condition()
            }

        withComposer { model ->
            compose.setOkouContent {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    ChatComposerField(
                        model = model,
                        target = target,
                        editAvailable = editable,
                        attachmentPicker = picker,
                        conversationSnackbar = snackbar,
                        pendingEntry = pending,
                        onPendingEntryHandled = { id ->
                            handled += id
                            if (pending?.id == id) pending = null
                        },
                    )
                    WorkspaceFeedbackHost(snackbar, Modifier, manageTimeout = false)
                }
            }

            // Locked composer (!editingEnabled) consumes the entry without showing
            // cameraUnavailable.
            awaitIdle { "entry-locked" in handled }
            compose.waitForIdle()
            assertNull(snackbar.currentSnackbarData)

            // Editable composer with no attachmentPicker matches PickPhotos/PickFiles fallback.
            compose.runOnIdle {
                editable = true
                pending =
                    PendingComposerEntry("entry-no-picker", PendingComposerEntryKind.TakePhoto)
            }
            awaitIdle { "entry-no-picker" in handled }
            compose.waitForIdle()
            assertNull(snackbar.currentSnackbarData)
            tag("message_input").assertIsFocused()

            // Editable composer whose picker reports no camera hardware shows cameraUnavailable.
            compose.runOnIdle {
                picker =
                    ChatAttachmentPicker(
                        active = false,
                        canTakePhoto = false,
                        pick = { _, _, _, _ -> },
                        takePhoto = { _, _, _ -> },
                    )
                pending =
                    PendingComposerEntry("entry-no-camera", PendingComposerEntryKind.TakePhoto)
            }
            awaitIdle { "entry-no-camera" in handled }
            val unavailable =
                compose.activity.getString(R.string.chat_attachment_camera_unavailable)
            awaitIdle { snackbar.currentSnackbarData?.visuals?.message == unavailable }
            text(unavailable).assertIsDisplayed()
        }
    }

    @Test
    fun composerWithoutAttachmentCapabilityLeavesIncomingUriUntouched() {
        val target = ComposerTarget()
        val uri = Uri.parse("content://com.external.ui.noattach/file.png")
        shadowOf(compose.activity.contentResolver)
            .registerInputStream(uri, "pngbytes".byteInputStream())

        withComposer(withAttachments = false) { model ->
            compose.setOkouContent { ChatComposerField(model = model, target = target) }
            val input = tag("message_input").assertIsDisplayed()
            input.performClick()
            val editorInfo = EditorInfo()
            val connection = compose.runOnIdle {
                focusedInputConnection(compose.activity, editorInfo)
            }
            assertTrue(EditorInfoCompat.getContentMimeTypes(editorInfo).isEmpty())
            assertFalse(compose.runOnIdle { connection.commitImage(uri) })
            val node = input.fetchSemanticsNode()
            compose.runOnIdle {
                assertFalse(
                    dispatchDropOnNode(
                        compose.activity,
                        node,
                        "application/pdf",
                        ClipData.Item(uri),
                    ),
                )
            }
            compose.runOnIdle {
                assertTrue(model.uiState.value.attachments(target).isEmpty())
            }
        }
    }

    @Test
    fun switchingTargetsInsideSharedEditorKeyAdoptsNewDraftCleanly() {
        val firstTarget = ComposerTarget()
        val secondTarget = ComposerTarget(threadId = "thread-2")
        var activeTarget by mutableStateOf(firstTarget)
        var mounted by mutableStateOf(true)

        withComposer { model ->
            compose.setOkouContent {
                if (mounted) {
                    ChatComposerField(model = model, target = activeTarget, editorKey = Unit)
                }
            }
            compose.waitUntil(5_000) { model.uiState.value.journal != null }

            val input = tag("message_input").assertIsDisplayed()
            input.performClick()
            val firstConnection = compose.runOnIdle { focusedInputConnection(compose.activity) }
            compose.runOnIdle {
                assertTrue(firstConnection.commitText("Draft A", 1))
                activeTarget = secondTarget
            }
            compose.waitUntil(5_000) {
                input.fetchSemanticsNode().config[SemanticsProperties.EditableText].text.isEmpty()
            }
            compose.runOnIdle {
                assertEquals("Draft A", model.uiState.value.entry(firstTarget).text)
                assertEquals("", model.uiState.value.entry(secondTarget).text)
            }

            input.performClick()
            val secondConnection = compose.runOnIdle { focusedInputConnection(compose.activity) }
            compose.runOnIdle {
                assertTrue(secondConnection.commitText("Draft B", 1))
                mounted = false
            }
            compose.runOnIdle {
                assertEquals("Draft B", model.uiState.value.entry(secondTarget).text)
            }
        }
    }

    private fun withComposer(withAttachments: Boolean = true, test: (ChatComposerModel) -> Unit) {
        val store = ComposerJournalStore(compose.activity, temporary.newFolder())
        val owners = ViewModelStore()
        try {
            val model = compose.runOnUiThread {
                createComposerModel(owners, store, withAttachments)
            }
            test(model)
        } finally {
            try {
                compose.runOnUiThread { owners.clear() }
            } finally {
                runBlocking { store.close() }
            }
        }
    }

    private fun registerFile(
        authority: String,
        filename: String,
        mimeType: String,
        content: String,
    ): Uri =
        registerTestContentProvider(
            context = compose.activity,
            authority = authority,
            path = filename,
            displayName = filename,
            mimeType = mimeType,
            bytes = content.toByteArray(),
        )
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ComposerTextControllerTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun externalDraftReplacementBeforeSynchronizeDoesNotClobberRemoteMentions() {
        val target = ComposerTarget()
        val localMention =
            ComposerInlineMention(0, 6, ComposerMentionTarget.Chat("chat-local", "Local"))
        val remoteMention =
            ComposerInlineMention(0, 9, ComposerMentionTarget.Project("proj-1", "Research"))

        withOpenedComposer(target) { model ->
            model.edit(target, ComposerInlineContent("@Local hi", listOf(localMention)))
            val editor = JournalEditor(TextFieldState())
            editor.hydrate("@Local hi", null, TextRange(9))
            val controller = ComposerTextController(editor, model, target)
            val transform = controller.inputTransformationFor(branchShortWindow = false)

            editor.state.edit {
                append("!")
                with(transform) { transformInput() }
            }
            assertEquals(listOf(localMention), controller.liveMentions(listOf(localMention)))

            // Simulate external draft replacement arriving before synchronize() runs.
            model.edit(target, ComposerInlineContent("@Research remote", listOf(remoteMention)))
            editor.adoptExternal("@Research remote", TextRange(16))

            assertEquals(listOf(remoteMention), controller.liveMentions(listOf(remoteMention)))
            controller.synchronize()
            assertEquals("@Research remote", model.uiState.value.entry(target).text)
            assertEquals(listOf(remoteMention), model.uiState.value.mentions(target))

            // A subsequent user edit must base mentions on the externally adopted draft.
            editor.state.edit {
                append("!")
                with(transform) { transformInput() }
            }
            controller.synchronize()
            assertEquals("@Research remote!", model.uiState.value.entry(target).text)
            assertEquals(listOf(remoteMention), model.uiState.value.mentions(target))
        }
    }

    @Test
    fun editsToTheOldTextCannotOverwriteARefreshBeforeTheEditorAdoptsIt() {
        val target = ComposerTarget()
        val report = ComposerMentionTarget.Artifact(CHAT_EVENT, "Report")
        val remote = ComposerInlineContent("Report", listOf(ComposerInlineMention(0, 6, report)))
        withOpenedComposer(target) { model ->
            model.edit(target, "@re")
            val editor = JournalEditor(TextFieldState())
            editor.hydrate("@re", null, TextRange(3))
            val controller = ComposerTextController(editor, model, target)
            val transform = controller.inputTransformationFor(false)

            editor.state.edit {
                append("s")
                with(transform) { transformInput() }
            }
            model.edit(target, remote)
            controller.synchronize()
            assertEquals(remote, model.uiState.value.inlineContent(target))

            editor.state.edit {
                append("!")
                with(transform) { transformInput() }
            }
            controller.synchronize()
            assertEquals(remote, model.uiState.value.inlineContent(target))
            editor.adoptExternal(remote.text, TextRange(6))
            assertEquals(remote.text, editor.text)
        }
    }

    @Test
    fun pendingEditsKeepTheRefreshedSkillEvenWhenTheSameLabelOccursTwice() {
        val target = ComposerTarget()
        val label = "/plan"
        val text = label + label
        val skill =
            ComposerMentionTarget.WorkspaceSkill(CHAT_EVENT, "plan", "plan/SKILL.md", "personal")
        val refreshed = skill.copy(scope = "workspace")
        fun bound(second: ComposerMentionTarget) =
            ComposerInlineContent(
                text,
                listOf(ComposerInlineMention(0, 5, skill), ComposerInlineMention(5, 10, second)),
            )
        withOpenedComposer(target) { model ->
            model.edit(target, bound(skill))
            val editor = JournalEditor(TextFieldState())
            editor.hydrate(text, null, TextRange(5))
            val controller = ComposerTextController(editor, model, target)
            val transform = controller.inputTransformationFor(false)

            editor.state.edit {
                replace(4, 5, "")
                selection = TextRange(4)
                with(transform) { transformInput() }
            }
            editor.state.edit {
                append("!")
                with(transform) { transformInput() }
            }
            model.edit(target, bound(refreshed))
            editor.adoptExternal(text, TextRange(10))
            controller.synchronize()

            assertEquals(
                ComposerInlineContent("$label!", listOf(ComposerInlineMention(0, 5, refreshed))),
                model.uiState.value.inlineContent(target),
            )
        }
    }

    @Test
    fun liveMentionsStayCurrentAcrossSynchronizeAndProgrammaticEditBeforeRecomposition() {
        val target = ComposerTarget()
        val topic = ComposerMentionTarget.Chat("chat-topic", "Topic")
        val initialMention = ComposerInlineMention(0, 6, topic)
        val shiftedMention = ComposerInlineMention(1, 7, topic)

        withOpenedComposer(target) { model ->
            model.edit(target, ComposerInlineContent("@Topic", listOf(initialMention)))
            val editor = JournalEditor(TextFieldState())
            editor.hydrate("@Topic", null, TextRange(6))
            val controller = ComposerTextController(editor, model, target)
            val transform = controller.inputTransformationFor(branchShortWindow = false)

            // Typing before an existing mention shifts it both before and after synchronize()
            // even while collectAsStateWithLifecycle() still holds stale pre-edit mentions.
            editor.state.edit {
                replace(0, 0, "a")
                selection = TextRange(1)
                with(transform) { transformInput() }
            }
            assertEquals(listOf(shiftedMention), controller.liveMentions(listOf(initialMention)))

            controller.synchronize()
            assertEquals(listOf(shiftedMention), controller.liveMentions(listOf(initialMention)))

            // Breaking a mention and retyping identical text must not revive stale mentions.
            editor.state.edit {
                replace(4, 4, "x")
                selection = TextRange(5)
                with(transform) { transformInput() }
            }
            controller.synchronize()
            assertEquals(
                emptyList<ComposerInlineMention>(),
                controller.liveMentions(listOf(initialMention)),
            )

            editor.state.edit {
                replace(0, length, "@Topic")
                selection = TextRange(6)
                with(transform) { transformInput() }
            }
            controller.synchronize()
            assertEquals(
                emptyList<ComposerInlineMention>(),
                controller.liveMentions(listOf(initialMention)),
            )

            // Programmatic mention insertion updates liveMentions immediately before
            // recomposition.
            controller.applyEdit(
                ComposerInlineContent(editor.text)
                    .insertMention(MentionToken(TextRange(0, 6), "Topic"), topic),
            )
            assertEquals("@Topic ", editor.text)
            assertEquals(TextRange(7), editor.selection)
            assertEquals(listOf(initialMention), controller.liveMentions(emptyList()))
        }
    }

    @Test
    fun selectingAndRetypingTheSameLabelChangesOnlyItsBinding() {
        val target = ComposerTarget()
        val text = "@Topic "
        val topic = ComposerMentionTarget.Chat("chat-topic", "Topic")
        withOpenedComposer(target) { model ->
            model.edit(target, text)
            val editor = JournalEditor(TextFieldState())
            editor.hydrate(text, null, TextRange(6))
            val controller = ComposerTextController(editor, model, target)
            val token = MentionToken(TextRange(0, 6), "Topic")
            controller.applyEdit(ComposerInlineContent(text).insertMention(token, topic))
            assertEquals(text, editor.text)
            assertEquals(TextRange(7), editor.selection)
            val bound = model.uiState.value.inlineContent(target)
            assertEquals(listOf(ComposerInlineMention(0, 6, topic)), bound.mentions)

            editor.select(TextRange(6, 0))
            controller.applyEdit(checkNotNull(controller.snapshot()).replaceSelection("@Topic"))
            assertEquals(text, editor.text)
            assertEquals(TextRange(6), editor.selection)
            assertEquals(ComposerInlineContent(text), model.uiState.value.inlineContent(target))
        }
    }

    private fun withOpenedComposer(target: ComposerTarget, test: (ChatComposerModel) -> Unit) =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store =
                ComposerJournalStore(
                    ApplicationProvider.getApplicationContext(),
                    temporary.newFolder(),
                    dispatcher,
                )
            val owners = ViewModelStore()
            Dispatchers.setMain(dispatcher)
            try {
                val model = createComposerModel(owners, store, withAttachments = true)
                model.open(target)
                advanceUntilIdle()
                assertNotNull(model.uiState.value.journal)
                test(model)
            } finally {
                try {
                    owners.clear()
                    runCurrent()
                } finally {
                    try {
                        withContext(NonCancellable) { store.close() }
                    } finally {
                        Dispatchers.resetMain()
                    }
                }
            }
        }
}

private fun createComposerModel(
    owners: ViewModelStore,
    store: ComposerJournalStore,
    withAttachments: Boolean,
): ChatComposerModel =
    ViewModelProvider.create(
            owners,
            viewModelFactory {
                initializer {
                    ChatComposerModel(
                        stubComposerService(withAttachments),
                        store,
                        WorkspaceIdentity("https://api.example/", "u", "s", "o"),
                        { true },
                        {},
                        {},
                    )
                }
            },
        )[ChatComposerModel::class]

private fun stubComposerService(withAttachments: Boolean): ChatComposerService =
    object : ChatComposerService by TestChatComposerService() {
        override val attachmentService: ChatAttachmentService? =
            if (!withAttachments) null
            else
                object : ChatAttachmentService {
                    override suspend fun uploadChatAttachment(
                        file: File,
                        attachment: DraftChatAttachment,
                        progress: (Long) -> Unit,
                    ): ChatAttachmentReference =
                        ChatAttachmentReference(
                            "id-${attachment.key}",
                            attachment.filename,
                            attachment.contentType,
                            attachment.size,
                        )

                    override suspend fun saveAttachmentDraft(
                        target: ServerDraftTarget,
                        text: String,
                        attachments: List<ChatAttachmentReference>,
                    ) = Unit
                }

        override suspend fun newChatReady(): Boolean = true

        override suspend fun saveComposerDraft(target: ServerDraftTarget, text: String) = Unit
    }

private fun findAndroidComposeView(root: View): View {
    if (root.javaClass.simpleName == "AndroidComposeView") return root
    if (root is ViewGroup) {
        for (index in 0 until root.childCount) {
            val found = runCatching { findAndroidComposeView(root.getChildAt(index)) }.getOrNull()
            if (found != null) return found
        }
    }
    error("AndroidComposeView not found")
}

private fun buildDragEvent(
    action: Int,
    x: Float,
    y: Float,
    description: ClipDescription?,
    clipData: ClipData?,
): DragEvent {
    val method =
        DragEvent::class
            .java
            .declaredMethods
            .filter { it.name == "obtain" && it.parameterCount >= 7 }
            .maxBy { it.parameterCount }
    method.isAccessible = true
    var intIndex = 0
    var floatIndex = 0
    val args =
        method.parameterTypes.map { type ->
            when (type) {
                Int::class.javaPrimitiveType -> if (intIndex++ == 0) action else 0
                Float::class.javaPrimitiveType ->
                    when (floatIndex++) {
                        0 -> x
                        1 -> y
                        else -> 0f
                    }
                Boolean::class.javaPrimitiveType -> false
                ClipDescription::class.java -> description
                ClipData::class.java -> clipData
                else -> null
            }
        }
    return method.invoke(null, *args.toTypedArray()) as DragEvent
}

internal fun imageClip(uri: Uri): ClipData =
    ClipData(ClipDescription("image", arrayOf("image/png")), ClipData.Item(uri))

private fun focusedInputConnection(
    activity: ComponentActivity,
    editorInfo: EditorInfo = EditorInfo(),
): InputConnection =
    checkNotNull(
        checkNotNull(activity.window.decorView.findFocus()).onCreateInputConnection(editorInfo),
    )

private fun InputConnection.commitImage(
    uri: Uri,
    label: String = "img",
    flags: Int = 0,
): Boolean =
    commitContent(
        InputContentInfo(uri, ClipDescription(label, arrayOf("image/png")), null),
        flags,
        null,
    )

private fun dispatchDropOnNode(
    activity: ComponentActivity,
    node: SemanticsNode,
    mimeType: String,
    item: ClipData.Item,
): Boolean {
    val center =
        node.layoutInfo.coordinates.localToWindow(
            Offset(node.size.width / 2f, node.size.height / 2f),
        )
    val description = ClipDescription("drop", arrayOf(mimeType))
    return dispatchDrop(
        findAndroidComposeView(activity.window.decorView),
        center,
        description,
        ClipData(description, item),
    )
}

private fun dispatchDrop(
    composeView: View,
    center: Offset,
    description: ClipDescription,
    clip: ClipData,
): Boolean {
    fun send(action: Int, data: ClipData? = null) =
        composeView.dispatchDragEvent(buildDragEvent(action, center.x, center.y, description, data))
    send(DragEvent.ACTION_DRAG_STARTED)
    send(DragEvent.ACTION_DRAG_ENTERED)
    send(DragEvent.ACTION_DRAG_LOCATION)
    return send(DragEvent.ACTION_DROP, clip).also { send(DragEvent.ACTION_DRAG_ENDED) }
}

internal fun registerTestContentProvider(
    context: Context,
    authority: String,
    path: String,
    displayName: String?,
    mimeType: String?,
    bytes: ByteArray,
    contentResolver: ContentResolver = context.contentResolver,
): Uri {
    val uri = Uri.parse("content://$authority/$path")
    val provider =
        object : StubContentProvider() {
            override fun query(
                uri: Uri,
                projection: Array<out String>?,
                selection: String?,
                selectionArgs: Array<out String>?,
                sortOrder: String?,
            ): Cursor =
                MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
                    addRow(arrayOf<Any?>(displayName, bytes.size.toLong()))
                }

            override fun getType(uri: Uri): String? = mimeType
        }
    provider.attachInfo(context, ProviderInfo().apply { this.authority = authority })
    ShadowContentResolver.registerProviderInternal(authority, provider)
    shadowOf(contentResolver).registerInputStream(uri, bytes.inputStream())
    return uri
}
