package ai.okou.android.chat

import ai.okou.android.TestOkouApplication
import ai.okou.android.artifacts.ArtifactDocumentFormat
import ai.okou.android.artifacts.artifactDocumentFormat
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
internal class ChatAttachmentMetadataTest : ChatComposerModelTestFixture() {
    private val app: TestOkouApplication
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun concreteGetTypeTakesPrecedenceOverStreamTypesClipHintAndExtension() {
        val authority = "com.external.meta.precedence"
        registerMetadataProvider(
            authority,
            type = "image/png; charset=utf-8",
            streamTypes = arrayOf("image/jpeg"),
            displayName = "photo.jpg",
            size = 42L,
        )
        val uri = Uri.parse("content://$authority/item")
        val metadata = app.contentResolver.attachmentMetadata(uri, clipMimeHint = "image/webp")
        assertEquals("image/png", metadata.contentType)
        assertEquals("photo.jpg.png", metadata.filename)
        assertEquals(42L, metadata.size)
        assertNull(metadata.failure)
    }

    @Test
    fun wildcardAndCursorTypesFallBackThroughStreamTypesClipHintAndExtension() {
        val streamAuthority = "com.external.meta.stream"
        registerMetadataProvider(
            streamAuthority,
            type = "vnd.android.cursor.item/photo",
            streamTypes = arrayOf("image/*", "image/jpeg"),
            displayName = "42",
        )
        val fromStream =
            app.contentResolver.attachmentMetadata(
                Uri.parse("content://$streamAuthority/42"),
                clipMimeHint = "image/png",
            )
        assertEquals("image/jpeg", fromStream.contentType)
        assertTrue(fromStream.filename == "42.jpg" || fromStream.filename == "42.jpeg")

        val clipAuthority = "com.external.meta.clip"
        registerMetadataProvider(
            clipAuthority,
            type = "image/*",
            streamTypes = null,
            displayName = "sticker",
        )
        val fromClip =
            app.contentResolver.attachmentMetadata(
                Uri.parse("content://$clipAuthority/sticker"),
                clipMimeHint = "image/webp",
            )
        assertEquals("image/webp", fromClip.contentType)
        assertEquals("sticker.webp", fromClip.filename)

        val extAuthority = "com.external.meta.ext"
        registerMetadataProvider(
            extAuthority,
            type = "application/octet-stream",
            streamTypes = null,
            displayName = "contract.pdf",
        )
        val fromExt =
            app.contentResolver.attachmentMetadata(Uri.parse("content://$extAuthority/contract"))
        assertEquals("application/pdf", fromExt.contentType)
        assertEquals("contract.pdf", fromExt.filename)
    }

    @Test
    fun wildcardImageDoesNotAdoptNonImageFilenameExtension() {
        val authority = "com.external.meta.wildcard"
        registerMetadataProvider(
            authority,
            type = "image/*",
            streamTypes = null,
            displayName = "capture.pdf",
        )
        val resolved =
            app.contentResolver.resolveAttachmentMetadata(
                Uri.parse("content://$authority/1"),
                clipMimeHint = "text/plain",
            )
        assertEquals("application/octet-stream", resolved.attachment.contentType)
        assertEquals("capture.pdf", resolved.attachment.filename)
        assertTrue(resolved.sniffStagedImage)

        val videoAuthority = "com.external.meta.wildcardvideo"
        registerMetadataProvider(
            videoAuthority,
            type = "video/*",
            streamTypes = null,
            displayName = "clip.txt",
        )
        val videoResolved =
            app.contentResolver.resolveAttachmentMetadata(
                Uri.parse("content://$videoAuthority/1"),
                clipMimeHint = "image/png",
            )
        assertEquals("application/octet-stream", videoResolved.attachment.contentType)
        assertEquals("clip.txt", videoResolved.attachment.filename)
        assertFalse(videoResolved.sniffStagedImage)
    }

    @Test
    fun blankDisplayNamePreservesUriLastPathSegmentFallback() {
        val nullAuthority = "com.external.meta.nullname"
        registerMetadataProvider(
            nullAuthority,
            type = null,
            streamTypes = null,
            displayName = null,
        )
        val fromNull =
            app.contentResolver.attachmentMetadata(
                Uri.parse("content://$nullAuthority/screenshot.png"),
            )
        assertEquals("screenshot.png", fromNull.filename)
        assertEquals("image/png", fromNull.contentType)

        val blankAuthority = "com.external.meta.blankname"
        registerMetadataProvider(
            blankAuthority,
            type = null,
            streamTypes = null,
            displayName = "   ",
        )
        val fromBlank =
            app.contentResolver.attachmentMetadata(
                Uri.parse("content://$blankAuthority/report.pdf"),
            )
        assertEquals("report.pdf", fromBlank.filename)
        assertEquals("application/pdf", fromBlank.contentType)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun headerSniffingOverridesMismatchedExtensionWhenProviderAndClipLackConcreteMime() {
        val authority = "com.external.meta.sniffoverride"
        registerMetadataProvider(
            authority,
            type = "image/*",
            streamTypes = null,
            displayName = "photo.jpg",
        )
        val resolved =
            app.contentResolver.resolveAttachmentMetadata(Uri.parse("content://$authority/1"))
        assertEquals("image/jpeg", resolved.attachment.contentType)
        assertTrue(resolved.sniffStagedImage)

        val pngBytes = encodeTestImage(Bitmap.CompressFormat.PNG)
        val pngFile = File(temporary.root, "mismatched-png").apply { writeBytes(pngBytes) }
        val finalizedPng =
            finalizeStagedAttachment(
                resolved.attachment,
                pngFile,
                pngBytes.size.toLong(),
                sniffStagedImage = resolved.sniffStagedImage,
            )
        assertEquals("image/png", finalizedPng.contentType)
        assertEquals("photo.jpg.png", finalizedPng.filename)

        val pdfAuthority = "com.external.meta.pdfkeep"
        registerMetadataProvider(
            pdfAuthority,
            type = "application/octet-stream",
            streamTypes = null,
            displayName = "contract.pdf",
        )
        val resolvedPdf =
            app.contentResolver.resolveAttachmentMetadata(Uri.parse("content://$pdfAuthority/1"))
        assertEquals("application/pdf", resolvedPdf.attachment.contentType)
        assertTrue(resolvedPdf.sniffStagedImage)

        val pdfFile =
            File(temporary.root, "contract").apply { writeBytes("%PDF-1.7".toByteArray()) }
        val finalizedPdf =
            finalizeStagedAttachment(
                resolvedPdf.attachment,
                pdfFile,
                pdfFile.length(),
                sniffStagedImage = resolvedPdf.sniffStagedImage,
            )
        assertEquals("application/pdf", finalizedPdf.contentType)
        assertEquals("contract.pdf", finalizedPdf.filename)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun finalizeStagedAttachmentSniffsEncodedImageBytesAndNormalizesFilename() {
        val pngBytes = encodeTestImage(Bitmap.CompressFormat.PNG)
        val jpegBytes = encodeTestImage(Bitmap.CompressFormat.JPEG)

        val pngFile = File(temporary.root, "staged-png").apply { writeBytes(pngBytes) }
        val jpegFile = File(temporary.root, "staged-jpg").apply { writeBytes(jpegBytes) }

        val pngInitial = DraftChatAttachment("k1", "42", "application/octet-stream")
        val pngFinal = finalizeStagedAttachment(pngInitial, pngFile, pngBytes.size.toLong())
        assertTrue(pngFinal.staged)
        assertEquals(pngBytes.size.toLong(), pngFinal.size)
        assertEquals("image/png", pngFinal.contentType)
        assertEquals("42.png", pngFinal.filename)

        val jpgInitial = DraftChatAttachment("k2", "clipboard", "application/octet-stream")
        val jpgFinal = finalizeStagedAttachment(jpgInitial, jpegFile, jpegBytes.size.toLong())
        assertTrue(jpgFinal.staged)
        assertEquals(jpegBytes.size.toLong(), jpgFinal.size)
        assertEquals("image/jpeg", jpgFinal.contentType)
        assertTrue(jpgFinal.filename == "clipboard.jpg" || jpgFinal.filename == "clipboard.jpeg")

        val svgBytes =
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 16 16"><rect/></svg>"""
                .toByteArray()
        val svgFile = File(temporary.root, "staged-svg").apply { writeBytes(svgBytes) }
        val svgInitial = DraftChatAttachment("k3", "vector", "application/octet-stream")
        val svgFinal = finalizeStagedAttachment(svgInitial, svgFile, svgBytes.size.toLong())
        assertEquals("image/svg+xml", svgFinal.contentType)
        assertEquals("vector.svg", svgFinal.filename)

        val htmlWithSvg =
            File(temporary.root, "page").apply {
                writeText("<!DOCTYPE html><html><body><svg></svg></body></html>")
            }
        assertNull(sniffStagedImageMimeType(htmlWithSvg))

        assertEquals("live.heics", normalizeAttachmentFilename("live", "image/heic-sequence"))
        assertEquals("stream.flv", normalizeAttachmentFilename("stream", "video/x-flv"))
        assertEquals("capture.m2ts", normalizeAttachmentFilename("capture", "video/mp2t"))
        assertEquals("capture.m2ts", normalizeAttachmentFilename("capture", "video/mp2ts"))
        assertEquals("clip.m2ts", normalizeAttachmentFilename("clip.m2ts", "video/mp2ts"))
        assertEquals("clip.mts", normalizeAttachmentFilename("clip.mts", "video/mp2ts"))
        assertEquals("voice.opus", normalizeAttachmentFilename("voice", "audio/opus"))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun corruptEmptyAndMissingPayloadsDegradeSafelyToOctetStream() {
        val corrupt = File(temporary.root, "corrupt").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val empty = File(temporary.root, "empty").apply { writeBytes(ByteArray(0)) }
        val missing = File(temporary.root, "does-not-exist")

        for (file in listOf(corrupt, empty, missing)) {
            assertNull(sniffStagedImageMimeType(file))
            val initial = DraftChatAttachment("k", "payload", "application/octet-stream")
            val finalized = finalizeStagedAttachment(initial, file, 4L)
            assertTrue(finalized.staged)
            assertEquals("application/octet-stream", finalized.contentType)
            assertEquals("payload", finalized.filename)
        }
    }

    @Test
    fun filenameNormalizationHandlesMissingExtensionsAliasesSourceCodeAndLengthCap() {
        assertEquals("attachment.png", normalizeAttachmentFilename(null, "image/png"))
        assertEquals("attachment.png", normalizeAttachmentFilename("   ", "image/png"))
        assertEquals("photo.jpg", normalizeAttachmentFilename("photo.jpg", "image/jpeg"))
        assertEquals("photo.jpeg", normalizeAttachmentFilename("photo.jpeg", "image/jpeg"))
        assertEquals("notes.txt", normalizeAttachmentFilename("notes", "text/plain"))
        assertEquals("Main.kt", normalizeAttachmentFilename("Main.kt", "text/plain"))
        assertEquals(
            "local.properties",
            normalizeAttachmentFilename("local.properties", "text/plain"),
        )
        assertEquals(".env", normalizeAttachmentFilename(".env", "text/plain"))
        assertEquals("Dockerfile", normalizeAttachmentFilename("Dockerfile", "text/plain"))
        assertEquals("Makefile", normalizeAttachmentFilename("Makefile", "text/plain"))
        assertEquals("README", normalizeAttachmentFilename("README", "text/plain"))
        assertEquals("deploy.yml", normalizeAttachmentFilename("deploy.yml", "text/yaml"))
        assertEquals("deploy.yml", normalizeAttachmentFilename("deploy.yml", "application/x-yaml"))
        assertEquals("app.mjs", normalizeAttachmentFilename("app.mjs", "text/javascript"))
        assertEquals("data.json.xml", normalizeAttachmentFilename("data.json", "text/xml"))
        assertEquals(
            "raw",
            normalizeAttachmentFilename("raw", "application/octet-stream"),
        )
        val longBase = "a".repeat(260)
        val normalizedLong = normalizeAttachmentFilename(longBase, "image/png")
        assertEquals(255, normalizedLong.length)
        assertTrue(normalizedLong.endsWith(".png"))
    }

    @Test
    fun codeAndConfigAttachmentsResolveDocumentMimeWithoutMisclassifyingTypeScriptAsVideo() {
        val tsAuthority = "com.external.meta.typescript"
        registerMetadataProvider(
            tsAuthority,
            type = "application/octet-stream",
            streamTypes = null,
            displayName = "app.ts",
            size = 64L,
        )
        val tsMeta = app.contentResolver.attachmentMetadata(Uri.parse("content://$tsAuthority/1"))
        assertEquals("text/plain", tsMeta.contentType)
        assertEquals("app.ts", tsMeta.filename)
        assertEquals(
            LocalFilePreviewKind.Document,
            localFilePreviewKind(tsMeta.contentType, tsMeta.filename),
        )
        assertEquals(
            ArtifactDocumentFormat.Code("ts"),
            artifactDocumentFormat(tsMeta.contentType, tsMeta.filename),
        )

        val videoTsAuthority = "com.external.meta.mpegts"
        registerMetadataProvider(
            videoTsAuthority,
            type = "video/mp2ts",
            streamTypes = null,
            displayName = "clip.ts",
            size = 1024L,
        )
        val videoTsMeta =
            app.contentResolver.attachmentMetadata(Uri.parse("content://$videoTsAuthority/1"))
        assertEquals("video/mp2ts", videoTsMeta.contentType)
        assertEquals("clip.ts", videoTsMeta.filename)
        assertEquals(
            LocalFilePreviewKind.Video,
            localFilePreviewKind(videoTsMeta.contentType, videoTsMeta.filename),
        )

        val configCases =
            listOf(
                Triple("Dockerfile", "text/plain", ArtifactDocumentFormat.Code("dockerfile")),
                Triple(
                    "Makefile",
                    "application/octet-stream",
                    ArtifactDocumentFormat.Code("makefile"),
                ),
                Triple(".env", "text/plain", ArtifactDocumentFormat.Code("env")),
                Triple("local.properties", "text/plain", ArtifactDocumentFormat.Code("properties")),
                Triple(
                    "deploy.yml",
                    "application/octet-stream",
                    ArtifactDocumentFormat.Code("yaml"),
                ),
            )
        configCases.forEachIndexed { index, (name, providerType, expectedFormat) ->
            val authority = "com.external.meta.config$index"
            registerMetadataProvider(
                authority,
                type = providerType,
                streamTypes = null,
                displayName = name,
                size = 64L,
            )
            val meta = app.contentResolver.attachmentMetadata(Uri.parse("content://$authority/1"))
            assertEquals(name, meta.filename)
            assertEquals(
                LocalFilePreviewKind.Document,
                localFilePreviewKind(meta.contentType, meta.filename),
            )
            assertEquals(expectedFormat, artifactDocumentFormat(meta.contentType, meta.filename))
        }
    }

    @Test
    fun unreadableProviderMetadataMarksSourceUnavailable() {
        val authority = "com.external.meta.denied"
        ShadowContentResolver.registerProviderInternal(
            authority,
            object : ContentProvider() {
                override fun onCreate() = true

                override fun query(
                    uri: Uri,
                    projection: Array<out String>?,
                    selection: String?,
                    selectionArgs: Array<out String>?,
                    sortOrder: String?,
                ): Cursor? = throw SecurityException("Denied")

                override fun getType(uri: Uri): String? = throw SecurityException("Denied")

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
            },
        )
        val metadata = app.contentResolver.attachmentMetadata(Uri.parse("content://$authority/x"))
        assertEquals(AttachmentFailure.SourceUnavailable, metadata.failure)
    }

    @Test
    fun immediateStagingCompletesWhileBothNetworkUploadSlotsAreBlocked() =
        check { service, store, model ->
            service.enableAttachments()
            val blockedUploads = MutableStateFlow(0)
            val releaseUploads = CompletableDeferred<Unit>()
            val delegate = checkNotNull(service.attachmentService)
            service.attachmentService =
                object : ChatAttachmentService by delegate {
                    override suspend fun uploadChatAttachment(
                        file: File,
                        attachment: DraftChatAttachment,
                        progress: (Long) -> Unit,
                    ): ChatAttachmentReference {
                        if (attachment.filename != "third.txt") {
                            blockedUploads.update { it + 1 }
                            releaseUploads.await()
                        }
                        return delegate.uploadChatAttachment(file, attachment, progress)
                    }
                }

            val first = Uri.parse("content://com.external.slots/first.txt")
            val second = Uri.parse("content://com.external.slots/second.txt")
            val third = Uri.parse("content://com.external.slots/third.txt")
            val thirdReadFinished = CompletableDeferred<Unit>()
            val thirdPayload = "staged-while-slots-busy".toByteArray()
            val resolver = shadowOf(store.contentResolver)
            resolver.registerInputStream(first, "one".byteInputStream())
            resolver.registerInputStream(second, "two".byteInputStream())
            resolver.registerInputStream(
                third,
                object : InputStream() {
                    private var offset = 0

                    override fun read(): Int {
                        if (offset < thirdPayload.size)
                            return thirdPayload[offset++].toInt() and 0xff
                        thirdReadFinished.complete(Unit)
                        return -1
                    }
                },
            )

            try {
                val composer = model(false, identity)
                composer.open(ComposerTarget())
                advanceUntilIdle()

                composer.addAttachments("new:", "new:", listOf(first, second))
                blockedUploads.first { it == 2 }

                composer.addAttachmentSources(
                    "new:",
                    "new:",
                    listOf(IncomingAttachmentSource(third, clipMimeHint = "text/plain")),
                )
                thirdReadFinished.await()

                val stagedState =
                    composer.uiState.first { state ->
                        val item =
                            state.attachments(ComposerTarget()).firstOrNull {
                                it.filename == "third.txt"
                            }
                        item?.staged == true
                    }
                val thirdAttachment =
                    stagedState.attachments(ComposerTarget()).first { it.filename == "third.txt" }
                assertTrue(thirdAttachment.staged)
                assertEquals(thirdPayload.size.toLong(), thirdAttachment.size)
                assertNull(thirdAttachment.reference)
                assertEquals(
                    "staged-while-slots-busy",
                    composer.attachmentFile(thirdAttachment.key).readText(),
                )
            } finally {
                releaseUploads.complete(Unit)
            }
        }

    @Test
    fun pastedAttachmentDuringWorkspacePreparingStagesLocallyAndAutoUploadsOnReady() =
        check { service, store, _ ->
            service.enableAttachments()
            val uploaded = mutableListOf<String>()
            val delegate = checkNotNull(service.attachmentService)
            service.attachmentService =
                object : ChatAttachmentService by delegate {
                    override suspend fun uploadChatAttachment(
                        file: File,
                        attachment: DraftChatAttachment,
                        progress: (Long) -> Unit,
                    ): ChatAttachmentReference {
                        uploaded += attachment.filename
                        return delegate.uploadChatAttachment(file, attachment, progress)
                    }
                }
            val uri = Uri.parse("content://com.external.paste/pasted.png")
            shadowOf(store.contentResolver)
                .registerInputStream(uri, "pasted-bytes".toByteArray().inputStream())

            val preparingOwner = ViewModelStore()
            val readyOwner = ViewModelStore()
            try {
                val preparingComposer =
                    ViewModelProvider(
                        preparingOwner,
                        viewModelFactory {
                            initializer {
                                ChatComposerModel(null, store, identity, { true }, {}, {})
                            }
                        },
                    )[ChatComposerModel::class.java]
                preparingComposer.open(ComposerTarget())
                assertTrue(preparingComposer.canStageAttachments)

                preparingComposer.addAttachmentSources(
                    "new:",
                    "new:",
                    listOf(IncomingAttachmentSource(uri, clipMimeHint = "image/png")),
                )
                val staged =
                    preparingComposer.uiState
                        .first { it.attachments(ComposerTarget()).singleOrNull()?.staged == true }
                        .attachments(ComposerTarget())
                        .single()
                assertEquals("pasted.png", staged.filename)
                assertEquals("image/png", staged.contentType)
                assertNull(staged.reference)
                assertTrue(preparingComposer.attachmentFile(staged.key).isFile)
                assertTrue(uploaded.isEmpty())

                val readyComposer =
                    ViewModelProvider(
                        readyOwner,
                        viewModelFactory {
                            initializer {
                                ChatComposerModel(service, store, identity, { true }, {}, {})
                            }
                        },
                    )[ChatComposerModel::class.java]
                readyComposer.open(ComposerTarget())
                val finished =
                    readyComposer.uiState
                        .first {
                            it.attachments(ComposerTarget()).singleOrNull()?.reference != null
                        }
                        .attachments(ComposerTarget())
                        .single()
                advanceUntilIdle()

                assertNotNull(finished.reference)
                assertNull(finished.failure)
                assertEquals(listOf("pasted.png"), uploaded)
            } finally {
                readyOwner.clear()
                preparingOwner.clear()
            }
        }

    @Test
    fun connectedWorkspaceWithoutAttachmentServiceRejectsStaging() = check { _, store, model ->
        val composer = model(false, identity)
        composer.open(ComposerTarget())
        advanceUntilIdle()

        assertFalse(composer.canStageAttachments)
        val uri = Uri.parse("content://com.external.disabled/file.pdf")
        shadowOf(store.contentResolver).registerInputStream(uri, "pdf".byteInputStream())
        composer.addAttachmentSources("new:", "new:", listOf(IncomingAttachmentSource(uri)))
        advanceUntilIdle()

        assertTrue(composer.uiState.value.attachments(ComposerTarget()).isEmpty())
    }

    private fun encodeTestImage(format: Bitmap.CompressFormat): ByteArray {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use { out ->
                assertTrue(bitmap.compress(format, 90, out))
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun registerMetadataProvider(
        authority: String,
        type: String?,
        streamTypes: Array<String>?,
        displayName: String?,
        size: Long? = null,
    ) {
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
                        .apply { addRow(arrayOf<Any?>(displayName, size)) }

                override fun getType(uri: Uri): String? = type

                override fun getStreamTypes(uri: Uri, mimeTypeFilter: String): Array<String>? =
                    streamTypes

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
    }
}
