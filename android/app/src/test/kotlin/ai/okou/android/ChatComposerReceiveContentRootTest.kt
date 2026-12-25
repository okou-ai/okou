package ai.okou.android

import ai.okou.android.chat.AttachmentMetadataProvider
import ai.okou.android.chat.ComposerTarget as Target
import android.content.ClipData
import android.content.ClipDescription
import android.content.ContentResolver
import android.content.Context
import android.content.pm.ProviderInfo
import android.net.Uri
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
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
        assertProviderCalls(uri, typeCalls = 1, streamCalls = 0)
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
        assertProviderCalls(pdfUri, typeCalls = 1, streamCalls = 0)
        val singleItemMixed =
            ClipData(
                ClipDescription("single-mixed", arrayOf("text/plain", "image/png")),
                ClipData.Item(" — Photo caption", null, captionUri),
            )
        pasteClip(input, singleItemMixed)
        assertEquals("image/png", awaitUploadedAttachment("caption.png").contentType)
        assertProviderCalls(captionUri, typeCalls = 1, streamCalls = 0)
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
        assertProviderCalls(validUri, typeCalls = 1, streamCalls = 0)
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
        assertProviderCalls(pdfUri, typeCalls = 1, streamCalls = 0)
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
        assertProviderCalls(uri, typeCalls = 1, streamCalls = 1)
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
        assertProviderCalls(uri, typeCalls = 1, streamCalls = 0)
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

    private fun assertProviderCalls(uri: Uri, typeCalls: Int, streamCalls: Int) {
        val provider = providers.getValue(uri)
        assertEquals(typeCalls, provider.getTypeCalls.get())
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

private fun InputConnection.commitImage(uri: Uri, label: String = "img", flags: Int = 0): Boolean =
    commitContent(
        InputContentInfo(uri, ClipDescription(label, arrayOf("image/png")), null),
        flags,
        null,
    )

private fun dropPdf(
    activity: ComponentActivity,
    node: SemanticsNode,
    item: ClipData.Item,
): Boolean {
    val center =
        node.layoutInfo.coordinates.localToWindow(
            Offset(node.size.width / 2f, node.size.height / 2f),
        )
    val description = ClipDescription("drop", arrayOf("application/pdf"))
    val composeView = findAndroidComposeView(activity.window.decorView)
    return dispatchDrop(composeView, center, description, ClipData(description, item))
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
