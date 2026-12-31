package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.ComposerTarget as Target
import android.content.*
import android.content.pm.*
import android.net.Uri
import java.util.concurrent.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@Config(qualifiers = "en-rUS")
internal class ChatComposerShareTest : ChatComposerModelTestFixture() {
    @Test
    fun emptyDraftPopulatesSharedTextAndResetsStaleDestination() = check { service, _, model ->
        val composer = openIdle(model, Target())
        composer.selectDestination(Target(), DraftSendDestination(projectId = "proj-1"))
        advanceUntilIdle()

        composer.receiveShare("Check this article\nhttps://example.com", emptyList())
        advanceUntilIdle()

        val state = composer.uiState.value
        assertEquals("Check this article\nhttps://example.com", state.entry(Target()).text)
        assertNull(state.entry(Target()).sendDestination)
        assertEquals("Check this article\nhttps://example.com", service.saves.last().second)
    }

    @Test
    fun coldStartDraftComposerStagesLocallyAndAutoUploadsWhenReadyAttaches() =
        checkStagedUpload(
            Uri.parse("content://com.external.gallery/cold.png"),
            ByteArray(128),
            sharedText = "Cold start share",
        ) { composer, uri ->
            composer.receiveShare("Cold start share", listOf(uri))
        }

    @Test
    fun lateRemoteDraftReadDoesNotOverwriteSharedDraft() = check { service, _, model ->
        val remoteReadGate = CompletableDeferred<Unit>()
        service.draftRead = {
            remoteReadGate.await()
            plainDraftDocument("Stale remote draft")
        }
        val composer = openModel(model, Target())

        settleAfter { composer.receiveShare("Fresh local share", emptyList()) }
        settleAfter { remoteReadGate.complete(Unit) }

        assertEquals("Fresh local share", composer.uiState.value.entry(Target()).text)
        assertEquals("Fresh local share", service.drafts[ServerDraftTarget()]?.plainText())
    }

    @Test
    fun clearsStaleCreatedThreadIdBeforeApplyingShare() = check { service, _, model ->
        val composer = openIdle(model, Target())

        settleAfter { composer.edit(Target(), "First chat") }
        settleAfter { composer.send(Target()) }
        val createdThreadId = checkNotNull(composer.uiState.value.entry(Target()).createdThreadId)

        settleAfter { composer.receiveShare("Second shared chat", emptyList()) }

        val state = composer.uiState.value
        assertNull(state.entry(Target()).createdThreadId)
        assertEquals("Second shared chat", state.entry(Target()).text)
        assertEquals("", state.entry(Target(threadId = createdThreadId)).text)
    }

    @Test
    fun singleItemWhoseTextMatchesUriStringIsFullyConsumedWithoutLeakingUriText() {
        val authority = "com.external.receive.uritext"
        val image = Uri.parse("content://$authority/photo.png")
        registerTypedProvider(authority, mapOf("photo.png" to "image/png"))
        for (text in listOf(image.toString(), "")) {
            val partition =
                partitionReceivedClipData(app, clip("image/png", ClipData.Item(text, null, image)))
            assertEquals(text, listOf(image), partition.attachments.map { it.uri })
            assertEquals(text, setOf(0), partition.consumedItemIndices)
        }
    }

    @Test
    fun mixedAcceptedAndRejectedUrisConsumeOnlyAcceptedItems() {
        val authority = "com.external.receive.partial"
        val valid = Uri.parse("content://$authority/ok.pdf")
        registerTypedProvider(authority, mapOf("ok.pdf" to "application/pdf"))
        val fileUri = Uri.parse("file:///tmp/nope.txt")
        val ownUri = Uri.parse("content://${app.packageName}.chat-attachments/private")

        val clip = clip("*/*", ClipData.Item(fileUri), ClipData.Item(valid), ClipData.Item(ownUri))
        val partition = partitionReceivedClipData(app, clip)
        assertEquals(listOf(valid), partition.attachments.map { it.uri })
        assertEquals(setOf(1), partition.consumedItemIndices)
    }

    private fun registerTypedProvider(authority: String, types: Map<String, String>): Unit =
        registerStubProvider(
            authority,
            object : StubContentProvider() {
                override fun getType(uri: Uri): String? = types[uri.lastPathSegment]
            },
        )
}

@OptIn(ExperimentalCoroutinesApi::class)
@Config(qualifiers = "en-rUS")
internal class ChatComposerShareOrderingTest : ChatComposerModelTestFixture() {
    @Test
    fun textOnlyShareWaitsBehindInFlightAttachmentShareInArrivalOrder() {
        val gate = StorageGate()
        check(storageDispatcher = gate::wrap) { service, store, create ->
            service.enableAttachments()
            val firstUri = store.registerAttachment("first.png", "first-image")
            val composer = openIdle(create, Target())

            gate.holdingNextRead(
                start = { runStep { composer.receiveShare("First share", listOf(firstUri)) } },
            ) {
                runStep { composer.receiveShare("Second share", emptyList()) }
                assertEquals("", composer.uiState.value.entry(Target()).text)
                assertTrue(composer.uiState.value.attachments(Target()).isEmpty())
                assertFalse(composer.uiState.value.canSend(Target()))
            }

            val ready = composer.uiState.first { it.canSend(Target()) }
            advanceUntilIdle()
            assertEquals("First share\n\nSecond share", ready.entry(Target()).text)
            assertEquals(listOf("first.png"), ready.attachments(Target()).map { it.filename })
            assertEquals(
                "First share\n\nSecond share",
                service.drafts[ServerDraftTarget()]?.editableContent()?.text,
            )
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@Config(qualifiers = "en-rUS")
internal class ChatComposerReceiveContentProbeReuseTest : ChatComposerModelTestFixture() {
    private fun AttachmentMetadataProvider.assertReads(types: Int, streams: Int, queries: Int) {
        assertEquals("getType", types, getTypeCalls.get())
        assertEquals("getStreamTypes", streams, getStreamTypesCalls.get())
        assertEquals("query", queries, queryCalls.get())
    }

    @Test
    fun providerProbeTakesPrecedenceOverLowerPriorityClipMimeHint() = check { _, store, _ ->
        val authority = "com.external.receive.reuse.precedence"
        val uri = Uri.parse("content://$authority/item")
        val provider = AttachmentMetadataProvider("image/png; charset=utf-8", "photo.jpg", 42L)
        registerStubProvider(authority, provider)

        val partition = partitionReceivedClipData(app, clip("image/webp", ClipData.Item(uri)))
        val source = partition.attachments.single()
        assertEquals("image/webp", source.clipMimeHint)
        assertEquals(ProviderMimeProbe("image/png; charset=utf-8"), source.providerMimeProbe)

        val resolved = store.readAttachmentMetadataSources(partition.attachments).single().second
        assertEquals("image/png", resolved.attachment.contentType)
        assertEquals("photo.jpg.png", resolved.attachment.filename)
        provider.assertReads(types = 1, streams = 0, queries = 1)
    }

    @Test
    fun revokedGrantAfterPartitionStillMarksSourceUnavailableAndSkipsStaging() =
        check { service, store, model ->
            service.enableAttachments()
            val authority = "com.external.receive.reuse.revoked"
            val uri = Uri.parse("content://$authority/revoked.png")
            val provider = AttachmentMetadataProvider("image/png", "revoked.png", 64L)
            registerStubProvider(authority, provider)
            shadowOf(store.contentResolver).registerInputStream(uri, "png".byteInputStream())

            val partition = partitionReceivedClipData(app, clip("image/png", ClipData.Item(uri)))
            assertEquals(1, provider.getTypeCalls.get())
            assertEquals(0, provider.queryCalls.get())

            provider.failure = SecurityException("Permission revoked")
            val composer = openIdle(model, Target())
            composer.addAttachmentSources("new:", "new:", partition.attachments)
            composer.uiState.first { it.attachments(Target()).size == 1 }
            advanceUntilIdle()

            val attachment = composer.uiState.value.attachments(Target()).single()
            assertEquals(AttachmentFailure.SourceUnavailable, attachment.failure)
            assertFalse(attachment.staged)
            assertNull(attachment.reference)
            provider.assertReads(types = 1, streams = 0, queries = 1)
        }
}

private fun clip(label: String, mimeTypes: Array<String>, vararg items: ClipData.Item): ClipData =
    ClipData(ClipDescription(label, mimeTypes), items.first()).apply {
        for (index in 1 until items.size) addItem(items[index])
    }

private fun clip(mime: String, vararg items: ClipData.Item): ClipData =
    clip("clip", arrayOf(mime), *items)
