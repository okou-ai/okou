package ai.okou.android

import ai.okou.android.chat.AttachmentMetadataProvider
import ai.okou.android.chat.ComposerTarget as Target
import ai.okou.android.chat.StubContentProvider
import ai.okou.android.chat.commitImage
import ai.okou.android.chat.dropPdf
import ai.okou.android.chat.focusedInputConnection
import android.content.ClipData
import android.content.pm.ProviderInfo
import android.net.Uri
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.core.view.inputmethod.InputConnectionCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = ComposerReceiveContentApplication::class)
internal class ChatComposerReceiveContentRootTest : ChatComposerRootTestFixture() {
    private val providers = mutableMapOf<Uri, AttachmentMetadataProvider>()

    @Test
    fun pastingAnImageWithACaptionInsertsTextOnceAndKeepsLaterTyping() {
        val image = registerExternalFile("com.external.ui.paste", "captioned.png")
        val input = openFocusedInput()
        val clip =
            ClipData(
                "photo",
                arrayOf("text/plain", "image/png"),
                ClipData.Item("Notes", null, image),
            )
        compose.activity.clipboardManager().setPrimaryClip(clip)
        input.performSemanticsAction(SemanticsActions.PasteText)
        input.performTextInput("!")
        awaitUploadedAttachment("captioned.png")
        assertEquals("Notes!", draftText())
        assertProviderCalls(image)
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
    fun clearingAnUncaptionedImageLetsTheNextMessageSendWhileTheProviderIsStillBusy() {
        val authority = "com.external.ui.pending"
        val image = Uri.parse("content://$authority/pending.png")
        val gate = LatchGate()
        val provider =
            object : StubContentProvider() {
                override fun getType(uri: Uri): String {
                    gate.hold(30)
                    return "image/png"
                }
            }
        provider.attachInfo(
            compose.activity.application,
            ProviderInfo().apply { this.authority = authority },
        )
        ShadowContentResolver.registerProviderInternal(authority, provider)
        val input = openFocusedInput()
        releaseLatches(gate.release) {
            onIdle { assertTrue(focusedInputConnection(compose.activity).commitImage(image)) }
            awaitConversation { gate.started.count == 0L }
            tag("chat-options-button").performClick()
            awaitTagNode("chat-options-clear").performClick()
            waitGone(hasTestTag("connector-sheet"))
            input.performTextInput("Next")
            waitExists(hasContentDescription("Send") and isEnabled())
            assertEquals("Next", draftText())
        }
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
