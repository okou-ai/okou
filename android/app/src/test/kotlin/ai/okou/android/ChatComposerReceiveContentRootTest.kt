package ai.okou.android

import ai.okou.android.chat.AttachmentMetadataProvider
import ai.okou.android.chat.ComposerTarget as Target
import ai.okou.android.chat.commitImage
import ai.okou.android.chat.dropPdf
import ai.okou.android.chat.findAndroidComposeView
import ai.okou.android.chat.focusedInputConnection
import android.content.ClipData
import android.content.ClipDescription
import android.content.ContentResolver
import android.content.Context
import android.content.pm.ProviderInfo
import android.net.Uri
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.core.view.inputmethod.InputConnectionCompat
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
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

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = ComposerReceiveContentApplication::class)
internal class ChatComposerReceiveContentRootTest : ChatComposerRootTestFixture() {
    private val providers = mutableMapOf<Uri, AttachmentMetadataProvider>()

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
        assertProviderCalls(uri)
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
        val clipDescription = ClipDescription("mixed", arrayOf("text/plain", "application/pdf"))
        val mixed =
            ClipData(clipDescription, ClipData.Item("Please review")).apply {
                addItem(ClipData.Item(pdfUri))
            }
        pasteClip(input, mixed)
        val pdfAttachment = awaitUploadedAttachment("spec.pdf")
        input.assertTextContains("Please review")
        assertEquals("Please review", draftText())
        assertEquals("spec.pdf", pdfAttachment.filename)
        assertEquals("application/pdf", pdfAttachment.contentType)
        assertProviderCalls(pdfUri)
        val singleItemMixed =
            ClipData(
                ClipDescription("single-mixed", arrayOf("text/plain", "image/png")),
                ClipData.Item(" — Photo caption", null, captionUri),
            )
        pasteClip(input, singleItemMixed)
        assertEquals("image/png", awaitUploadedAttachment("caption.png").contentType)
        assertProviderCalls(captionUri)
        input.assertTextContains("Please review — Photo caption")
        assertEquals("Please review — Photo caption", draftText())
    }

    @Test
    fun imeCommitContentAttachesExternalImageAndRejectsUnsafeUri() {
        val validUri = registerExternalFile("com.external.ui.ime", "sticker.png")
        val uriText =
            "content://${compose.activity.application.packageName}.chat-attachments/secret.png"
        val unsafeUri = Uri.parse(uriText)
        openFocusedInput()
        val connection = compose.runOnIdle { focusedInputConnection(compose.activity) }
        val committed = compose.runOnIdle {
            connection.commitImage(
                validUri,
                "sticker",
                InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
            )
        }
        assertTrue(committed)
        assertFalse(compose.runOnIdle { connection.commitImage(unsafeUri, "unsafe") })
        awaitUploadedAttachment("sticker.png")
        assertProviderCalls(validUri)
        assertEquals(1, checkNotNull(editor).uiState.value.attachments(Target()).size)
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
                dropPdf(compose.activity, node, ClipData.Item(pdfUri.toString(), null, pdfUri)),
            )
        }
        awaitUploadedAttachment("dropped.pdf")
        assertProviderCalls(pdfUri)
        input.assertTextContains("Notes: ")
        assertEquals("Notes: ", draftText())
    }

    @Test
    fun pastingRawUriClipWithoutProviderTypeSniffsPngInsteadOfUriListMime() {
        val (uri, provider) =
            registerCountingContentProvider(
                context = compose.activity.application,
                authority = "com.external.ui.rawuri",
                path = "photo",
                displayName = null,
                mimeType = null,
                bytes = testPngBytes(),
                contentResolver = compose.activity.contentResolver,
            )
        pasteClip(openFocusedInput(), ClipData.newRawUri("photo", uri))
        val attachment = awaitUploadedAttachment("photo.png")
        assertEquals("photo.png", attachment.filename)
        assertEquals("image/png", attachment.contentType)
        assertEquals(1, provider.getTypeCalls.get())
        assertEquals(1, provider.getStreamTypesCalls.get())
        assertEquals(1, provider.queryCalls.get())
    }

    @Test
    fun pastingStreamableCursorClipReusesTypeAndStreamProbesThroughUpload() {
        val uri =
            registerExternalFile(
                authority = "com.external.ui.cursor",
                filename = "cursor-photo",
                mimeType = "vnd.android.cursor.item/photo",
                streamTypes = arrayOf("image/*", "image/png"),
            )
        val input = openFocusedInput()
        pasteClip(input, ClipData(ClipDescription("cursor", arrayOf("*/*")), ClipData.Item(uri)))
        val attachment = awaitUploadedAttachment("cursor-photo.png")
        assertEquals("cursor-photo.png", attachment.filename)
        assertEquals("image/png", attachment.contentType)
        assertProviderCalls(uri, streamCalls = 1)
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
        assertProviderCalls(uri)
        assertEquals("Draft", draftText())
    }

    private fun openFocusedInput(draft: String? = null): SemanticsNodeInteraction {
        (compose.activity.application as ComposerRootApplication).contextGate.countDown()
        compose.onNode(hasText("New Message") and hasClickAction()).performClick()
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        return tag("message_input").assertIsDisplayed().apply {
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
                ?.attachments(Target())
                ?.firstOrNull { it.filename == filename }
                ?.reference != null
        }
        checkNotNull(editor).uiState.value.attachments(Target()).single { it.filename == filename }
    }

    private fun draftText(): String = checkNotNull(editor).uiState.value.entry(Target()).text

    private fun assertProviderCalls(uri: Uri, streamCalls: Int = 0) {
        val provider = providers.getValue(uri)
        assertEquals(1, provider.getTypeCalls.get())
        assertEquals(streamCalls, provider.getStreamTypesCalls.get())
        assertEquals(1, provider.queryCalls.get())
    }

    private fun registerExternalFile(
        authority: String,
        filename: String,
        mimeType: String = "image/png",
        bytes: ByteArray = testPngBytes(),
        streamTypes: Array<String>? = null,
    ): Uri =
        registerCountingContentProvider(
                context = compose.activity.application,
                authority = authority,
                path = filename,
                displayName = filename,
                mimeType = mimeType,
                bytes = bytes,
                streamTypes = streamTypes,
                contentResolver = compose.activity.contentResolver,
            )
            .also { (uri, provider) -> providers[uri] = provider }
            .first
}

internal fun imageClip(uri: Uri): ClipData =
    ClipData(ClipDescription("image", arrayOf("image/png")), ClipData.Item(uri))

internal fun registerTestContentProvider(
    context: Context,
    authority: String,
    path: String,
    displayName: String?,
    mimeType: String?,
    bytes: ByteArray,
    contentResolver: ContentResolver = context.contentResolver,
): Uri =
    registerCountingContentProvider(
            context,
            authority,
            path,
            displayName,
            mimeType,
            bytes,
            contentResolver = contentResolver,
        )
        .first

internal fun registerCountingContentProvider(
    context: Context,
    authority: String,
    path: String,
    displayName: String?,
    mimeType: String?,
    bytes: ByteArray,
    streamTypes: Array<String>? = null,
    contentResolver: ContentResolver = context.contentResolver,
): Pair<Uri, AttachmentMetadataProvider> {
    val uri = Uri.parse("content://$authority/$path")
    val provider =
        AttachmentMetadataProvider(mimeType, displayName, bytes.size.toLong(), streamTypes)
    provider.attachInfo(context, ProviderInfo().apply { this.authority = authority })
    ShadowContentResolver.registerProviderInternal(authority, provider)
    shadowOf(contentResolver).registerInputStream(uri, bytes.inputStream())
    return uri to provider
}
