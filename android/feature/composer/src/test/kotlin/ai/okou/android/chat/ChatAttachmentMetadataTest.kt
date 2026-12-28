package ai.okou.android.chat

import ai.okou.android.artifacts.ArtifactDocumentFormat
import ai.okou.android.artifacts.artifactDocumentFormat
import ai.okou.android.completeOnExit
import ai.okou.android.share.rejectedPickerUris
import android.graphics.Bitmap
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
    private fun DraftChatAttachment.assertMetadata(type: String, name: String) {
        assertEquals(type, contentType)
        assertEquals(name, filename)
    }

    @Test
    fun concreteGetTypeTakesPrecedenceOverStreamTypesClipHintAndExtension() {
        val metadata =
            meta(
                "precedence",
                type = "image/png; charset=utf-8",
                streamTypes = arrayOf("image/jpeg"),
                displayName = "photo.jpg",
                size = 42L,
                path = "item",
                clipMimeHint = "image/webp",
            )
        metadata.assertMetadata("image/png", "photo.jpg.png")
        assertEquals(42L, metadata.size)
        assertNull(metadata.failure)
    }

    @Test
    fun wildcardAndCursorTypesFallBackThroughStreamTypesClipHintAndExtension() {
        val fromStream =
            meta(
                "stream",
                type = "vnd.android.cursor.item/photo",
                streamTypes = arrayOf("image/*", "image/jpeg"),
                displayName = "42",
                path = "42",
                clipMimeHint = "image/png",
            )
        assertEquals("image/jpeg", fromStream.contentType)
        assertTrue(fromStream.filename == "42.jpg" || fromStream.filename == "42.jpeg")

        val fromClip =
            meta(
                "clip",
                type = "image/*",
                displayName = "sticker",
                path = "sticker",
                clipMimeHint = "image/webp",
            )
        fromClip.assertMetadata("image/webp", "sticker.webp")

        val fromExt =
            meta("ext", "application/octet-stream", displayName = "contract.pdf", path = "contract")
        fromExt.assertMetadata("application/pdf", "contract.pdf")
    }

    @Test
    fun wildcardImageDoesNotAdoptNonImageFilenameExtension() {
        val resolved = resolvedMeta("wildcard", "image/*", "capture.pdf", "text/plain")
        resolved.attachment.assertMetadata("application/octet-stream", "capture.pdf")
        assertTrue(resolved.sniffStagedImage)

        val videoResolved = resolvedMeta("wildcardvideo", "video/*", "clip.txt", "image/png")
        videoResolved.attachment.assertMetadata("application/octet-stream", "clip.txt")
        assertFalse(videoResolved.sniffStagedImage)
    }

    @Test
    fun blankDisplayNamePreservesUriLastPathSegmentFallback() {
        meta("nullname", path = "screenshot.png").assertMetadata("image/png", "screenshot.png")
        meta("blankname", displayName = "   ", path = "report.pdf")
            .assertMetadata("application/pdf", "report.pdf")
    }

    private fun stage(
        initial: DraftChatAttachment,
        bytes: ByteArray,
        sniff: Boolean = false,
    ): DraftChatAttachment {
        val file = temporary.newFile().apply { writeBytes(bytes) }
        val size = bytes.size.toLong()
        return finalizeStagedAttachment(initial, file, size, sniff).also {
            assertTrue(it.staged)
            assertEquals(size, it.size)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun headerSniffingOverridesMismatchedExtensionWhenProviderAndClipLackConcreteMime() {
        val resolved = resolvedMeta("sniffoverride", "image/*", "photo.jpg")
        assertEquals("image/jpeg", resolved.attachment.contentType)
        assertTrue(resolved.sniffStagedImage)

        stage(
                resolved.attachment,
                encodeTestImage(Bitmap.CompressFormat.PNG),
                resolved.sniffStagedImage,
            )
            .assertMetadata("image/png", "photo.jpg.png")

        val resolvedPdf = resolvedMeta("pdfkeep", "application/octet-stream", "contract.pdf")
        assertEquals("application/pdf", resolvedPdf.attachment.contentType)
        assertTrue(resolvedPdf.sniffStagedImage)

        stage(resolvedPdf.attachment, "%PDF-1.7".toByteArray(), resolvedPdf.sniffStagedImage)
            .assertMetadata("application/pdf", "contract.pdf")
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun finalizeStagedAttachmentSniffsEncodedImageBytesAndNormalizesFilename() {
        fun staged(name: String, bytes: ByteArray) =
            stage(DraftChatAttachment(name, name, "application/octet-stream"), bytes)
        staged("42", encodeTestImage(Bitmap.CompressFormat.PNG))
            .assertMetadata("image/png", "42.png")
        val jpgFinal = staged("clipboard", encodeTestImage(Bitmap.CompressFormat.JPEG))
        assertEquals("image/jpeg", jpgFinal.contentType)
        assertTrue(jpgFinal.filename == "clipboard.jpg" || jpgFinal.filename == "clipboard.jpeg")

        val svgBytes =
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 16 16"><rect/></svg>"""
                .toByteArray()
        staged("vector", svgBytes).assertMetadata("image/svg+xml", "vector.svg")

        val htmlWithSvg =
            File(temporary.root, "page").apply {
                writeText("<!DOCTYPE html><html><body><svg></svg></body></html>")
            }
        assertNull(sniffStagedImageMimeType(htmlWithSvg))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun corruptEmptyAndMissingPayloadsDegradeSafelyToOctetStream() {
        val corrupt = File(temporary.root, "corrupt").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val empty = File(temporary.root, "empty").apply { writeBytes(ByteArray(0)) }

        for (file in listOf(corrupt, empty, File(temporary.root, "does-not-exist"))) {
            assertNull(sniffStagedImageMimeType(file))
            val initial = DraftChatAttachment("k", "payload", "application/octet-stream")
            val finalized = finalizeStagedAttachment(initial, file, 4L)
            assertTrue(finalized.staged)
            finalized.assertMetadata("application/octet-stream", "payload")
        }
    }

    @Test
    fun filenameNormalizationHandlesMissingExtensionsAliasesSourceCodeAndLengthCap() {
        assertEquals("attachment.png", normalizeAttachmentFilename(null, "image/png"))
        assertEquals("attachment.png", normalizeAttachmentFilename("   ", "image/png"))
        fun unchanged(type: String, vararg names: String) {
            for (name in names) assertEquals(name, normalizeAttachmentFilename(name, type))
        }
        assertEquals("live.heics", normalizeAttachmentFilename("live", "image/heic-sequence"))
        assertEquals("stream.flv", normalizeAttachmentFilename("stream", "video/x-flv"))
        assertEquals("capture.m2ts", normalizeAttachmentFilename("capture", "video/mp2t"))
        assertEquals("capture.m2ts", normalizeAttachmentFilename("capture", "video/mp2ts"))
        unchanged("video/mp2ts", "clip.m2ts", "clip.mts")
        assertEquals("voice.opus", normalizeAttachmentFilename("voice", "audio/opus"))
        unchanged("image/jpeg", "photo.jpg", "photo.jpeg")
        unchanged(
            "text/plain",
            "Main.kt",
            "local.properties",
            ".env",
            "Dockerfile",
            "Makefile",
            "README",
        )
        unchanged("text/yaml", "deploy.yml")
        unchanged("application/x-yaml", "deploy.yml")
        unchanged("text/javascript", "app.mjs")
        unchanged("application/octet-stream", "raw")
        assertEquals("notes.txt", normalizeAttachmentFilename("notes", "text/plain"))
        assertEquals("data.json.xml", normalizeAttachmentFilename("data.json", "text/xml"))
        val normalizedLong = normalizeAttachmentFilename("a".repeat(260), "image/png")
        assertEquals(255, normalizedLong.length)
        assertTrue(normalizedLong.endsWith(".png"))
    }

    @Test
    fun codeAndConfigAttachmentsResolveDocumentMimeWithoutMisclassifyingTypeScriptAsVideo() {
        fun document(name: String, providerType: String, language: String): String {
            val meta = meta(language, type = providerType, displayName = name, size = 64L)
            assertEquals(name, meta.filename)

            assertFalse(
                resolveAttachmentContentType(meta.contentType, meta.filename).isAttachmentVideo,
            )
            val expectedCode = ArtifactDocumentFormat.Code(language)
            assertEquals(expectedCode, artifactDocumentFormat(meta.contentType, meta.filename))
            return meta.contentType
        }

        assertEquals("text/plain", document("app.ts", "application/octet-stream", "ts"))
        document("Dockerfile", "text/plain", "dockerfile")
        document("Makefile", "application/octet-stream", "makefile")
        document(".env", "text/plain", "env")
        document("local.properties", "text/plain", "properties")
        document("deploy.yml", "application/octet-stream", "yaml")

        val video = meta("mpegts", type = "video/mp2ts", displayName = "clip.ts", size = 1024L)
        video.assertMetadata("video/mp2ts", "clip.ts")
        assertTrue(
            resolveAttachmentContentType(video.contentType, video.filename).isAttachmentVideo,
        )
    }

    @Test
    fun unreadableProviderMetadataMarksSourceUnavailable() {
        val metadata = meta("denied", path = "x", failure = SecurityException("Denied"))
        assertEquals(AttachmentFailure.SourceUnavailable, metadata.failure)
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
    fun immediateStagingCompletesWhileBothNetworkUploadSlotsAreBlocked() =
        check { service, store, model ->
            service.enableAttachments()
            val blockedUploads = MutableStateFlow(0)
            val releaseUploads = CompletableDeferred<Unit>()
            val delegate = checkNotNull(service.attachmentService)
            service.setAttachmentService({ file, attachment ->
                if (attachment.filename != "third.txt") {
                    blockedUploads.update { it + 1 }
                    releaseUploads.await()
                }
                delegate.uploadChatAttachment(file, attachment) {}
            })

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

            completeOnExit(releaseUploads) {
                val composer = openIdle(model, ComposerTarget())

                composer.addAttachments("new:", "new:", listOf(first, second))
                blockedUploads.first { it == 2 }

                val incoming = listOf(IncomingAttachmentSource(third, clipMimeHint = "text/plain"))
                composer.addAttachmentSources("new:", "new:", incoming)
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
                val actual = composer.attachmentFile(thirdAttachment.key).readText()
                assertEquals("staged-while-slots-busy", actual)
            }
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

    private fun resolvedMeta(
        suffix: String,
        type: String,
        displayName: String,
        clipMimeHint: String? = null,
    ) =
        app.contentResolver.resolveAttachmentMetadata(
            metadataUri(suffix, type, displayName),
            clipMimeHint,
        )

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
