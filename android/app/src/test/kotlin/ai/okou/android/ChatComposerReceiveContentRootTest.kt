package ai.okou.android

import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.CreateThreadRequest
import ai.okou.android.api.generated.CreatedThread
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.SendRequestVariant4
import ai.okou.android.auth.MembershipAccess
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.ChatAttachmentService
import ai.okou.android.chat.ChatComposerField
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.ComposerInlineMention
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerMentionTarget
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ComposerTextController
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.InputObservation
import ai.okou.android.chat.ServerDraftTarget
import ai.okou.android.chat.plainDraftDocument
import ai.okou.android.state.JournalEditor
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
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
import android.view.inputmethod.InputContentInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver

open class ComposerReceiveContentApplication : ComposerRootApplication() {
    val uploadedFilenames = CopyOnWriteArrayList<String>()

    override fun onCreate() {
        super.onCreate()
        val delegate = composerService
        val uploads =
            object : ChatAttachmentService {
                override suspend fun uploadChatAttachment(
                    file: File,
                    attachment: DraftChatAttachment,
                    progress: (Long) -> Unit,
                ): ChatAttachmentReference {
                    uploadedFilenames += attachment.filename
                    return ChatAttachmentReference(
                        attachment.key,
                        attachment.filename,
                        attachment.contentType,
                        file.length(),
                        "/artifacts/${attachment.key.replace("-", "")}",
                    )
                }

                override suspend fun saveAttachmentDraft(
                    target: ServerDraftTarget,
                    text: String,
                    attachments: List<ChatAttachmentReference>,
                ) {
                    fixture.drafts["/api/chat-drafts/composer"] =
                        plainDraftDocument(text, attachments)
                }
            }
        composerService =
            object : ChatComposerService by delegate {
                override val attachmentService: ChatAttachmentService = uploads
            }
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
        val app = compose.activity.application as ComposerRootApplication
        app.contextGate.countDown()
        val pngBytes = encodePng()
        val uri = registerExternalFile("com.external.ui.paste", "pasted.png", "image/png", pngBytes)

        openNewChat()
        val input = compose.onNodeWithTag("message_input").assertIsDisplayed()
        input.performClick()
        input.performTextInput("Keep this draft")
        input.performTextInputSelection(TextRange(5, 9))

        clipboard()
            .setPrimaryClip(
                ClipData(ClipDescription("image", arrayOf("image/png")), ClipData.Item(uri)),
            )
        input.performSemanticsAction(SemanticsActions.PasteText)

        compose.waitUntilExactlyOneExists(hasContentDescription("pasted.png"), 10_000)
        awaitConversation {
            editor?.uiState?.value?.attachments(ComposerTarget())?.singleOrNull()?.reference != null
        }
        val attachment = checkNotNull(editor).uiState.value.attachments(ComposerTarget()).single()
        assertEquals("pasted.png", attachment.filename)
        assertEquals("image/png", attachment.contentType)
        assertNotNull(attachment.reference)
        input.assertTextContains("Keep this draft")
        assertEquals(
            "Keep this draft",
            checkNotNull(editor).uiState.value.entry(ComposerTarget()).text,
        )
        assertEquals(
            TextRange(5, 9),
            input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
    }

    @Test
    fun pastingMixedTextAndPdfAttachesFileAndInsertsRemainingText() {
        val app = compose.activity.application as ComposerRootApplication
        app.contextGate.countDown()
        val pdfUri =
            registerExternalFile(
                "com.external.ui.mixed",
                "spec.pdf",
                "application/pdf",
                "PDF bytes".toByteArray(),
            )

        openNewChat()
        val input = compose.onNodeWithTag("message_input").assertIsDisplayed()
        input.performClick()

        val mixed =
            ClipData(
                    ClipDescription("mixed", arrayOf("text/plain", "application/pdf")),
                    ClipData.Item("Please review"),
                )
                .apply { addItem(ClipData.Item(pdfUri)) }
        clipboard().setPrimaryClip(mixed)
        input.performSemanticsAction(SemanticsActions.PasteText)

        compose.waitUntilExactlyOneExists(hasContentDescription("spec.pdf"), 10_000)
        awaitConversation {
            editor?.uiState?.value?.attachments(ComposerTarget())?.singleOrNull()?.reference != null
        }
        input.assertTextContains("Please review")
        assertEquals(
            "Please review",
            checkNotNull(editor).uiState.value.entry(ComposerTarget()).text,
        )
        val attachment = checkNotNull(editor).uiState.value.attachments(ComposerTarget()).single()
        assertEquals("spec.pdf", attachment.filename)
        assertEquals("application/pdf", attachment.contentType)
    }

    @Test
    fun pastingSingleItemWithDistinctTextAndUriAttachesFileAndInsertsText() {
        val app = compose.activity.application as ComposerRootApplication
        app.contextGate.countDown()
        val uri =
            registerExternalFile(
                "com.external.ui.singlemixed",
                "caption.png",
                "image/png",
                encodePng(),
            )

        openNewChat()
        val input = compose.onNodeWithTag("message_input").assertIsDisplayed()
        input.performClick()

        val clip =
            ClipData(
                ClipDescription("mixed", arrayOf("text/plain", "image/png")),
                ClipData.Item("Photo caption", null, uri),
            )
        clipboard().setPrimaryClip(clip)
        input.performSemanticsAction(SemanticsActions.PasteText)

        compose.waitUntilExactlyOneExists(hasContentDescription("caption.png"), 10_000)
        awaitConversation {
            editor?.uiState?.value?.attachments(ComposerTarget())?.singleOrNull()?.reference != null
        }
        input.assertTextContains("Photo caption")
        assertEquals(
            "Photo caption",
            checkNotNull(editor).uiState.value.entry(ComposerTarget()).text,
        )
    }

    @Test
    fun imeCommitContentAttachesExternalImageAndRejectsUnsafeUri() {
        val app = compose.activity.application as ComposerRootApplication
        app.contextGate.countDown()
        val validUri =
            registerExternalFile("com.external.ui.ime", "sticker.png", "image/png", encodePng())
        val unsafeUri = Uri.parse("content://${app.packageName}.chat-attachments/secret.png")

        openNewChat()
        val input = compose.onNodeWithTag("message_input").assertIsDisplayed()
        input.performClick()

        val focused = compose.runOnIdle {
            checkNotNull(compose.activity.window.decorView.findFocus())
        }
        val connection = compose.runOnIdle {
            checkNotNull(focused.onCreateInputConnection(EditorInfo()))
        }

        val accepted = compose.runOnIdle {
            connection.commitContent(
                InputContentInfo(
                    validUri,
                    ClipDescription("sticker", arrayOf("image/png")),
                    null,
                ),
                InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
                null,
            )
        }
        assertTrue(accepted)

        val rejected = compose.runOnIdle {
            connection.commitContent(
                InputContentInfo(
                    unsafeUri,
                    ClipDescription("unsafe", arrayOf("image/png")),
                    null,
                ),
                0,
                null,
            )
        }
        assertFalse(rejected)

        compose.waitUntilExactlyOneExists(hasContentDescription("sticker.png"), 10_000)
        awaitConversation {
            editor?.uiState?.value?.attachments(ComposerTarget())?.singleOrNull()?.reference != null
        }
        assertEquals(1, checkNotNull(editor).uiState.value.attachments(ComposerTarget()).size)
    }

    @Test
    fun dragAndDropAttachesExternalPdfWithoutLeakingRawUriText() {
        val app = compose.activity.application as ComposerRootApplication
        app.contextGate.countDown()
        val pdfUri =
            registerExternalFile(
                "com.external.ui.drop",
                "dropped.pdf",
                "application/pdf",
                "Dropped PDF".toByteArray(),
            )

        openNewChat()
        val input = compose.onNodeWithTag("message_input").assertIsDisplayed()
        input.performClick()
        input.performTextInput("Notes: ")

        val node = input.fetchSemanticsNode()
        val center = compose.runOnIdle {
            node.layoutInfo.coordinates.localToWindow(
                Offset(node.size.width / 2f, node.size.height / 2f),
            )
        }
        val composeView = compose.runOnIdle {
            findAndroidComposeView(compose.activity.window.decorView)
        }
        val description = ClipDescription("drop", arrayOf("application/pdf"))
        val clip = ClipData(description, ClipData.Item(pdfUri.toString(), null, pdfUri))

        compose.runOnIdle {
            composeView.dispatchDragEvent(
                obtainDragEvent(
                    DragEvent.ACTION_DRAG_STARTED,
                    center.x,
                    center.y,
                    description,
                    null,
                ),
            )
            composeView.dispatchDragEvent(
                obtainDragEvent(
                    DragEvent.ACTION_DRAG_ENTERED,
                    center.x,
                    center.y,
                    description,
                    null,
                ),
            )
            composeView.dispatchDragEvent(
                obtainDragEvent(
                    DragEvent.ACTION_DRAG_LOCATION,
                    center.x,
                    center.y,
                    description,
                    null,
                ),
            )
            assertTrue(
                composeView.dispatchDragEvent(
                    obtainDragEvent(DragEvent.ACTION_DROP, center.x, center.y, description, clip),
                ),
            )
            composeView.dispatchDragEvent(
                obtainDragEvent(DragEvent.ACTION_DRAG_ENDED, center.x, center.y, description, null),
            )
        }

        compose.waitUntilExactlyOneExists(hasContentDescription("dropped.pdf"), 10_000)
        awaitConversation {
            editor?.uiState?.value?.attachments(ComposerTarget())?.singleOrNull()?.reference != null
        }
        input.assertTextContains("Notes: ")
        assertEquals("Notes: ", checkNotNull(editor).uiState.value.entry(ComposerTarget()).text)
    }

    @Test
    fun pastingRawUriClipWithoutProviderTypeSniffsPngInsteadOfUriListMime() {
        val app = compose.activity.application as ComposerRootApplication
        app.contextGate.countDown()
        val authority = "com.external.ui.rawuri"
        val uri = Uri.parse("content://$authority/photo")
        val pngBytes = encodePng()
        val provider =
            object : ContentProvider() {
                override fun onCreate() = true

                override fun query(
                    uri: Uri,
                    projection: Array<out String>?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                    sortOrder: String?,
                ): Cursor =
                    MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
                        .apply { addRow(arrayOf<Any?>(null, pngBytes.size.toLong())) }

                override fun getType(uri: Uri): String? = null

                override fun insert(uri: Uri, values: ContentValues?) = null

                override fun delete(
                    uri: Uri,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                ) = 0

                override fun update(
                    uri: Uri,
                    values: ContentValues?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                ) = 0
            }
        provider.attachInfo(
            compose.activity.application,
            ProviderInfo().apply { this.authority = authority },
        )
        ShadowContentResolver.registerProviderInternal(authority, provider)
        shadowOf(compose.activity.contentResolver).registerInputStream(uri, pngBytes.inputStream())

        openNewChat()
        val input = compose.onNodeWithTag("message_input").assertIsDisplayed()
        input.performClick()

        clipboard().setPrimaryClip(ClipData.newRawUri("photo", uri))
        input.performSemanticsAction(SemanticsActions.PasteText)

        compose.waitUntilExactlyOneExists(hasContentDescription("photo.png"), 10_000)
        awaitConversation {
            editor?.uiState?.value?.attachments(ComposerTarget())?.singleOrNull()?.reference != null
        }
        val attachment = checkNotNull(editor).uiState.value.attachments(ComposerTarget()).single()
        assertEquals("photo.png", attachment.filename)
        assertEquals("image/png", attachment.contentType)
    }

    @Test
    fun hardwareCtrlVPastesMediaOnlyClipAndAttachesImage() {
        val app = compose.activity.application as ComposerRootApplication
        app.contextGate.countDown()
        val uri =
            registerExternalFile("com.external.ui.ctrlv", "shortcut.png", "image/png", encodePng())

        openNewChat()
        val input = compose.onNodeWithTag("message_input").assertIsDisplayed()
        input.performClick()
        input.performTextInput("Draft")

        clipboard()
            .setPrimaryClip(
                ClipData(ClipDescription("image", arrayOf("image/png")), ClipData.Item(uri)),
            )
        val composeView = compose.runOnIdle {
            findAndroidComposeView(compose.activity.window.decorView)
        }
        compose.runOnIdle {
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

        compose.waitUntilExactlyOneExists(hasContentDescription("shortcut.png"), 10_000)
        awaitConversation {
            editor?.uiState?.value?.attachments(ComposerTarget())?.singleOrNull()?.reference != null
        }
        val attachment = checkNotNull(editor).uiState.value.attachments(ComposerTarget()).single()
        assertEquals("shortcut.png", attachment.filename)
        assertEquals("image/png", attachment.contentType)
        assertEquals("Draft", checkNotNull(editor).uiState.value.entry(ComposerTarget()).text)
    }

    private fun openNewChat() {
        compose.onNode(hasText("New chat") and hasClickAction()).performClick()
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
    }

    private fun clipboard(): ClipboardManager =
        checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))

    private fun encodePng(): ByteArray {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use { out ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun registerExternalFile(
        authority: String,
        filename: String,
        mimeType: String,
        bytes: ByteArray,
    ): Uri {
        val uri = Uri.parse("content://$authority/$filename")
        val provider =
            object : ContentProvider() {
                override fun onCreate() = true

                override fun query(
                    uri: Uri,
                    projection: Array<out String>?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                    sortOrder: String?,
                ): Cursor =
                    MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
                        .apply { addRow(arrayOf<Any>(filename, bytes.size.toLong())) }

                override fun getType(uri: Uri): String = mimeType

                override fun insert(uri: Uri, values: ContentValues?) = null

                override fun delete(
                    uri: Uri,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                ) = 0

                override fun update(
                    uri: Uri,
                    values: ContentValues?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                ) = 0
            }
        provider.attachInfo(
            compose.activity.application,
            ProviderInfo().apply { this.authority = authority },
        )
        ShadowContentResolver.registerProviderInternal(authority, provider)
        shadowOf(compose.activity.contentResolver).registerInputStream(uri, bytes.inputStream())
        return uri
    }

    private fun obtainDragEvent(
        action: Int,
        x: Float,
        y: Float,
        description: ClipDescription?,
        clipData: ClipData?,
    ): DragEvent = buildDragEvent(action, x, y, description, clipData)
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ComposerReceiveContentApplication::class,
)
internal class ChatComposerReceiveContentPreparingTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val app: ComposerReceiveContentApplication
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

    @Test
    fun pastingDuringWorkspacePreparingStagesLocallyAndAutoUploadsWhenReady() {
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

        val bytes = encodeTestPng()
        val authority = "com.external.ui.preparing"
        val uri = Uri.parse("content://$authority/early.png")
        val provider =
            object : ContentProvider() {
                override fun onCreate() = true

                override fun query(
                    uri: Uri,
                    projection: Array<out String>?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                    sortOrder: String?,
                ): Cursor =
                    MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
                        .apply { addRow(arrayOf<Any>("early.png", bytes.size.toLong())) }

                override fun getType(uri: Uri): String = "image/png"

                override fun insert(uri: Uri, values: ContentValues?) = null

                override fun delete(
                    uri: Uri,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                ) = 0

                override fun update(
                    uri: Uri,
                    values: ContentValues?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                ) = 0
            }
        provider.attachInfo(app, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        shadowOf(app.contentResolver).registerInputStream(uri, bytes.inputStream())

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodes(hasText("New chat")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("New chat").performClick()
            val input = compose.onNodeWithTag("message_input").assertIsDisplayed()
            input.performClick()

            val clipboard = checkNotNull(app.getSystemService(ClipboardManager::class.java))
            clipboard.setPrimaryClip(
                ClipData(ClipDescription("image", arrayOf("image/png")), ClipData.Item(uri)),
            )
            input.performSemanticsAction(SemanticsActions.PasteText)

            compose.waitUntilExactlyOneExists(hasContentDescription("early.png"), 10_000)
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                var staged = false
                scenario.onActivity { activity ->
                    val state = ViewModelProvider(activity)[SessionModel::class.java].uiState.value
                    val composer =
                        (state.opening as? OpeningWorkspace.Cached)?.draftComposer
                            ?: (state.opening as? OpeningWorkspace.CheckingAccess)?.draftComposer
                    val item =
                        composer?.uiState?.value?.attachments(ComposerTarget())?.singleOrNull()
                    staged = item?.staged == true && item.reference == null
                }
                staged
            }
            assertTrue(app.uploadedFilenames.isEmpty())

            refreshGate.complete(Unit)
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                app.uploadedFilenames.contains("early.png")
            }
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                var uploaded = false
                scenario.onActivity { activity ->
                    val state = ViewModelProvider(activity)[SessionModel::class.java].uiState.value
                    val item =
                        state.ready
                            ?.composer
                            ?.uiState
                            ?.value
                            ?.attachments(ComposerTarget())
                            ?.singleOrNull()
                    uploaded = item?.reference != null && item.failure == null
                }
                uploaded
            }
            assertEquals(listOf("early.png"), app.uploadedFilenames.toList())
        } finally {
            refreshGate.complete(Unit)
            scenario.close()
        }
    }

    private fun encodeTestPng(): ByteArray {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use { out ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = TestOkouApplication::class,
)
internal class ChatComposerReceiveContentLockTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun lockedComposerLeavesDroppedRichContentUntouchedAndAddsNoAttachment() {
        val store = ComposerJournalStore(compose.activity, temporary.newFolder("journal-lock"))
        val service = stubService(withAttachments = true)
        val model =
            ChatComposerModel(
                service,
                store,
                WorkspaceIdentity("https://api.example/", "u", "s", "o"),
                { true },
                {},
                {},
            )
        val target = ComposerTarget()
        val uri = Uri.parse("content://com.external.ui.locked/locked.pdf")
        val provider =
            object : ContentProvider() {
                override fun onCreate() = true

                override fun query(
                    uri: Uri,
                    projection: Array<out String>?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                    sortOrder: String?,
                ): Cursor =
                    MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
                        .apply { addRow(arrayOf<Any>("locked.pdf", 8L)) }

                override fun getType(uri: Uri): String = "application/pdf"

                override fun insert(uri: Uri, values: ContentValues?) = null

                override fun delete(
                    uri: Uri,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                ) = 0

                override fun update(
                    uri: Uri,
                    values: ContentValues?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                ) = 0
            }
        provider.attachInfo(
            compose.activity,
            ProviderInfo().apply { authority = "com.external.ui.locked" },
        )
        ShadowContentResolver.registerProviderInternal("com.external.ui.locked", provider)
        shadowOf(compose.activity.contentResolver)
            .registerInputStream(uri, "pdfbytes".byteInputStream())

        try {
            compose.setContent {
                OkouTheme(false) {
                    ChatComposerField(model = model, target = target, editAvailable = false)
                }
            }
            val input = compose.onNodeWithTag("message_input").assertIsNotEnabled()
            val node = input.fetchSemanticsNode()
            val center = compose.runOnIdle {
                node.layoutInfo.coordinates.localToWindow(
                    Offset(node.size.width / 2f, node.size.height / 2f),
                )
            }
            val composeView = compose.runOnIdle {
                findAndroidComposeView(compose.activity.window.decorView)
            }
            val description = ClipDescription("drop", arrayOf("application/pdf"))
            val clip = ClipData(description, ClipData.Item(uri))

            compose.runOnIdle {
                composeView.dispatchDragEvent(
                    buildDragEvent(
                        DragEvent.ACTION_DRAG_STARTED,
                        center.x,
                        center.y,
                        description,
                        null,
                    ),
                )
                composeView.dispatchDragEvent(
                    buildDragEvent(
                        DragEvent.ACTION_DRAG_ENTERED,
                        center.x,
                        center.y,
                        description,
                        null,
                    ),
                )
                composeView.dispatchDragEvent(
                    buildDragEvent(
                        DragEvent.ACTION_DRAG_LOCATION,
                        center.x,
                        center.y,
                        description,
                        null,
                    ),
                )
                val handled =
                    composeView.dispatchDragEvent(
                        buildDragEvent(
                            DragEvent.ACTION_DROP,
                            center.x,
                            center.y,
                            description,
                            clip,
                        ),
                    )
                assertFalse(handled)
                composeView.dispatchDragEvent(
                    buildDragEvent(
                        DragEvent.ACTION_DRAG_ENDED,
                        center.x,
                        center.y,
                        description,
                        null,
                    ),
                )
            }
            compose.runOnIdle {
                assertTrue(model.uiState.value.attachments(target).isEmpty())
                assertEquals("", model.uiState.value.entry(target).text)
            }
        } finally {
            runBlocking { store.close() }
        }
    }

    @Test
    fun unlockingComposerReenablesReceiveContent() {
        val store = ComposerJournalStore(compose.activity, temporary.newFolder("journal-unlock"))
        val service = stubService(withAttachments = true)
        val model =
            ChatComposerModel(
                service,
                store,
                WorkspaceIdentity("https://api.example/", "u", "s", "o"),
                { true },
                {},
                {},
            )
        val target = ComposerTarget()
        val authority = "com.external.ui.unlock"
        val uri = Uri.parse("content://$authority/unlocked.png")
        val provider =
            object : ContentProvider() {
                override fun onCreate() = true

                override fun query(
                    uri: Uri,
                    projection: Array<out String>?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                    sortOrder: String?,
                ): Cursor =
                    MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
                        .apply { addRow(arrayOf<Any>("unlocked.png", 8L)) }

                override fun getType(uri: Uri): String = "image/png"

                override fun insert(uri: Uri, values: ContentValues?) = null

                override fun delete(
                    uri: Uri,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                ) = 0

                override fun update(
                    uri: Uri,
                    values: ContentValues?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                ) = 0
            }
        provider.attachInfo(compose.activity, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
        shadowOf(compose.activity.contentResolver)
            .registerInputStream(uri, "pngbytes".byteInputStream())
        var editable by mutableStateOf(false)

        try {
            compose.setContent {
                OkouTheme(false) {
                    ChatComposerField(model = model, target = target, editAvailable = editable)
                }
            }
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.uiState.value.journal != null
            }
            compose.onNodeWithTag("message_input").assertIsNotEnabled()
            compose.runOnIdle { editable = true }
            val input = compose.onNodeWithTag("message_input").assertIsDisplayed()
            input.performClick()
            val editorInfo = EditorInfo()
            val connection = compose.runOnIdle {
                val focused = checkNotNull(compose.activity.window.decorView.findFocus())
                checkNotNull(focused.onCreateInputConnection(editorInfo))
            }
            assertTrue(EditorInfoCompat.getContentMimeTypes(editorInfo).isNotEmpty())
            val accepted = compose.runOnIdle {
                connection.commitContent(
                    InputContentInfo(
                        uri,
                        ClipDescription("img", arrayOf("image/png")),
                        null,
                    ),
                    0,
                    null,
                )
            }
            assertTrue(accepted)
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.uiState.value.attachments(target).singleOrNull()?.reference != null
            }
            assertEquals("unlocked.png", model.uiState.value.attachments(target).single().filename)
        } finally {
            runBlocking { store.close() }
        }
    }

    @Test
    fun composerWithoutAttachmentCapabilityLeavesIncomingUriUntouched() {
        val store = ComposerJournalStore(compose.activity, temporary.newFolder("journal-noattach"))
        val service = stubService(withAttachments = false)
        val model =
            ChatComposerModel(
                service,
                store,
                WorkspaceIdentity("https://api.example/", "u", "s", "o"),
                { true },
                {},
                {},
            )
        val target = ComposerTarget()
        val uri = Uri.parse("content://com.external.ui.noattach/file.png")
        shadowOf(compose.activity.contentResolver)
            .registerInputStream(uri, "pngbytes".byteInputStream())

        try {
            compose.setContent {
                OkouTheme(false) { ChatComposerField(model = model, target = target) }
            }
            val input = compose.onNodeWithTag("message_input").assertIsDisplayed()
            input.performClick()
            val editorInfo = EditorInfo()
            val focused = compose.runOnIdle {
                checkNotNull(compose.activity.window.decorView.findFocus())
            }
            val connection = compose.runOnIdle {
                checkNotNull(focused.onCreateInputConnection(editorInfo))
            }
            assertTrue(EditorInfoCompat.getContentMimeTypes(editorInfo).isEmpty())
            val accepted = compose.runOnIdle {
                connection.commitContent(
                    InputContentInfo(
                        uri,
                        ClipDescription("img", arrayOf("image/png")),
                        null,
                    ),
                    0,
                    null,
                )
            }
            assertFalse(accepted)
            val node = input.fetchSemanticsNode()
            val center = compose.runOnIdle {
                node.layoutInfo.coordinates.localToWindow(
                    Offset(node.size.width / 2f, node.size.height / 2f),
                )
            }
            val composeView = compose.runOnIdle {
                findAndroidComposeView(compose.activity.window.decorView)
            }
            val description = ClipDescription("drop", arrayOf("application/pdf"))
            val clip = ClipData(description, ClipData.Item(uri))
            compose.runOnIdle {
                composeView.dispatchDragEvent(
                    buildDragEvent(
                        DragEvent.ACTION_DRAG_STARTED,
                        center.x,
                        center.y,
                        description,
                        null,
                    ),
                )
                composeView.dispatchDragEvent(
                    buildDragEvent(
                        DragEvent.ACTION_DRAG_ENTERED,
                        center.x,
                        center.y,
                        description,
                        null,
                    ),
                )
                composeView.dispatchDragEvent(
                    buildDragEvent(
                        DragEvent.ACTION_DRAG_LOCATION,
                        center.x,
                        center.y,
                        description,
                        null,
                    ),
                )
                val handled =
                    composeView.dispatchDragEvent(
                        buildDragEvent(
                            DragEvent.ACTION_DROP,
                            center.x,
                            center.y,
                            description,
                            clip,
                        ),
                    )
                assertFalse(handled)
                composeView.dispatchDragEvent(
                    buildDragEvent(
                        DragEvent.ACTION_DRAG_ENDED,
                        center.x,
                        center.y,
                        description,
                        null,
                    ),
                )
            }
            compose.runOnIdle {
                assertTrue(model.uiState.value.attachments(target).isEmpty())
            }
        } finally {
            runBlocking { store.close() }
        }
    }

    @Test
    fun externalDraftReplacementBeforeSynchronizeDoesNotClobberRemoteMentions() {
        val store = ComposerJournalStore(compose.activity, temporary.newFolder("journal-sync"))
        val service = stubService(withAttachments = true)
        val model =
            ChatComposerModel(
                service,
                store,
                WorkspaceIdentity("https://api.example/", "u", "s", "o"),
                { true },
                {},
                {},
            )
        val target = ComposerTarget()
        val localMention =
            ComposerInlineMention(0, 6, ComposerMentionTarget.Chat("chat-local", "Local"))
        val remoteMention =
            ComposerInlineMention(0, 9, ComposerMentionTarget.Project("proj-1", "Research"))

        try {
            compose.runOnIdle { model.open(target) }
            compose.waitUntil(5_000) { model.uiState.value.journal != null }
            compose.runOnIdle {
                model.edit(target, "@Local hi", listOf(localMention))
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
                model.edit(target, "@Research remote", listOf(remoteMention))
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
        } finally {
            runBlocking { store.close() }
        }
    }

    @Test
    fun switchingTargetsInsideSharedEditorKeyAdoptsNewDraftCleanly() {
        val store = ComposerJournalStore(compose.activity, temporary.newFolder("journal-switch"))
        val service = stubService(withAttachments = true)
        val model =
            ChatComposerModel(
                service,
                store,
                WorkspaceIdentity("https://api.example/", "u", "s", "o"),
                { true },
                {},
                {},
            )
        val firstTarget = ComposerTarget()
        val secondTarget = ComposerTarget(threadId = "thread-2")
        var activeTarget by mutableStateOf(firstTarget)
        var mounted by mutableStateOf(true)

        try {
            compose.setContent {
                OkouTheme(false) {
                    if (mounted) {
                        ChatComposerField(model = model, target = activeTarget, editorKey = Unit)
                    }
                }
            }
            compose.waitUntil(5_000) { model.uiState.value.journal != null }

            val input = compose.onNodeWithTag("message_input").assertIsDisplayed()
            input.performClick()
            val firstConnection = compose.runOnIdle {
                val focused = checkNotNull(compose.activity.window.decorView.findFocus())
                checkNotNull(focused.onCreateInputConnection(EditorInfo()))
            }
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
            val secondConnection = compose.runOnIdle {
                val focused = checkNotNull(compose.activity.window.decorView.findFocus())
                checkNotNull(focused.onCreateInputConnection(EditorInfo()))
            }
            compose.runOnIdle {
                assertTrue(secondConnection.commitText("Draft B", 1))
                mounted = false
            }
            compose.runOnIdle {
                assertEquals("Draft B", model.uiState.value.entry(secondTarget).text)
            }
        } finally {
            runBlocking { store.close() }
        }
    }

    @Test
    fun liveMentionsStayCurrentAcrossSynchronizeAndProgrammaticEditBeforeRecomposition() {
        val store = ComposerJournalStore(compose.activity, temporary.newFolder("journal-mentions"))
        val service = stubService(withAttachments = true)
        val model =
            ChatComposerModel(
                service,
                store,
                WorkspaceIdentity("https://api.example/", "u", "s", "o"),
                { true },
                {},
                {},
            )
        val target = ComposerTarget()
        val topic = ComposerMentionTarget.Chat("chat-topic", "Topic")
        val initialMention = ComposerInlineMention(0, 6, topic)
        val shiftedMention = ComposerInlineMention(1, 7, topic)

        try {
            compose.runOnIdle { model.open(target) }
            compose.waitUntil(5_000) { model.uiState.value.journal != null }
            compose.runOnIdle {
                model.edit(target, "@Topic", listOf(initialMention))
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
                assertEquals(
                    listOf(shiftedMention),
                    controller.liveMentions(listOf(initialMention)),
                )

                controller.synchronize()
                assertEquals(
                    listOf(shiftedMention),
                    controller.liveMentions(listOf(initialMention)),
                )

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
                editor.replace("@Topic ", TextRange(7))
                model.edit(target, "@Topic ", listOf(initialMention))
                controller.recordProgrammaticEdit("@Topic ")
                assertEquals(listOf(initialMention), controller.liveMentions(emptyList()))
            }
        } finally {
            runBlocking { store.close() }
        }
    }

    private fun stubService(withAttachments: Boolean): ChatComposerService =
        object : ChatComposerService {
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

            override suspend fun composerDraft(target: ServerDraftTarget): ComposerDraft =
                plainDraftDocument("")

            override suspend fun saveComposerDraft(target: ServerDraftTarget, text: String) = Unit

            override suspend fun createThread(request: CreateThreadRequest): CreatedThread =
                error("unused")

            override suspend fun sendFirstInput(request: SendRequestVariant4): AcceptedInput =
                error("unused")

            override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput =
                error("unused")

            override suspend fun observeInput(
                threadId: String,
                eventId: String,
            ): InputObservation = error("unused")
        }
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
