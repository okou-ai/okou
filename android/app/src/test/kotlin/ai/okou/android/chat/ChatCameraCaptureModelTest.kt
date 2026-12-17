package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.HISTORY_RUN
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.MaxChatAttachmentBytes
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
internal class ChatCameraCaptureModelTest : ChatComposerModelTestFixture() {
    private val sampleJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())

    private fun createCaptureFile(
        cacheDir: File,
        filename: String = "Photo 2026-12-13 20-00-00.jpg",
        bytes: ByteArray? = sampleJpeg,
    ): File {
        val file = checkNotNull(cameraCaptureFile(cacheDir, UUID.randomUUID().toString(), filename))
        checkNotNull(file.parentFile).mkdirs()
        if (bytes != null) file.writeBytes(bytes)
        return file
    }

    @Test
    fun capturedPhotoMovesIntoAttachmentCacheDeletesTempDirectoryAndUploads() =
        check { service, store, model ->
            service.enableAttachments()
            val composer = model(false, identity)
            val target = ComposerTarget()
            composer.open(target)
            advanceUntilIdle()
            composer.edit(target, "Inspect whiteboard")

            val filename = "Photo 2026-12-13 20-00-00.jpg"
            val tempFile = createCaptureFile(store.cacheDir, filename)
            val tempDir = checkNotNull(tempFile.parentFile)

            assertTrue(composer.addCapturedPhoto(DraftInput(target.key), tempFile, filename))
            val state =
                composer.uiState.first {
                    it.attachments(target).singleOrNull()?.reference != null
                }
            advanceUntilIdle()

            val attachment = state.attachments(target).single()
            assertEquals(filename, attachment.filename)
            assertEquals("image/jpeg", attachment.contentType)
            assertEquals(sampleJpeg.size.toLong(), attachment.size)
            assertNotNull(attachment.reference)
            assertNull(attachment.failure)
            assertTrue(composer.attachmentFile(attachment.key).isFile)
            assertArrayEquals(sampleJpeg, composer.attachmentFile(attachment.key).readBytes())
            assertFalse(tempDir.exists())
            assertEquals("Inspect whiteboard", state.entry(target).text)
        }

    @Test
    fun photoStartedInHomeStaysWithTheProjectFollowUpAfterConfirmation() =
        check { service, store, create ->
            service.enableAttachments()
            val receipt = service.holdFirstInput()
            val project = ComposerTarget(projectId = CHAT_PROJECT)
            val home = ComposerTarget()
            val model = openModel(create, project)
            editAndSend(model, project, "First")
            val id = service.firstInputs.single().clientThreadId
            val thread = ComposerTarget(id)
            model.edit(project, "Photo notes")
            model.open(home)
            runCurrent()
            val capture = model.draftInput(model.uiState.value.draftKey(home), home.key)
            receipt.complete(Unit)
            runCurrent()
            model.acknowledge(id)
            assertEquals("Photo notes", model.entry(home).text)
            val photo = createCaptureFile(store.cacheDir)
            assertTrue(model.addCapturedPhoto(capture, photo, photo.name))
            val ready =
                model.uiState.first { it.attachments(home).singleOrNull()?.reference != null }
            assertEquals(photo.name, ready.attachments(home).single().filename)
            assertTrue(ready.entry(thread).text.isEmpty())
            assertTrue(ready.attachments(thread).isEmpty())
        }

    @Test
    fun cancelledCameraOnlyAffectsWhereTheDraftStaysIfItWasOpenAtConfirmation() {
        for (cancelFirst in listOf(true, false)) {
            check { service, _, create ->
                service.enableAttachments()
                val receipt = service.holdFirstInput()
                val project = ComposerTarget(projectId = CHAT_PROJECT)
                val home = ComposerTarget()
                val model = openModel(create, project)
                editAndSend(model, project, "First")
                val thread = ComposerTarget(service.firstInputs.single().clientThreadId)
                model.edit(project, "Notes")
                model.open(home)
                runCurrent()
                val capture = model.draftInput(model.uiState.value.draftKey(home), home.key)
                if (cancelFirst) capture.close()
                receipt.complete(Unit)
                runCurrent()
                if (!cancelFirst) capture.close()
                val expected = if (cancelFirst) thread else home
                val other = if (cancelFirst) home else thread
                assertEquals("Notes", model.entry(expected).text)
                assertTrue(model.entry(other).text.isEmpty())
                assertTrue(model.attachments(expected).isEmpty())
            }
        }
    }

    @Test
    fun photoReturnedAfterAcknowledgementJoinsTheOriginalConversation() =
        check { service, store, create ->
            service.enableAttachments()
            val receipt = service.holdFirstInput()
            val model = create(false, identity)
            val target = ComposerTarget()
            model.open(target)
            runCurrent()
            model.edit(target, "First")
            model.send(target)
            runCurrent()
            val id = service.firstInputs.single().clientThreadId
            val thread = ComposerTarget(id)
            val state = model.uiState.value
            val capture = model.draftInput(state.draftKey(target), target.key)
            receipt.complete(Unit)
            runCurrent()
            model.acknowledge(id)
            model.edit(target, "Another chat")

            val photo = createCaptureFile(store.cacheDir)
            assertTrue(model.addCapturedPhoto(capture, photo, photo.name))
            val ready =
                model.uiState.first { it.attachments(thread).singleOrNull()?.reference != null }
            assertEquals(photo.name, ready.attachments(thread).single().filename)
            assertTrue(ready.attachments(target).isEmpty())
            assertEquals("Another chat", ready.entry(target).text)
        }

    @Test
    fun coldStartDraftComposerStagesCapturedPhotoLocallyAndAutoUploadsWhenReadyAttaches() =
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
            val filename = "Photo 2026-12-13 20-05-00.jpg"
            val tempFile = createCaptureFile(store.cacheDir, filename)
            val tempDir = checkNotNull(tempFile.parentFile)

            val startupOwner = ViewModelStore()
            val readyOwner = ViewModelStore()
            try {
                val draftComposer =
                    ViewModelProvider(
                        startupOwner,
                        viewModelFactory {
                            initializer {
                                ChatComposerModel(null, store, identity, { true }, {}, {})
                            }
                        },
                    )[ChatComposerModel::class.java]

                assertTrue(draftComposer.addCapturedPhoto(DraftInput("new:"), tempFile, filename))
                val stagedState =
                    draftComposer.uiState.first {
                        it.attachments(ComposerTarget()).singleOrNull()?.staged == true
                    }
                advanceUntilIdle()
                val staged = stagedState.attachments(ComposerTarget()).single()
                assertTrue(staged.staged)
                assertNull(staged.reference)
                assertNull(staged.failure)
                assertEquals("image/jpeg", staged.contentType)
                assertEquals(filename, staged.filename)
                assertTrue(draftComposer.attachmentFile(staged.key).isFile)
                assertFalse(tempDir.exists())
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
                val uploadedState =
                    readyComposer.uiState.first {
                        it.attachments(ComposerTarget()).singleOrNull()?.reference != null
                    }
                advanceUntilIdle()

                val completed = uploadedState.attachments(ComposerTarget()).single()
                assertNotNull(completed.reference)
                assertNull(completed.failure)
                assertEquals(listOf(filename), uploaded)
            } finally {
                readyOwner.clear()
                startupOwner.clear()
            }
        }

    @Test
    fun zeroByteCapturedPhotoDeletesTempDirectoryAndLeavesDraftUnchanged() =
        check { service, store, model ->
            service.enableAttachments()
            val composer = model(false, identity)
            val target = ComposerTarget()
            composer.open(target)
            advanceUntilIdle()
            composer.edit(target, "Keep draft")

            val tempFile = createCaptureFile(store.cacheDir, bytes = ByteArray(0))
            val tempDir = checkNotNull(tempFile.parentFile)

            composer.addCapturedPhoto(DraftInput(target.key), tempFile, tempFile.name)
            advanceUntilIdle()

            assertTrue(composer.uiState.value.attachments(target).isEmpty())
            assertEquals("Keep draft", composer.uiState.value.entry(target).text)
            assertFalse(tempDir.exists())
        }

    @Test
    fun missingCapturedPhotoDeletesTempDirectoryAndLeavesDraftUnchanged() =
        check { service, store, model ->
            service.enableAttachments()
            val composer = model(false, identity)
            val target = ComposerTarget()
            composer.open(target)
            advanceUntilIdle()
            composer.edit(target, "Keep draft")

            val tempFile = createCaptureFile(store.cacheDir, bytes = null)
            val tempDir = checkNotNull(tempFile.parentFile)
            assertTrue(tempDir.isDirectory)
            assertFalse(tempFile.exists())

            composer.addCapturedPhoto(DraftInput(target.key), tempFile, tempFile.name)
            advanceUntilIdle()

            assertTrue(composer.uiState.value.attachments(target).isEmpty())
            assertEquals("Keep draft", composer.uiState.value.entry(target).text)
            assertFalse(tempDir.exists())
        }

    @Test
    fun oversizedCapturedPhotoMarksTooLargeDeletesTempDirectoryAndSupportsSkipFailedSend() =
        check { service, store, model ->
            service.enableAttachments()
            val composer = model(false, identity)
            val target = ComposerTarget()
            composer.open(target)
            advanceUntilIdle()
            composer.edit(target, "Oversized photo test")

            val filename = "Photo 2026-12-13 20-10-00.jpg"
            val tempFile = createCaptureFile(store.cacheDir, filename, bytes = null)
            val tempDir = checkNotNull(tempFile.parentFile)
            RandomAccessFile(tempFile, "rw").use { it.setLength(MaxChatAttachmentBytes + 1L) }

            assertTrue(composer.addCapturedPhoto(DraftInput(target.key), tempFile, filename))
            val state =
                composer.uiState.first {
                    it.attachments(target).singleOrNull()?.failure == AttachmentFailure.TooLarge
                }
            advanceUntilIdle()

            val failed = state.attachments(target).single()
            assertEquals(AttachmentFailure.TooLarge, failed.failure)
            assertFalse(failed.staged)
            assertFalse(tempDir.exists())
            val skip = checkNotNull(state.attachmentSkip(target))
            assertEquals(listOf(failed.key), skip.attachments.map { it.key })

            composer.send(target, options = null, skip = skip)
            advanceUntilIdle()
            assertEquals(1, service.firstInputs.size)
            assertEquals("Oversized photo test", service.firstInputs.single().prompt)
        }

    @Test
    fun closedEphemeralReplyForkDiscardsCapturedPhotoAndDeletesTempDirectory() =
        check { service, store, model ->
            service.enableAttachments()
            val composer = model(false, identity)
            composer.open(existing)
            advanceUntilIdle()
            val thread =
                ConfirmedChat(
                    id = CHAT_PERSONAL,
                    title = "Planning",
                    sortAt = CHAT_DATE,
                    createdAt = CHAT_DATE,
                    updatedAt = CHAT_DATE,
                    pinnedAt = null,
                    archived = false,
                    renamedAt = null,
                )
            val reply =
                HistoryMessage(
                    CHAT_EVENT,
                    HISTORY_RUN,
                    HistoryRole.Assistant,
                    listOf(HistoryBlock(HistoryBlockKind.Text, "Original output")),
                    sourceSeqId = 3,
                )
            assertTrue(composer.startFork(thread, reply))
            val fork = checkNotNull(composer.replyFork)
            composer.open(fork)
            runCurrent()
            composer.closeFork(fork)
            advanceUntilIdle()

            val tempFile = createCaptureFile(store.cacheDir)
            val tempDir = checkNotNull(tempFile.parentFile)
            composer.addCapturedPhoto(DraftInput(fork.key), tempFile, tempFile.name)
            advanceUntilIdle()

            assertFalse(tempDir.exists())
            assertTrue(store.attachmentDirectory(identity).listFiles().orEmpty().isEmpty())
            assertTrue(composer.uiState.value.attachments(fork).isEmpty())
            assertTrue(composer.uiState.value.attachments(existing).isEmpty())
            assertTrue(composer.uiState.value.attachments(ComposerTarget()).isEmpty())
        }

    @Test
    fun pruneCameraCapturesSweepsStaleDirectoriesAndPreservesRecentCaptures() {
        var now = 2_000_000_000_000L
        check(wallMillis = { now }) { _, store, model ->
            val staleFile = createCaptureFile(store.cacheDir, "Photo stale.jpg")
            val staleDir = checkNotNull(staleFile.parentFile)
            val staleTimestamp = now - CAMERA_CAPTURE_ORPHAN_MAX_AGE_MILLIS - 1_000L
            staleFile.setLastModified(staleTimestamp)
            staleDir.setLastModified(staleTimestamp)

            val recentFile = createCaptureFile(store.cacheDir, "Photo recent.jpg")
            val recentDir = checkNotNull(recentFile.parentFile)
            val recentTimestamp = now - 60_000L
            recentFile.setLastModified(recentTimestamp)
            recentDir.setLastModified(recentTimestamp)

            val composer = model(false, identity)
            composer.open(ComposerTarget())
            advanceUntilIdle()

            assertFalse(staleDir.exists())
            assertTrue(recentDir.isDirectory)
            assertTrue(recentFile.isFile)
        }
    }

    @Test
    fun cameraCaptureHelpersFormatSafeNamesAndRejectTraversalInputs() {
        val generated = cameraCaptureFilename(1_765_656_000_000L)
        assertTrue(
            "Unexpected generated filename: $generated",
            Regex("""^Photo \d{4}-\d{2}-\d{2} \d{2}-\d{2}-\d{2}\.jpg$""").matches(generated),
        )
        assertEquals(generated, validCameraCaptureFilename(generated))

        val id = UUID.randomUUID().toString()
        assertEquals(id, validCameraCaptureId(id))
        assertNull(validCameraCaptureId(""))
        assertNull(validCameraCaptureId(".."))
        assertNull(validCameraCaptureId("../escape"))
        assertNull(validCameraCaptureId("nested/id"))

        assertNull(validCameraCaptureFilename(""))
        assertNull(validCameraCaptureFilename("."))
        assertNull(validCameraCaptureFilename(".."))
        assertNull(validCameraCaptureFilename("../evil.jpg"))
        assertNull(validCameraCaptureFilename("sub/photo.jpg"))
        assertNull(validCameraCaptureFilename("""sub\photo.jpg"""))

        val cache = temporary.newFolder("camera-cache")
        val valid = cameraCaptureFile(cache, id, generated)
        assertNotNull(valid)
        assertEquals(
            cameraCapturesRoot(cache).canonicalFile,
            valid?.parentFile?.parentFile?.canonicalFile,
        )
        assertNull(cameraCaptureFile(cache, "../escape", generated))
        assertNull(cameraCaptureFile(cache, id, "../evil.jpg"))
    }

    @Test
    fun moveCapturedAttachmentMovesBytesAndRejectsEmptyOrOversizedFiles() = check { _, _, _ ->
        val root = temporary.newFolder("move-capture")
        val source = File(root, "source.jpg").apply { writeBytes(sampleJpeg) }
        val destination = File(root, "staged/item-1")
        val size = moveCapturedAttachment(source, destination)
        assertEquals(sampleJpeg.size.toLong(), size)
        assertArrayEquals(sampleJpeg, destination.readBytes())
        assertFalse(source.exists())

        val empty = File(root, "empty.jpg").apply { createNewFile() }
        var emptyFailed = false
        try {
            moveCapturedAttachment(empty, File(root, "staged/item-2"))
        } catch (_: AttachmentSourceUnavailable) {
            emptyFailed = true
        }
        assertTrue(emptyFailed)

        val missing = File(root, "missing.jpg")
        var missingFailed = false
        try {
            moveCapturedAttachment(missing, File(root, "staged/item-3"))
        } catch (_: AttachmentSourceUnavailable) {
            missingFailed = true
        }
        assertTrue(missingFailed)

        val oversized = File(root, "huge.jpg")
        RandomAccessFile(oversized, "rw").use { it.setLength(MaxChatAttachmentBytes + 1L) }
        var oversizedFailed = false
        try {
            moveCapturedAttachment(oversized, File(root, "staged/item-4"))
        } catch (_: AttachmentTooLarge) {
            oversizedFailed = true
        }
        assertTrue(oversizedFailed)
    }

    @Test
    fun retiredComposerRejectsCapturedPhotoWithoutDeletingTempFile() = check { service, store, _ ->
        service.enableAttachments()
        val filename = "Photo 2026-12-13 20-15-00.jpg"
        val tempFile = createCaptureFile(store.cacheDir, filename)
        val tempDir = checkNotNull(tempFile.parentFile)

        val retiredOwner = ViewModelStore()
        val activeOwner = ViewModelStore()
        try {
            var authorized = false
            val retiredComposer =
                ViewModelProvider(
                    retiredOwner,
                    viewModelFactory {
                        initializer {
                            ChatComposerModel(service, store, identity, { authorized }, {}, {})
                        }
                    },
                )[ChatComposerModel::class.java]

            assertFalse(retiredComposer.addCapturedPhoto(DraftInput("new:"), tempFile, filename))
            advanceUntilIdle()
            assertTrue(tempDir.isDirectory)
            assertTrue(tempFile.isFile)
            assertTrue(retiredComposer.uiState.value.attachments(ComposerTarget()).isEmpty())

            authorized = true
            retiredOwner.clear()
            assertFalse(retiredComposer.addCapturedPhoto(DraftInput("new:"), tempFile, filename))
            advanceUntilIdle()
            assertTrue(tempDir.isDirectory)
            assertTrue(tempFile.isFile)

            val activeComposer =
                ViewModelProvider(
                    activeOwner,
                    viewModelFactory {
                        initializer {
                            ChatComposerModel(service, store, identity, { true }, {}, {})
                        }
                    },
                )[ChatComposerModel::class.java]
            assertTrue(activeComposer.addCapturedPhoto(DraftInput("new:"), tempFile, filename))
            val state =
                activeComposer.uiState.first {
                    it.attachments(ComposerTarget()).singleOrNull()?.reference != null
                }
            advanceUntilIdle()

            val attachment = state.attachments(ComposerTarget()).single()
            assertEquals(filename, attachment.filename)
            assertNotNull(attachment.reference)
            assertFalse(tempDir.exists())
        } finally {
            activeOwner.clear()
            retiredOwner.clear()
        }
    }

    @Test
    fun invalidCapturedPhotoFilenameFailsFastWithoutMutatingDraft() =
        check { service, store, model ->
            service.enableAttachments()
            val composer = model(false, identity)
            val target = ComposerTarget()
            composer.open(target)
            advanceUntilIdle()
            val tempFile = createCaptureFile(store.cacheDir)
            var rejected = false
            try {
                composer.addCapturedPhoto(DraftInput(target.key), tempFile, "../escape.jpg")
            } catch (_: IllegalArgumentException) {
                rejected = true
            }
            assertTrue(rejected)
            assertTrue(composer.uiState.value.attachments(target).isEmpty())
            assertTrue(composer.uiState.value.readingAttachmentKeys.isEmpty())
        }
}
