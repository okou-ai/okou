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
    fun freshUploadUsesCopiedBytesAndRetryRechecksTheLocalFile() = check { service, store, create ->
        val sizes = mutableListOf<Long?>()
        service.enableAttachments {
            sizes += it.size
            if (sizes.size == 1) throw networkError()
        }
        val composer = openIdle(create)
        val authority = "com.external.attachment.size"
        val uri = store.registerAttachment("notes.txt", "notes", authority)
        registerStubProvider(authority, AttachmentMetadataProvider("text/plain", "notes.txt", 99L))
        composer.addAttachments(existing.key, existing.key, listOf(uri))
        val failed =
            composer.uiState
                .first {
                    it.attachments(existing).singleOrNull()?.failure ==
                        AttachmentFailure.UploadFailed
                }
                .attachments(existing)
                .single()
        assertEquals(5L, failed.size)

        composer.attachmentFile(failed.key).writeText("new")
        composer.retryAttachment(failed.key)
        val uploaded =
            composer.uiState.first { it.canSend(existing) }.attachments(existing).single()
        assertEquals(listOf(5L, 3L), sizes)
        assertEquals(3L, uploaded.size)
    }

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
            val incoming = listOf(IncomingAttachmentSource(uri, ReceivedClip("image/png", null)))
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
}
