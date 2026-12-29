package ai.okou.android.chat

import ai.okou.android.share.rejectedPickerUris
import android.net.Uri
import java.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@OptIn(ExperimentalCoroutinesApi::class)
@Config(qualifiers = "en-rUS")
internal class ChatAttachmentMetadataTest : ChatComposerModelTestFixture() {
    @Test
    fun mixedPickerResultsUploadOnlyExternalFilesAndRejectedReplacementsKeepTheDraft() =
        check { service, store, create ->
            val uploads = mutableListOf<String>()
            service.enableAttachments { uploads += it.filename }
            val composer = openIdle(create)
            val rejected = rejectedPickerUris(app)
            val first = store.registerAttachment("first.txt")
            val last = store.registerAttachment("last.txt")

            composer.addAttachments(existing.key, existing.key, listOf(first) + rejected + last)
            val attachments = composer.uiState.first { it.canSend(existing) }.attachments(existing)
            assertEquals(listOf("first.txt", "last.txt"), attachments.map { it.filename })
            assertTrue(attachments.all { it.reference != null })

            composer.addAttachments(existing.key, existing.key, rejected, attachments.first().key)
            val after = composer.uiState.first { it.canSend(existing) }
            assertEquals(attachments, after.attachments(existing))
            assertEquals(listOf("first.txt", "last.txt"), uploads.sorted())
        }

    @Test
    fun pastedAttachmentDuringWorkspacePreparingStagesLocallyAndAutoUploadsOnReady() =
        checkStagedUpload(
            Uri.parse("content://com.external.paste/pasted.png"),
            "pasted-bytes".toByteArray(),
        ) { composer, uri ->
            composer.open(ComposerTarget())
            assertTrue(composer.canStageAttachments)
            val incoming = listOf(IncomingAttachmentSource(uri, clipMimeHint = "image/png"))
            composer.addAttachmentSources("new:", "new:", incoming)
        }

    @Test
    fun connectedWorkspaceWithoutAttachmentServiceRejectsStaging() = check { _, store, model ->
        val composer = openIdle(model, ComposerTarget())

        assertFalse(composer.canStageAttachments)
        val uri = Uri.parse("content://com.external.disabled/file.pdf")
        shadowOf(store.contentResolver).registerInputStream(uri, "pdf".byteInputStream())
        composer.addAttachmentSources("new:", "new:", listOf(IncomingAttachmentSource(uri)))
        advanceUntilIdle()

        assertTrue(composer.uiState.value.attachments(ComposerTarget()).isEmpty())
    }

    private fun meta(
        suffix: String,
        type: String? = null,
        streamTypes: Array<String>? = null,
        displayName: String? = null,
        size: Long? = null,
        path: String = "1",
        clipMimeHint: String? = null,
        failure: RuntimeException? = null,
    ): DraftChatAttachment {
        val uri = metadataUri(suffix, type, displayName, path, streamTypes, size, failure)
        return app.contentResolver.attachmentMetadata(uri, clipMimeHint)
    }

    private fun metadataUri(
        suffix: String,
        type: String?,
        displayName: String?,
        path: String = "1",
        streamTypes: Array<String>? = null,
        size: Long? = null,
        failure: RuntimeException? = null,
    ): Uri {
        val authority = "com.external.meta.$suffix"
        val provider = AttachmentMetadataProvider(type, displayName, size, streamTypes, failure)
        registerStubProvider(authority, provider)
        return Uri.parse("content://$authority/$path")
    }
}
