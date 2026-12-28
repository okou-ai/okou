package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.MaxChatAttachmentBytes
import ai.okou.android.api.generated.*
import ai.okou.android.chat.ComposerTarget as Target
import ai.okou.android.share.SharePackageManagerShadow
import android.content.*
import android.content.pm.*
import android.net.Uri
import android.os.Process
import androidx.lifecycle.ViewModelStore
import java.io.InputStream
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
    fun existingDraftWithMixedCasePickerUriAppendsShareAndPreservesDestination() =
        check { service, store, model ->
            service.enableAttachments()
            val first = Uri.parse("CONTENT://com.external.docs/existing.txt")
            val second = Uri.parse("content://com.external.docs/shared.txt")
            val resolver = shadowOf(store.contentResolver)
            resolver.registerInputStream(first, "old".byteInputStream())
            resolver.registerInputStream(second, "new".byteInputStream())

            val composer = openIdle(model, Target())
            composer.selectDestination(Target(), DraftSendDestination(projectId = "proj-1"))
            composer.edit(Target(), "Existing note")
            composer.addAttachments("new:", "new:", listOf(first))
            composer.uiState.first { it.attachments(Target()).singleOrNull()?.reference != null }

            composer.receiveShare("Shared context", listOf(second))
            val state =
                composer.uiState.first {
                    val attachments = it.attachments(Target())
                    attachments.size == 2 &&
                        attachments.all { attachment -> attachment.reference != null }
                }
            val entry = state.entry(Target())
            assertEquals("Existing note\n\nShared context", entry.text)
            assertEquals("proj-1", entry.sendDestination?.projectId)
            val attachments = state.attachments(Target())
            assertEquals(listOf("existing.txt", "shared.txt"), attachments.map { it.filename })
            assertTrue(attachments.all { it.reference != null })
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
    fun oversizedAndUnreadableExternalUrisSurfaceStandardInlineFailures() =
        check { service, store, model ->
            service.enableAttachments()
            val unreadable =
                store.registerAttachment("gone.pdf", failingInputStream(), "com.external.missing")
            val oversized = Uri.parse("content://com.external.big/video.mp4")
            val provider =
                AttachmentMetadataProvider("video/mp4", "video.mp4", MaxChatAttachmentBytes + 1)
            registerStubProvider("com.external.big", provider)

            val composer = openIdle(model, Target())
            composer.receiveShare("", listOf(oversized, unreadable))
            val failedState =
                composer.uiState.first {
                    val items = it.attachments(Target())
                    items.size == 2 && items.all { item -> item.failure != null }
                }
            advanceUntilIdle()

            val attachments = failedState.attachments(Target())
            assertEquals(2, attachments.size)
            assertEquals(AttachmentFailure.TooLarge, attachments[0].failure)
            assertEquals(AttachmentFailure.SourceUnavailable, attachments[1].failure)
            assertFalse(failedState.canSend(Target()))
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
    fun ignoresShareWhenFirstSendIsInFlight() {
        for (target in listOf(Target(), Target(projectId = "proj-1"))) {
            check { service, _, model ->
                val sendGate = service.gate()
                service.firstWrite = { request ->
                    sendGate.await()
                    val created =
                        service.create(
                            CreateThreadRequest(
                                clientThreadId = request.clientThreadId,
                                eventId = request.chatThreadEventId,
                                projectId = target.projectId,
                            ),
                        )
                    checkNotNull(created)
                    AcceptedInput(request.clientThreadId)
                }
                val composer = openIdle(model, target)
                settleAfter { composer.edit(target, "First prompt") }
                runStep { composer.send(target) }

                assertFalse(composer.uiState.value.canReceiveShare)
                runStep { composer.receiveShare("Should wait", emptyList()) }
                assertEquals("", composer.uiState.value.entry(Target()).text)

                settleAfter { sendGate.complete(Unit) }
                val createdId = checkNotNull(composer.uiState.value.entry(target).createdThreadId)
                assertEquals("", composer.uiState.value.entry(Target(threadId = createdId)).text)
                assertTrue(composer.uiState.value.canReceiveShare)

                if (target.projectId != null) {
                    settleAfter { composer.receiveShare("After project send", emptyList()) }
                    assertEquals("After project send", composer.uiState.value.entry(Target()).text)
                }
            }
        }
    }

    @Test
    fun coldStartShareSurvivesDraftComposerRetirementBeforeStagingCompletes() =
        check { service, store, _ ->
            service.enableAttachments()
            val enteredRead = CountDownLatch(1)
            val releaseRead = CountDownLatch(1)
            val payload = "retained-payload".toByteArray()
            val uri = Uri.parse("content://com.external.gallery/retired.png")
            shadowOf(store.contentResolver)
                .registerInputStream(
                    uri,
                    object : InputStream() {
                        private var index = 0

                        override fun read(): Int {
                            enteredRead.countDown()
                            check(releaseRead.await(5, TimeUnit.SECONDS)) {
                                "Timed out waiting to release attachment staging"
                            }
                            return if (index < payload.size) payload[index++].toInt() and 0xff
                            else -1
                        }
                    },
                )

            val startupOwner = ViewModelStore()
            val readyOwner = ViewModelStore()
            try {
                val draftComposer = createComposer(startupOwner, null, store)

                draftComposer.receiveShare("Retained across retirement", listOf(uri))
                settleAfter { startupOwner.clear() }
                assertTrue(enteredRead.await(5, TimeUnit.SECONDS))

                val readyComposer = createComposer(readyOwner, service, store)
                readyComposer.open(Target())
                releaseRead.countDown()

                val uploadedState =
                    readyComposer.uiState.first {
                        it.attachments(Target()).singleOrNull()?.reference != null &&
                            service.drafts[ServerDraftTarget()]?.editableContent()?.text ==
                                "Retained across retirement"
                    }
                advanceUntilIdle()
                val uploaded = uploadedState.attachments(Target()).single()
                assertNotNull(uploaded.reference)
                assertNull(uploaded.failure)
                assertEquals(payload.size.toLong(), uploaded.size)
            } finally {
                releaseRead.countDown()
                readyOwner.clear()
                startupOwner.clear()
            }
        }

    @Test
    fun singleImageVideoPdfOrDocumentContentUriIsConsumedAndRetainsPermissionHandle() {
        val authority = "com.external.receive.single"
        val types =
            mapOf(
                "photo.png" to "image/png",
                "clip.mp4" to "video/mp4",
                "spec.pdf" to "application/pdf",
                "report.docx" to
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            )
        registerTypedProvider(authority, types)
        val retainer = Any()

        for ((name, mime) in types) {
            val uri = Uri.parse("content://$authority/$name")
            val partition = partitionReceivedClipData(app, clip(mime, ClipData.Item(uri)), retainer)
            assertEquals(uri, partition.attachments.single().uri)
            assertEquals(mime, partition.attachments.single().clipMimeHint)
            assertSame(retainer, partition.attachments.single().permissionRetainer)
            assertEquals(setOf(0), partition.consumedItemIndices)
        }
    }

    @Test
    @Config(shadows = [SharePackageManagerShadow::class])
    fun mixedMultiItemClipAttachesFilesAndLeavesTextItemUnconsumed() {
        val authority = "com.external.receive.mixed"
        val image = Uri.parse("content://$authority/chart.png")
        val pdf = Uri.parse("content://$authority/notes.pdf")
        val types = mapOf("chart.png" to "image/png", "notes.pdf" to "application/pdf")
        registerTypedProvider(authority, types)
        val packages = shadowOf(app.packageManager) as SharePackageManagerShadow
        packages.resetCounts()
        assertRejected(ClipData.newPlainText("text", "Review these files"))
        assertEquals(0, packages.providerQueries)
        assertTrue(packages.resolutions.isEmpty())

        val clip =
            clip(
                "mixed",
                arrayOf("text/plain", "image/png", "application/pdf"),
                ClipData.Item("Review these files"),
                ClipData.Item(image),
                ClipData.Item(pdf),
            )

        val partition = partitionReceivedClipData(app, clip)
        assertEquals(listOf(image, pdf), partition.attachments.map { it.uri })
        assertEquals(
            listOf("image/png", "application/pdf"),
            partition.attachments.map { it.providerMimeProbe?.rawType },
        )
        assertEquals(setOf(1, 2), partition.consumedItemIndices)
        assertNull(partition.attachments.first().clipMimeHint)
        assertEquals(1, packages.providerQueries)
        assertEquals(listOf(authority), packages.resolutions)

        val next = partitionReceivedClipData(app, clip)
        assertEquals(partition, next)
        assertEquals(2, packages.providerQueries)
        assertEquals(listOf(authority, authority), packages.resolutions)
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
    fun plainTextAndWebUrlsAreLeftUntouched() {
        assertRejected(ClipData.newPlainText("text", "Just plain text"))
        for (url in listOf("https://example.com/report.pdf", "http://example.com/image.png")) {
            val message = clip(ClipDescription.MIMETYPE_TEXT_URILIST, ClipData.Item(Uri.parse(url)))
            assertRejected(message)
        }
    }

    @Test
    fun fileSchemeOwnAppProvidersAndIntentsAreRejected() {
        val externalAuthority = "com.external.receive.intentcheck"
        val external = Uri.parse("content://$externalAuthority/doc.pdf")
        registerTypedProvider(externalAuthority, mapOf("doc.pdf" to "application/pdf"))

        val customSelfAuthority = "com.custom.receive.internal"
        val selfProvider =
            ProviderInfo().apply {
                name = "com.custom.receive.InternalProvider"
                authority = customSelfAuthority
                packageName = "com.other.alias"
                applicationInfo = ApplicationInfo().apply { uid = Process.myUid() }
            }
        shadowOf(app.packageManager).addOrUpdateProvider(selfProvider)

        val rejectedItems =
            listOf(
                ClipData.Item(Uri.parse("file:///data/data/${app.packageName}/files/secret.txt")),
                ClipData.Item(Uri.parse("content://${app.packageName}.chat-attachments/secret")),
                ClipData.Item(Uri.parse("content://10@${app.packageName}.artifact-shares/private")),
                ClipData.Item(Uri.parse("content://$customSelfAuthority/private")),
                ClipData.Item(null, Intent(Intent.ACTION_VIEW), external),
            )
        for (item in rejectedItems) assertRejected(clip("*/*", item))
    }

    @Test
    fun securityAndIllegalArgumentFromGetTypeRejectUriSafely() {
        val authority = "com.external.receive.throwing"
        registerStubProvider(
            authority,
            object : StubContentProvider() {
                override fun getType(uri: Uri): String? =
                    when (uri.lastPathSegment) {
                        "denied" -> throw SecurityException("Permission denied")
                        "invalid" -> throw IllegalArgumentException("Malformed URI")
                        else -> null
                    }
            },
        )
        for (path in listOf("denied", "invalid")) {
            assertRejected(clip("*/*", ClipData.Item(Uri.parse("content://$authority/$path"))))
        }
    }

    @Test
    fun nonStreamableCursorUrisAreRejectedWhileStreamableCursorUrisAreAccepted() {
        val authority = "com.external.receive.cursor"
        registerStubProvider(
            authority,
            object : StubContentProvider() {
                override fun getType(uri: Uri): String? =
                    when (uri.lastPathSegment) {
                        "contact" -> "vnd.android.cursor.item/contact"
                        "wildcard" -> "vnd.android.cursor.dir/image"
                        "streamable" -> "vnd.android.cursor.item/photo"
                        else -> null
                    }

                override fun getStreamTypes(uri: Uri, mimeTypeFilter: String): Array<String>? =
                    when (uri.lastPathSegment) {
                        "contact" -> null
                        "wildcard" -> arrayOf("image/*")
                        "streamable" -> arrayOf("image/*", "image/jpeg")
                        else -> null
                    }
            },
        )

        for (rejected in listOf("contact", "wildcard")) {
            assertRejected(clip("*/*", ClipData.Item(Uri.parse("content://$authority/$rejected"))))
        }

        val streamable = Uri.parse("content://$authority/streamable")
        val partition = partitionReceivedClipData(app, clip("*/*", ClipData.Item(streamable)))
        assertEquals(listOf(streamable), partition.attachments.map { it.uri })
        assertEquals(setOf(0), partition.consumedItemIndices)
    }

    @Test
    fun clipDescriptionMimeHintIsForwardedOnlyWhenConcreteAndUnambiguous() {
        val authority = "com.external.receive.hints"
        val uri = Uri.parse("content://$authority/payload")
        registerTypedProvider(authority, mapOf("payload" to "image/*"))

        assertEquals("image/webp", singleHint(clip("image/webp", ClipData.Item(uri))))
        val actual =
            singleHint(
                clip(
                    "mixed",
                    arrayOf("text/plain", "image/png"),
                    ClipData.Item("Caption"),
                    ClipData.Item(uri),
                ),
            )
        assertEquals("image/png", actual)
        val hint =
            singleHint(
                clip("conflict", arrayOf("image/png", "application/pdf"), ClipData.Item(uri)),
            )
        assertNull(hint)
        assertNull(singleHint(clip("image/*", ClipData.Item(uri))))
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

    @Test
    fun multiUriOrMixedNonTextClipsDoNotForwardSharedClipMimeHint() {
        val authority = "com.external.receive.multihint"
        val first = Uri.parse("content://$authority/photo.png")
        val second = Uri.parse("content://$authority/report.pdf")
        registerTypedProvider(authority, mapOf("photo.png" to "image/png"))

        val clipData = clip("image/png", ClipData.Item(first), ClipData.Item(second))
        val multiPartition = partitionReceivedClipData(app, clipData)
        assertEquals(listOf(first, second), multiPartition.attachments.map { it.uri })
        assertEquals(setOf(0, 1), multiPartition.consumedItemIndices)
        assertTrue(multiPartition.attachments.all { it.clipMimeHint == null })

        val rejectedPartition =
            partitionReceivedClipData(
                app,
                clip(
                    "image/png",
                    ClipData.Item(Uri.parse("file:///tmp/photo.png")),
                    ClipData.Item(second),
                ),
            )
        assertEquals(listOf(second), rejectedPartition.attachments.map { it.uri })
        assertNull(rejectedPartition.attachments.single().clipMimeHint)
    }

    @Test
    fun singleItemWithHtmlTextAlongsideUriPreservesSelectionWhenPlainTextEmptyAndInsertsWhenPresent() {
        val authority = "com.external.receive.htmlitem"
        val image = Uri.parse("content://$authority/photo.png")
        registerTypedProvider(authority, mapOf("photo.png" to "image/png"))

        val withPlainText =
            clip(
                "html-image",
                arrayOf("text/html", "text/plain", "image/png"),
                ClipData.Item("Photo caption", "<b>Photo caption</b>", null, image),
            )
        val plainPartition = partitionReceivedClipData(app, withPlainText)
        assertEquals(listOf(image), plainPartition.attachments.map { it.uri })
        assertEquals("image/png", plainPartition.attachments.single().clipMimeHint)
        assertTrue(plainPartition.consumedItemIndices.isEmpty())

        val emptyPlainText =
            clip(
                "html-only-image",
                arrayOf("text/html", "image/png"),
                ClipData.Item("", "<b>Photo caption</b>", null, image),
            )
        val emptyPartition = partitionReceivedClipData(app, emptyPlainText)
        assertEquals(listOf(image), emptyPartition.attachments.map { it.uri })
        assertEquals("image/png", emptyPartition.attachments.single().clipMimeHint)
        assertEquals(setOf(0), emptyPartition.consumedItemIndices)
    }

    @Test
    fun clipTransportMimeTypesAndUriTextAreFilteredFromClipMimeHint() {
        val authority = "com.external.receive.transport"
        val uri = Uri.parse("content://$authority/payload")
        registerTypedProvider(authority, mapOf("payload" to "image/*"))

        fun hint(label: String, vararg types: String) =
            singleHint(clip(label, arrayOf(*types), ClipData.Item(uri)))
        assertNull(singleHint(ClipData.newRawUri("photo", uri)))
        assertEquals("image/png", hint("photo", "image/png", ClipDescription.MIMETYPE_TEXT_URILIST))
        val actual = hint("doc", ClipDescription.MIMETYPE_TEXT_INTENT, "application/pdf")
        assertEquals("application/pdf", actual)
        val plain = ClipDescription.MIMETYPE_TEXT_PLAIN
        assertNull(singleHint(clip(plain, ClipData.Item(uri.toString(), null, uri))))
        assertEquals("text/plain", hint("clip", plain))
    }

    private fun assertRejected(clip: ClipData) {
        val partition = partitionReceivedClipData(app, clip)
        assertAllTrue(partition.attachments.isEmpty(), partition.consumedItemIndices.isEmpty())
    }

    private fun singleHint(clip: ClipData): String? =
        partitionReceivedClipData(app, clip).attachments.single().clipMimeHint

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

    private fun mixedAttachments(
        uris: List<Uri>,
        label: String,
        text: String,
        mime: String,
    ): List<IncomingAttachmentSource> {
        val items = listOf(ClipData.Item(text)) + uris.map { ClipData.Item(it) }
        val clip = clip(label, arrayOf("text/plain", mime), *items.toTypedArray())
        val retainer = Any()
        val partition = partitionReceivedClipData(app, clip, retainer)
        assertEquals(uris, partition.attachments.map { it.uri })
        assertEquals((1..8).toSet(), partition.consumedItemIndices)
        assertTrue(partition.attachments.all { it.permissionRetainer === retainer })
        return partition.attachments
    }

    @Test
    fun singlePngClipReusesProviderTypeProbeThroughMetadata() = check { _, store, _ ->
        val authority = "com.external.receive.reuse.single"
        val uri = Uri.parse("content://$authority/photo.png")
        val provider = AttachmentMetadataProvider("image/png", "photo.png", 64L)
        registerStubProvider(authority, provider)
        val retainer = Any()

        val partition =
            partitionReceivedClipData(app, clip("image/png", ClipData.Item(uri)), retainer)
        provider.assertReads(types = 1, streams = 0, queries = 0)
        val source = partition.attachments.single()
        assertSame(retainer, source.permissionRetainer)
        assertEquals(ProviderMimeProbe("image/png"), source.providerMimeProbe)

        val (returnedSource, resolved) =
            store.readAttachmentMetadataSources(partition.attachments).single()
        assertEquals(source, returnedSource)
        assertEquals("image/png", resolved.attachment.contentType)
        assertEquals("photo.png", resolved.attachment.filename)
        assertEquals(64L, resolved.attachment.size)
        assertFalse(resolved.sniffStagedImage)
        provider.assertReads(types = 1, streams = 0, queries = 1)
    }

    @Test
    fun mixedMultiItemPngClipReusesProviderTypeProbesAndLeavesTextUnconsumed() =
        check { _, store, _ ->
            val authority = "com.external.receive.reuse.mixedpng"
            val provider = AttachmentMetadataProvider("image/png", null, 64L)
            registerStubProvider(authority, provider)
            val uris = (0 until 8).map { Uri.parse("content://$authority/photo-$it.png") }
            val attachments = mixedAttachments(uris, "mixed", "Review these files", "image/png")
            assertTrue(attachments.all { it.clipMimeHint == null })
            assertEquals(8, provider.getTypeCalls.get())
            assertEquals(0, provider.getStreamTypesCalls.get())

            val resolved = store.readAttachmentMetadataSources(attachments)
            assertTrue(resolved.all { it.second.attachment.contentType == "image/png" })
            val expected = (0 until 8).map { "photo-$it.png" }
            assertEquals(expected, resolved.map { it.second.attachment.filename })
            provider.assertReads(types = 8, streams = 0, queries = 8)
        }

    @Test
    fun singleAndMixedStreamableCursorClipsReuseTypeAndStreamProbes() = check { _, store, _ ->
        val singleAuthority = "com.external.receive.reuse.cursor.single"
        val singleUri = Uri.parse("content://$singleAuthority/photo")
        val singleProvider =
            AttachmentMetadataProvider(
                type = "vnd.android.cursor.item/photo",
                displayName = "42",
                size = 128L,
                streamTypes = arrayOf("image/*", "image/jpeg"),
            )
        registerStubProvider(singleAuthority, singleProvider)

        val singlePartition =
            partitionReceivedClipData(app, clip("image/png", ClipData.Item(singleUri)))
        assertEquals(1, singleProvider.getTypeCalls.get())
        assertEquals(1, singleProvider.getStreamTypesCalls.get())
        val singleResolved =
            store.readAttachmentMetadataSources(singlePartition.attachments).single().second
        val singleMeta = singleResolved.attachment
        assertEquals("image/jpeg", singleMeta.contentType)
        assertTrue(singleMeta.filename == "42.jpg" || singleMeta.filename == "42.jpeg")
        singleProvider.assertReads(types = 1, streams = 1, queries = 1)

        val mixedAuthority = "com.external.receive.reuse.cursor.mixed"
        val mixedProvider =
            AttachmentMetadataProvider(
                type = "vnd.android.cursor.item/photo",
                displayName = null,
                size = 64L,
                streamTypes = arrayOf("image/png"),
            )
        registerStubProvider(mixedAuthority, mixedProvider)
        val uris = (0 until 8).map { Uri.parse("content://$mixedAuthority/item-$it") }
        val mixed = mixedAttachments(uris, "mixed-cursor", "Cursor notes", "*/*")
        assertEquals(8, mixedProvider.getTypeCalls.get())
        assertEquals(8, mixedProvider.getStreamTypesCalls.get())

        val mixedResolved = store.readAttachmentMetadataSources(mixed)
        assertTrue(mixedResolved.all { it.second.attachment.contentType == "image/png" })
        mixedProvider.assertReads(types = 8, streams = 8, queries = 8)

        val binaryAuthority = "com.external.receive.reuse.cursor.binary"
        val binaryUri = Uri.parse("content://$binaryAuthority/payload")
        val binaryProvider =
            AttachmentMetadataProvider(
                type = "vnd.android.cursor.item/blob",
                displayName = "payload",
                size = 32L,
                streamTypes = arrayOf("application/octet-stream"),
            )
        registerStubProvider(binaryAuthority, binaryProvider)

        val binaryPartition = partitionReceivedClipData(app, clip("*/*", ClipData.Item(binaryUri)))
        val binaryResolved =
            store.readAttachmentMetadataSources(binaryPartition.attachments).single().second
        assertEquals("application/octet-stream", binaryResolved.attachment.contentType)
        assertTrue(binaryResolved.sniffStagedImage)
        binaryProvider.assertReads(types = 1, streams = 1, queries = 1)
    }

    @Test
    fun wildcardAndNullProviderTypeReuseTypeProbeAndPreserveWildcardPrecedence() =
        check { _, store, _ ->
            suspend fun resolve(
                suffix: String,
                name: String,
                providerType: String?,
                clipType: String?,
            ) = run {
                val authority = "com.external.receive.reuse.$suffix"
                val uri = Uri.parse("content://$authority/$name")
                val provider = AttachmentMetadataProvider(providerType, name, 64L)
                registerStubProvider(authority, provider)
                val incoming =
                    if (clipType == null) ClipData.newRawUri(name, uri)
                    else clip(clipType, ClipData.Item(uri))
                val partition = partitionReceivedClipData(app, incoming)
                val result =
                    store.readAttachmentMetadataSources(partition.attachments).single().second
                provider.assertReads(types = 1, streams = 1, queries = 1)
                result
            }

            val compatible = resolve("wildcard.ok", "sticker", "image/*", "image/webp")
            assertEquals("image/webp", compatible.attachment.contentType)
            assertEquals("sticker.webp", compatible.attachment.filename)
            assertFalse(compatible.sniffStagedImage)

            val mismatch = resolve("wildcard.mismatch", "capture.pdf", "image/*", "text/plain")
            assertEquals("application/octet-stream", mismatch.attachment.contentType)
            assertEquals("capture.pdf", mismatch.attachment.filename)
            assertTrue(mismatch.sniffStagedImage)

            val untyped = resolve("nulltype", "raw", null, null)
            assertEquals("application/octet-stream", untyped.attachment.contentType)
            assertTrue(untyped.sniffStagedImage)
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
    fun unprobedSourcesStillResolveProviderMetadataNormally() = check { _, store, _ ->
        val pngAuthority = "com.external.receive.unprobed.png"
        val pngUri = Uri.parse("content://$pngAuthority/photo.png")
        val pngProvider = AttachmentMetadataProvider("image/png", "photo.png", 64L)
        registerStubProvider(pngAuthority, pngProvider)

        val cursorAuthority = "com.external.receive.unprobed.cursor"
        val cursorUri = Uri.parse("content://$cursorAuthority/42")
        val cursorProvider =
            AttachmentMetadataProvider(
                type = "vnd.android.cursor.item/photo",
                displayName = "42",
                size = 64L,
                streamTypes = arrayOf("image/jpeg"),
            )
        registerStubProvider(cursorAuthority, cursorProvider)

        val incomingAttachmentSources =
            listOf(IncomingAttachmentSource(pngUri), IncomingAttachmentSource(cursorUri))
        val resolved = store.readAttachmentMetadataSources(incomingAttachmentSources)
        assertEquals("image/png", resolved[0].second.attachment.contentType)
        pngProvider.assertReads(types = 1, streams = 0, queries = 1)

        assertEquals("image/jpeg", resolved[1].second.attachment.contentType)
        cursorProvider.assertReads(types = 1, streams = 1, queries = 1)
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
