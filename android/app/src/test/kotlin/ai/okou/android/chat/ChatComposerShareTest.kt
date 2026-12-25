package ai.okou.android.chat

import ai.okou.android.api.MaxChatAttachmentBytes
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.CreateThreadRequest
import ai.okou.android.chat.ComposerTarget as Target
import ai.okou.android.runStep
import ai.okou.android.settleAfter
import android.content.ClipData
import android.content.ClipDescription
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Process
import androidx.lifecycle.ViewModelStore
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
            composer.uiState.first {
                it.attachments(Target()).singleOrNull()?.reference != null
            }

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
            assertEquals(2, attachments.size)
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
            registerStubProvider(
                "com.external.big",
                AttachmentMetadataProvider("video/mp4", "video.mp4", MaxChatAttachmentBytes + 1),
            )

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
                    checkNotNull(
                        service.create(
                            CreateThreadRequest(
                                clientThreadId = request.clientThreadId,
                                eventId = request.chatThreadEventId,
                                projectId = target.projectId,
                            ),
                        ),
                    )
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
    fun mixedMultiItemClipAttachesFilesAndLeavesTextItemUnconsumed() {
        val authority = "com.external.receive.mixed"
        val image = Uri.parse("content://$authority/chart.png")
        val pdf = Uri.parse("content://$authority/notes.pdf")
        registerTypedProvider(
            authority,
            mapOf("chart.png" to "image/png", "notes.pdf" to "application/pdf"),
        )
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
        assertEquals(setOf(1, 2), partition.consumedItemIndices)
        assertNull(partition.attachments.first().clipMimeHint)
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
            assertRejected(
                clip(ClipDescription.MIMETYPE_TEXT_URILIST, ClipData.Item(Uri.parse(url))),
            )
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
        assertEquals(
            "image/png",
            singleHint(
                clip(
                    "mixed",
                    arrayOf("text/plain", "image/png"),
                    ClipData.Item("Caption"),
                    ClipData.Item(uri),
                ),
            ),
        )
        assertNull(
            singleHint(
                clip("conflict", arrayOf("image/png", "application/pdf"), ClipData.Item(uri)),
            ),
        )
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

        val multiPartition =
            partitionReceivedClipData(
                app,
                clip("image/png", ClipData.Item(first), ClipData.Item(second)),
            )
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
        assertTrue(partition.attachments.isEmpty())
        assertTrue(partition.consumedItemIndices.isEmpty())
    }

    private fun singleHint(clip: ClipData): String? =
        partitionReceivedClipData(app, clip).attachments.single().clipMimeHint

    private fun registerTypedProvider(authority: String, types: Map<String, String>) {
        registerStubProvider(
            authority,
            object : StubContentProvider() {
                override fun getType(uri: Uri): String? = types[uri.lastPathSegment]
            },
        )
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@Config(qualifiers = "en-rUS")
internal class ChatComposerReceiveContentProbeReuseTest : ChatComposerModelTestFixture() {
    @Test
    fun singlePngClipReusesProviderTypeProbeThroughMetadata() = check { _, store, _ ->
        val authority = "com.external.receive.reuse.single"
        val uri = Uri.parse("content://$authority/photo.png")
        val provider = AttachmentMetadataProvider("image/png", "photo.png", 64L)
        registerStubProvider(authority, provider)
        val retainer = Any()

        val partition =
            partitionReceivedClipData(app, clip("image/png", ClipData.Item(uri)), retainer)
        assertEquals(1, provider.getTypeCalls.get())
        assertEquals(0, provider.getStreamTypesCalls.get())
        assertEquals(0, provider.queryCalls.get())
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
        assertEquals(1, provider.getTypeCalls.get())
        assertEquals(0, provider.getStreamTypesCalls.get())
        assertEquals(1, provider.queryCalls.get())
    }

    @Test
    fun mixedMultiItemPngClipReusesProviderTypeProbesAndLeavesTextUnconsumed() =
        check { _, store, _ ->
            val authority = "com.external.receive.reuse.mixedpng"
            val provider = AttachmentMetadataProvider("image/png", null, 64L)
            registerStubProvider(authority, provider)
            val uris = (0 until 8).map { Uri.parse("content://$authority/photo-$it.png") }
            val items =
                (listOf(ClipData.Item("Review these files")) + uris.map { ClipData.Item(it) })
                    .toTypedArray()
            val retainer = Any()

            val partition =
                partitionReceivedClipData(
                    app,
                    clip("mixed", arrayOf("text/plain", "image/png"), *items),
                    retainer,
                )
            assertEquals(uris, partition.attachments.map { it.uri })
            assertEquals((1..8).toSet(), partition.consumedItemIndices)
            assertTrue(partition.attachments.all { it.clipMimeHint == null })
            assertTrue(partition.attachments.all { it.permissionRetainer === retainer })
            assertEquals(8, provider.getTypeCalls.get())
            assertEquals(0, provider.getStreamTypesCalls.get())

            val resolved = store.readAttachmentMetadataSources(partition.attachments)
            assertEquals(8, resolved.size)
            assertTrue(resolved.all { it.second.attachment.contentType == "image/png" })
            assertEquals(
                (0 until 8).map { "photo-$it.png" },
                resolved.map { it.second.attachment.filename },
            )
            assertEquals(8, provider.getTypeCalls.get())
            assertEquals(0, provider.getStreamTypesCalls.get())
            assertEquals(8, provider.queryCalls.get())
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
        assertEquals(1, singleProvider.getTypeCalls.get())
        assertEquals(1, singleProvider.getStreamTypesCalls.get())
        assertEquals(1, singleProvider.queryCalls.get())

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
        val items =
            (listOf(ClipData.Item("Cursor notes")) + uris.map { ClipData.Item(it) }).toTypedArray()
        val retainer = Any()

        val mixedPartition =
            partitionReceivedClipData(
                app,
                clip("mixed-cursor", arrayOf("text/plain", "*/*"), *items),
                retainer,
            )
        assertEquals(uris, mixedPartition.attachments.map { it.uri })
        assertEquals((1..8).toSet(), mixedPartition.consumedItemIndices)
        assertTrue(mixedPartition.attachments.all { it.permissionRetainer === retainer })
        assertEquals(8, mixedProvider.getTypeCalls.get())
        assertEquals(8, mixedProvider.getStreamTypesCalls.get())

        val mixedResolved = store.readAttachmentMetadataSources(mixedPartition.attachments)
        assertTrue(mixedResolved.all { it.second.attachment.contentType == "image/png" })
        assertEquals(8, mixedProvider.getTypeCalls.get())
        assertEquals(8, mixedProvider.getStreamTypesCalls.get())
        assertEquals(8, mixedProvider.queryCalls.get())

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
        assertEquals(1, binaryProvider.getTypeCalls.get())
        assertEquals(1, binaryProvider.getStreamTypesCalls.get())
        assertEquals(1, binaryProvider.queryCalls.get())
    }

    @Test
    fun wildcardAndNullProviderTypeReuseTypeProbeAndPreserveWildcardPrecedence() =
        check { _, store, _ ->
            val compatAuthority = "com.external.receive.reuse.wildcard.ok"
            val compatUri = Uri.parse("content://$compatAuthority/sticker")
            val compatProvider = AttachmentMetadataProvider("image/*", "sticker", 64L)
            registerStubProvider(compatAuthority, compatProvider)
            val compatPartition =
                partitionReceivedClipData(app, clip("image/webp", ClipData.Item(compatUri)))
            val compatResolved =
                store.readAttachmentMetadataSources(compatPartition.attachments).single().second
            assertEquals("image/webp", compatResolved.attachment.contentType)
            assertEquals("sticker.webp", compatResolved.attachment.filename)
            assertFalse(compatResolved.sniffStagedImage)
            assertEquals(1, compatProvider.getTypeCalls.get())
            assertEquals(1, compatProvider.getStreamTypesCalls.get())
            assertEquals(1, compatProvider.queryCalls.get())

            val mismatchAuthority = "com.external.receive.reuse.wildcard.mismatch"
            val mismatchUri = Uri.parse("content://$mismatchAuthority/capture.pdf")
            val mismatchProvider = AttachmentMetadataProvider("image/*", "capture.pdf", 64L)
            registerStubProvider(mismatchAuthority, mismatchProvider)
            val mismatchPartition =
                partitionReceivedClipData(app, clip("text/plain", ClipData.Item(mismatchUri)))
            val mismatchResolved =
                store.readAttachmentMetadataSources(mismatchPartition.attachments).single().second
            assertEquals("application/octet-stream", mismatchResolved.attachment.contentType)
            assertEquals("capture.pdf", mismatchResolved.attachment.filename)
            assertTrue(mismatchResolved.sniffStagedImage)
            assertEquals(1, mismatchProvider.getTypeCalls.get())
            assertEquals(1, mismatchProvider.getStreamTypesCalls.get())
            assertEquals(1, mismatchProvider.queryCalls.get())

            val nullAuthority = "com.external.receive.reuse.nulltype"
            val nullUri = Uri.parse("content://$nullAuthority/raw")
            val nullProvider = AttachmentMetadataProvider(null, "raw", 64L)
            registerStubProvider(nullAuthority, nullProvider)
            val nullPartition = partitionReceivedClipData(app, ClipData.newRawUri("raw", nullUri))
            val nullResolved =
                store.readAttachmentMetadataSources(nullPartition.attachments).single().second
            assertEquals("application/octet-stream", nullResolved.attachment.contentType)
            assertTrue(nullResolved.sniffStagedImage)
            assertEquals(1, nullProvider.getTypeCalls.get())
            assertEquals(1, nullProvider.getStreamTypesCalls.get())
            assertEquals(1, nullProvider.queryCalls.get())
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
        assertEquals(1, provider.getTypeCalls.get())
        assertEquals(0, provider.getStreamTypesCalls.get())
        assertEquals(1, provider.queryCalls.get())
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

        val resolved =
            store.readAttachmentMetadataSources(
                listOf(IncomingAttachmentSource(pngUri), IncomingAttachmentSource(cursorUri)),
            )
        assertEquals("image/png", resolved[0].second.attachment.contentType)
        assertEquals(1, pngProvider.getTypeCalls.get())
        assertEquals(0, pngProvider.getStreamTypesCalls.get())
        assertEquals(1, pngProvider.queryCalls.get())

        assertEquals("image/jpeg", resolved[1].second.attachment.contentType)
        assertEquals(1, cursorProvider.getTypeCalls.get())
        assertEquals(1, cursorProvider.getStreamTypesCalls.get())
        assertEquals(1, cursorProvider.queryCalls.get())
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
            assertEquals(1, provider.getTypeCalls.get())
            assertEquals(0, provider.getStreamTypesCalls.get())
            assertEquals(1, provider.queryCalls.get())
        }
}

private fun clip(label: String, mimeTypes: Array<String>, vararg items: ClipData.Item): ClipData =
    ClipData(ClipDescription(label, mimeTypes), items.first()).apply {
        for (index in 1 until items.size) addItem(items[index])
    }

private fun clip(mime: String, vararg items: ClipData.Item): ClipData =
    clip("clip", arrayOf(mime), *items)
