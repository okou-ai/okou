package ai.okou.android.chat

import ai.okou.android.TestOkouApplication
import ai.okou.android.api.MaxChatAttachmentBytes
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.CreateThreadRequest
import android.content.ClipData
import android.content.ClipDescription
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Process
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
internal class ChatComposerShareTest : ChatComposerModelTestFixture() {
    @Test
    fun emptyDraftPopulatesSharedTextAndResetsStaleDestination() = check { service, _, model ->
        val composer = model(false, identity)
        composer.open(ComposerTarget())
        advanceUntilIdle()
        composer.selectDestination(ComposerTarget(), DraftSendDestination(projectId = "proj-1"))
        advanceUntilIdle()

        composer.receiveShare("Check this article\nhttps://example.com", emptyList())
        advanceUntilIdle()

        val state = composer.uiState.value
        assertEquals("Check this article\nhttps://example.com", state.entry(ComposerTarget()).text)
        assertNull(state.entry(ComposerTarget()).sendDestination)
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

            val composer = model(false, identity)
            composer.open(ComposerTarget())
            advanceUntilIdle()
            composer.selectDestination(ComposerTarget(), DraftSendDestination(projectId = "proj-1"))
            composer.edit(ComposerTarget(), "Existing note")
            composer.addAttachments("new:", "new:", listOf(first))
            composer.uiState.first {
                it.attachments(ComposerTarget()).singleOrNull()?.reference != null
            }

            composer.receiveShare("Shared context", listOf(second))
            val state =
                composer.uiState.first {
                    val attachments = it.attachments(ComposerTarget())
                    attachments.size == 2 &&
                        attachments.all { attachment -> attachment.reference != null }
                }
            val entry = state.entry(ComposerTarget())
            assertEquals("Existing note\n\nShared context", entry.text)
            assertEquals("proj-1", entry.sendDestination?.projectId)
            val attachments = state.attachments(ComposerTarget())
            assertEquals(2, attachments.size)
            assertEquals(listOf("existing.txt", "shared.txt"), attachments.map { it.filename })
            assertTrue(attachments.all { it.reference != null })
        }

    @Test
    fun coldStartDraftComposerStagesLocallyAndAutoUploadsWhenReadyAttaches() =
        check { service, store, _ ->
            val uploaded = mutableListOf<String>()
            service.enableAttachments { uploaded += it.filename }
            val uri = Uri.parse("content://com.external.gallery/cold.png")
            shadowOf(store.contentResolver).registerInputStream(uri, ByteArray(128).inputStream())

            val startupOwner = ViewModelStore()
            val readyOwner = ViewModelStore()
            try {
                val draftComposer = createComposer(startupOwner, null, store)

                draftComposer.receiveShare("Cold start share", listOf(uri))
                val stagedState =
                    draftComposer.uiState.first {
                        it.attachments(ComposerTarget()).singleOrNull()?.staged == true
                    }
                assertEquals("Cold start share", stagedState.entry(ComposerTarget()).text)
                val staged = stagedState.attachments(ComposerTarget()).single()
                assertTrue(staged.staged)
                assertNull(staged.reference)
                assertNull(staged.failure)
                assertTrue(draftComposer.attachmentFile(staged.key).isFile)
                assertTrue(uploaded.isEmpty())

                val readyComposer = createComposer(readyOwner, service, store)
                readyComposer.open(ComposerTarget())
                val uploadedState =
                    readyComposer.uiState.first {
                        it.attachments(ComposerTarget()).singleOrNull()?.reference != null &&
                            service.drafts[ServerDraftTarget()]?.editableContent()?.text ==
                                "Cold start share"
                    }
                advanceUntilIdle()

                val uploadedAttachment = uploadedState.attachments(ComposerTarget()).single()
                assertNotNull(uploadedAttachment.reference)
                assertNull(uploadedAttachment.failure)
                assertEquals(listOf("cold.png"), uploaded)
                assertEquals(
                    "Cold start share",
                    service.drafts[ServerDraftTarget()]?.editableContent()?.text,
                )
            } finally {
                readyOwner.clear()
                startupOwner.clear()
            }
        }

    @Test
    fun lateRemoteDraftReadDoesNotOverwriteSharedDraft() = check { service, _, model ->
        val remoteReadGate = CompletableDeferred<Unit>()
        service.draftRead = {
            remoteReadGate.await()
            plainDraftDocument("Stale remote draft")
        }
        val composer = model(false, identity)
        composer.open(ComposerTarget())
        runCurrent()

        composer.receiveShare("Fresh local share", emptyList())
        advanceUntilIdle()
        remoteReadGate.complete(Unit)
        advanceUntilIdle()

        assertEquals("Fresh local share", composer.uiState.value.entry(ComposerTarget()).text)
        assertEquals("Fresh local share", service.drafts[ServerDraftTarget()]?.plainText())
    }

    @Test
    fun oversizedAndUnreadableExternalUrisSurfaceStandardInlineFailures() =
        check { service, store, model ->
            service.enableAttachments()
            val unreadable = Uri.parse("content://com.external.missing/gone.pdf")
            shadowOf(store.contentResolver)
                .registerInputStream(
                    unreadable,
                    object : InputStream() {
                        override fun read(): Int = throw IOException("The file is unreadable")
                    },
                )
            val oversized = Uri.parse("content://com.external.big/video.mp4")
            ShadowContentResolver.registerProviderInternal(
                "com.external.big",
                object : StubContentProvider() {
                    override fun query(
                        uri: Uri,
                        projection: Array<out String>?,
                        selection: String?,
                        selectionArgs: Array<out String>?,
                        sortOrder: String?,
                    ): Cursor =
                        MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
                            .apply {
                                addRow(arrayOf<Any>("video.mp4", MaxChatAttachmentBytes + 1))
                            }

                    override fun getType(uri: Uri) = "video/mp4"
                },
            )

            val composer = model(false, identity)
            composer.open(ComposerTarget())
            advanceUntilIdle()
            composer.receiveShare("", listOf(oversized, unreadable))
            val failedState =
                composer.uiState.first {
                    val items = it.attachments(ComposerTarget())
                    items.size == 2 && items.all { item -> item.failure != null }
                }
            advanceUntilIdle()

            val attachments = failedState.attachments(ComposerTarget())
            assertEquals(2, attachments.size)
            assertEquals(AttachmentFailure.TooLarge, attachments[0].failure)
            assertEquals(AttachmentFailure.SourceUnavailable, attachments[1].failure)
            assertFalse(failedState.canSend(ComposerTarget()))
        }

    @Test
    fun clearsStaleCreatedThreadIdBeforeApplyingShare() = check { service, _, model ->
        val composer = model(false, identity)
        composer.open(ComposerTarget())
        advanceUntilIdle()

        composer.edit(ComposerTarget(), "First chat")
        advanceUntilIdle()
        composer.send(ComposerTarget())
        advanceUntilIdle()
        val createdThreadId =
            checkNotNull(composer.uiState.value.entry(ComposerTarget()).createdThreadId)

        composer.receiveShare("Second shared chat", emptyList())
        advanceUntilIdle()

        val state = composer.uiState.value
        assertNull(state.entry(ComposerTarget()).createdThreadId)
        assertEquals("Second shared chat", state.entry(ComposerTarget()).text)
        assertEquals("", state.entry(ComposerTarget(threadId = createdThreadId)).text)
    }

    @Test
    fun ignoresShareWhenFirstSendIsInFlight() {
        for (target in listOf(ComposerTarget(), ComposerTarget(projectId = "proj-1"))) {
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
                val composer = model(false, identity)
                composer.open(target)
                advanceUntilIdle()
                composer.edit(target, "First prompt")
                advanceUntilIdle()
                composer.send(target)
                runCurrent()

                assertFalse(composer.uiState.value.canReceiveShare)
                composer.receiveShare("Should wait", emptyList())
                runCurrent()
                assertEquals("", composer.uiState.value.entry(ComposerTarget()).text)

                sendGate.complete(Unit)
                advanceUntilIdle()
                val createdId = checkNotNull(composer.uiState.value.entry(target).createdThreadId)
                assertEquals(
                    "",
                    composer.uiState.value.entry(ComposerTarget(threadId = createdId)).text,
                )
                assertTrue(composer.uiState.value.canReceiveShare)

                if (target.projectId != null) {
                    composer.receiveShare("After project send", emptyList())
                    advanceUntilIdle()
                    assertEquals(
                        "After project send",
                        composer.uiState.value.entry(ComposerTarget()).text,
                    )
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
                startupOwner.clear()
                advanceUntilIdle()
                assertTrue(enteredRead.await(5, TimeUnit.SECONDS))

                val readyComposer = createComposer(readyOwner, service, store)
                readyComposer.open(ComposerTarget())
                releaseRead.countDown()

                val uploadedState =
                    readyComposer.uiState.first {
                        it.attachments(ComposerTarget()).singleOrNull()?.reference != null &&
                            service.drafts[ServerDraftTarget()]?.editableContent()?.text ==
                                "Retained across retirement"
                    }
                advanceUntilIdle()
                val uploaded = uploadedState.attachments(ComposerTarget()).single()
                assertNotNull(uploaded.reference)
                assertNull(uploaded.failure)
                assertEquals(payload.size.toLong(), uploaded.size)
            } finally {
                releaseRead.countDown()
                readyOwner.clear()
                startupOwner.clear()
            }
        }

    private val app: TestOkouApplication
        get() = ApplicationProvider.getApplicationContext()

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
            assertEquals(1, partition.attachments.size)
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
        val partition =
            partitionReceivedClipData(
                app,
                clip("image/png", ClipData.Item(image.toString(), null, image)),
            )
        assertEquals(listOf(image), partition.attachments.map { it.uri })
        assertEquals(setOf(0), partition.consumedItemIndices)

        val emptyTextPartition =
            partitionReceivedClipData(app, clip("image/png", ClipData.Item("", null, image)))
        assertEquals(listOf(image), emptyTextPartition.attachments.map { it.uri })
        assertEquals(setOf(0), emptyTextPartition.consumedItemIndices)
    }

    @Test
    fun plainTextAndWebUrlsAreLeftUntouched() {
        val plain = ClipData.newPlainText("text", "Just plain text")
        val httpsUri =
            clip(
                ClipDescription.MIMETYPE_TEXT_URILIST,
                ClipData.Item(Uri.parse("https://example.com/report.pdf")),
            )
        val httpUri =
            clip(
                ClipDescription.MIMETYPE_TEXT_URILIST,
                ClipData.Item(Uri.parse("http://example.com/image.png")),
            )

        for (clip in listOf(plain, httpsUri, httpUri)) assertRejected(clip)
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
        ShadowContentResolver.registerProviderInternal(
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
        registerProvider(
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

        assertNull(singleHint(ClipData.newRawUri("photo", uri)))
        assertEquals(
            "image/png",
            singleHint(
                clip(
                    "photo",
                    arrayOf("image/png", ClipDescription.MIMETYPE_TEXT_URILIST),
                    ClipData.Item(uri),
                ),
            ),
        )
        assertEquals(
            "application/pdf",
            singleHint(
                clip(
                    "doc",
                    arrayOf(ClipDescription.MIMETYPE_TEXT_INTENT, "application/pdf"),
                    ClipData.Item(uri),
                ),
            ),
        )
        assertNull(
            singleHint(
                clip(ClipDescription.MIMETYPE_TEXT_PLAIN, ClipData.Item(uri.toString(), null, uri)),
            ),
        )
        assertEquals(
            "text/plain",
            singleHint(clip(ClipDescription.MIMETYPE_TEXT_PLAIN, ClipData.Item(uri))),
        )
    }

    private fun clip(
        label: String,
        mimeTypes: Array<String>,
        vararg items: ClipData.Item,
    ): ClipData =
        ClipData(ClipDescription(label, mimeTypes), items.first()).apply {
            for (index in 1 until items.size) addItem(items[index])
        }

    private fun clip(mime: String, vararg items: ClipData.Item): ClipData =
        clip("clip", arrayOf(mime), *items)

    private fun assertRejected(clip: ClipData) {
        val partition = partitionReceivedClipData(app, clip)
        assertTrue(partition.attachments.isEmpty())
        assertTrue(partition.consumedItemIndices.isEmpty())
    }

    private fun singleHint(clip: ClipData): String? =
        partitionReceivedClipData(app, clip).attachments.single().clipMimeHint

    private fun registerTypedProvider(authority: String, types: Map<String, String>) {
        registerProvider(
            authority,
            object : StubContentProvider() {
                override fun getType(uri: Uri): String? = types[uri.lastPathSegment]
            },
        )
    }

    private fun registerProvider(authority: String, provider: ContentProvider) {
        provider.attachInfo(app, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
    }
}

internal open class StubContentProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ) = 0
}
