package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.HISTORY_RUN
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.MaxChatAttachmentBytes
import ai.okou.android.auth.WorkspaceIdentity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
internal class ChatCameraCaptureModelTest : ChatComposerModelTestFixture() {
    private val sampleJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
    private val home = ComposerTarget()
    private val project = ComposerTarget(projectId = CHAT_PROJECT)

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

    private fun makeOversized(file: File) {
        RandomAccessFile(file, "rw").use { it.setLength(MaxChatAttachmentBytes + 1L) }
    }

    private fun TestScope.openIdle(
        create: (Boolean, WorkspaceIdentity) -> ChatComposerModel,
        target: ComposerTarget = home,
        text: String? = null,
    ) =
        create(false, identity).also {
            it.open(target)
            advanceUntilIdle()
            if (text != null) it.edit(target, text)
        }

    private fun ViewModelStore.createComposer(
        service: ChatComposerService?,
        store: ComposerJournalStore,
        authorized: () -> Boolean = { true },
    ): ChatComposerModel =
        ViewModelProvider(
            this,
            viewModelFactory {
                initializer { ChatComposerModel(service, store, identity, authorized, {}, {}) }
            },
        )[ChatComposerModel::class.java]

    private suspend fun ChatComposerModel.awaitAttachment(
        target: ComposerTarget = home,
        match: (DraftChatAttachment) -> Boolean,
    ): ComposerState = uiState.first { it.attachments(target).singleOrNull()?.let(match) == true }

    private fun TestScope.startProjectFollowUpInHome(
        service: Service,
        create: (Boolean, WorkspaceIdentity) -> ChatComposerModel,
        followUp: String,
    ): Triple<ChatComposerModel, CompletableDeferred<Unit>, Pair<String, DraftInput>> {
        service.enableAttachments()
        val receipt = service.holdFirstInput()
        val model = openModel(create, project)
        editAndSend(model, project, "First")
        val id = service.firstInputs.single().clientThreadId
        model.edit(project, followUp)
        model.open(home)
        runCurrent()
        val capture = model.draftInput(model.uiState.value.draftKey(home), home.key)
        return Triple(model, receipt, id to capture)
    }

    private inline fun <reified E : Throwable> assertFailsWith(block: () -> Any?) {
        try {
            val _ = block()
        } catch (error: Throwable) {
            assertTrue("Expected ${E::class.simpleName}, got $error", error is E)
            return
        }
        fail("Expected ${E::class.simpleName}")
    }

    private fun assertInvalidPhotoIgnored(
        bytes: ByteArray?,
        checkBeforeAdd: (File, File) -> Unit = { _, _ -> },
    ) = check { service, store, create ->
        service.enableAttachments()
        val composer = openIdle(create, text = "Keep draft")
        val tempFile = createCaptureFile(store.cacheDir, bytes = bytes)
        val tempDir = checkNotNull(tempFile.parentFile)
        checkBeforeAdd(tempFile, tempDir)
        composer.addCapturedPhoto(DraftInput(home.key), tempFile, tempFile.name)
        advanceUntilIdle()
        assertTrue(composer.attachments(home).isEmpty())
        assertEquals("Keep draft", composer.entry(home).text)
        assertFalse(tempDir.exists())
    }

    @Test
    fun capturedPhotoMovesIntoAttachmentCacheDeletesTempDirectoryAndUploads() =
        check { service, store, create ->
            service.enableAttachments()
            val composer = openIdle(create, text = "Inspect whiteboard")
            val filename = "Photo 2026-12-13 20-00-00.jpg"
            val tempFile = createCaptureFile(store.cacheDir, filename)
            val tempDir = checkNotNull(tempFile.parentFile)

            assertTrue(composer.addCapturedPhoto(DraftInput(home.key), tempFile, filename))
            val state = composer.awaitAttachment { it.reference != null }
            advanceUntilIdle()

            val attachment = state.attachments(home).single()
            assertEquals(filename, attachment.filename)
            assertEquals("image/jpeg", attachment.contentType)
            assertEquals(sampleJpeg.size.toLong(), attachment.size)
            assertNotNull(attachment.reference)
            assertNull(attachment.failure)
            assertTrue(composer.attachmentFile(attachment.key).isFile)
            assertArrayEquals(sampleJpeg, composer.attachmentFile(attachment.key).readBytes())
            assertFalse(tempDir.exists())
            assertEquals("Inspect whiteboard", state.entry(home).text)
        }

    @Test
    fun photoStartedInHomeStaysWithTheProjectFollowUpAfterConfirmation() =
        check { service, store, create ->
            val (model, receipt, pair) = startProjectFollowUpInHome(service, create, "Photo notes")
            val (id, capture) = pair
            val thread = ComposerTarget(id)
            receipt.complete(Unit)
            runCurrent()
            model.acknowledge(id)
            assertEquals("Photo notes", model.entry(home).text)
            val photo = createCaptureFile(store.cacheDir)
            assertTrue(model.addCapturedPhoto(capture, photo, photo.name))
            val ready = model.awaitAttachment(home) { it.reference != null }
            assertEquals(photo.name, ready.attachments(home).single().filename)
            assertTrue(ready.entry(thread).text.isEmpty())
            assertTrue(ready.attachments(thread).isEmpty())
        }

    @Test
    fun cancelledCameraOnlyAffectsWhereTheDraftStaysIfItWasOpenAtConfirmation() {
        for (cancelFirst in listOf(true, false)) {
            val label = "cancelFirst=$cancelFirst"
            check { service, _, create ->
                val (model, receipt, pair) = startProjectFollowUpInHome(service, create, "Notes")
                val (id, capture) = pair
                val thread = ComposerTarget(id)
                if (cancelFirst) capture.close()
                receipt.complete(Unit)
                runCurrent()
                if (!cancelFirst) capture.close()
                val expected = if (cancelFirst) thread else home
                val other = if (cancelFirst) home else thread
                assertEquals(label, "Notes", model.entry(expected).text)
                assertTrue(label, model.entry(other).text.isEmpty())
                assertTrue(label, model.attachments(expected).isEmpty())
            }
        }
    }

    @Test
    fun photoReturnedAfterAcknowledgementJoinsTheOriginalConversation() =
        check { service, store, create ->
            service.enableAttachments()
            val receipt = service.holdFirstInput()
            val model = openModel(create, home)
            editAndSend(model, home, "First")
            val id = service.firstInputs.single().clientThreadId
            val thread = ComposerTarget(id)
            val capture = model.draftInput(model.uiState.value.draftKey(home), home.key)
            receipt.complete(Unit)
            runCurrent()
            model.acknowledge(id)
            model.edit(home, "Another chat")

            val photo = createCaptureFile(store.cacheDir)
            assertTrue(model.addCapturedPhoto(capture, photo, photo.name))
            val ready = model.awaitAttachment(thread) { it.reference != null }
            assertEquals(photo.name, ready.attachments(thread).single().filename)
            assertTrue(ready.attachments(home).isEmpty())
            assertEquals("Another chat", ready.entry(home).text)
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
                val draftComposer = startupOwner.createComposer(null, store)
                assertTrue(draftComposer.addCapturedPhoto(DraftInput("new:"), tempFile, filename))
                val staged = draftComposer.awaitAttachment { it.staged }.attachments(home).single()
                advanceUntilIdle()
                assertTrue(staged.staged)
                assertNull(staged.reference)
                assertNull(staged.failure)
                assertEquals("image/jpeg", staged.contentType)
                assertEquals(filename, staged.filename)
                assertTrue(draftComposer.attachmentFile(staged.key).isFile)
                assertFalse(tempDir.exists())
                assertTrue(uploaded.isEmpty())

                val readyComposer = readyOwner.createComposer(service, store)
                readyComposer.open(home)
                val completed =
                    readyComposer
                        .awaitAttachment { it.reference != null }
                        .attachments(home)
                        .single()
                advanceUntilIdle()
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
        assertInvalidPhotoIgnored(bytes = ByteArray(0))

    @Test
    fun missingCapturedPhotoDeletesTempDirectoryAndLeavesDraftUnchanged() =
        assertInvalidPhotoIgnored(bytes = null) { file, dir ->
            assertTrue(dir.isDirectory)
            assertFalse(file.exists())
        }

    @Test
    fun oversizedCapturedPhotoMarksTooLargeDeletesTempDirectoryAndSupportsSkipFailedSend() =
        check { service, store, create ->
            service.enableAttachments()
            val composer = openIdle(create, text = "Oversized photo test")
            val filename = "Photo 2026-12-13 20-10-00.jpg"
            val tempFile = createCaptureFile(store.cacheDir, filename, bytes = null)
            val tempDir = checkNotNull(tempFile.parentFile)
            makeOversized(tempFile)

            assertTrue(composer.addCapturedPhoto(DraftInput(home.key), tempFile, filename))
            val state = composer.awaitAttachment { it.failure == AttachmentFailure.TooLarge }
            advanceUntilIdle()

            val failed = state.attachments(home).single()
            assertEquals(AttachmentFailure.TooLarge, failed.failure)
            assertFalse(failed.staged)
            assertFalse(tempDir.exists())
            val skip = checkNotNull(state.attachmentSkip(home))
            assertEquals(listOf(failed.key), skip.attachments.map { it.key })

            composer.send(home, options = null, skip = skip)
            advanceUntilIdle()
            assertEquals(1, service.firstInputs.size)
            assertEquals("Oversized photo test", service.firstInputs.single().prompt)
        }

    @Test
    fun closedEphemeralReplyForkDiscardsCapturedPhotoAndDeletesTempDirectory() =
        check { service, store, create ->
            service.enableAttachments()
            val composer = openIdle(create, existing)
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
            assertTrue(composer.attachments(fork).isEmpty())
            assertTrue(composer.attachments(existing).isEmpty())
            assertTrue(composer.attachments(home).isEmpty())
        }

    @Test
    fun pruneCameraCapturesSweepsStaleDirectoriesAndPreservesRecentCaptures() {
        val now = 2_000_000_000_000L
        check(wallMillis = { now }) { _, store, create ->
            fun stageWithAge(filename: String, ageMillis: Long): Pair<File, File> {
                val file = createCaptureFile(store.cacheDir, filename)
                val dir = checkNotNull(file.parentFile)
                file.setLastModified(now - ageMillis)
                dir.setLastModified(now - ageMillis)
                return file to dir
            }
            val (_, staleDir) =
                stageWithAge("Photo stale.jpg", CAMERA_CAPTURE_ORPHAN_MAX_AGE_MILLIS + 1_000L)
            val (recentFile, recentDir) = stageWithAge("Photo recent.jpg", 60_000L)

            openIdle(create)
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
        for (bad in listOf("", "..", "../escape", "nested/id")) {
            assertNull("id=$bad", validCameraCaptureId(bad))
        }
        for (bad in listOf("", ".", "..", "../evil.jpg", "sub/photo.jpg", """sub\photo.jpg""")) {
            assertNull("filename=$bad", validCameraCaptureFilename(bad))
        }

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
        assertEquals(sampleJpeg.size.toLong(), moveCapturedAttachment(source, destination))
        assertArrayEquals(sampleJpeg, destination.readBytes())
        assertFalse(source.exists())

        val empty = File(root, "empty.jpg").also { assertTrue(it.createNewFile()) }
        assertFailsWith<AttachmentSourceUnavailable> {
            moveCapturedAttachment(empty, File(root, "staged/item-2"))
        }
        assertFailsWith<AttachmentSourceUnavailable> {
            moveCapturedAttachment(File(root, "missing.jpg"), File(root, "staged/item-3"))
        }
        val oversized = File(root, "huge.jpg").also(::makeOversized)
        assertFailsWith<AttachmentTooLarge> {
            moveCapturedAttachment(oversized, File(root, "staged/item-4"))
        }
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
            val retired = retiredOwner.createComposer(service, store) { authorized }
            fun assertRejected() {
                assertFalse(retired.addCapturedPhoto(DraftInput("new:"), tempFile, filename))
                advanceUntilIdle()
                assertTrue(tempDir.isDirectory)
                assertTrue(tempFile.isFile)
            }
            assertRejected()
            assertTrue(retired.attachments(home).isEmpty())

            authorized = true
            retiredOwner.clear()
            assertRejected()

            val active = activeOwner.createComposer(service, store)
            assertTrue(active.addCapturedPhoto(DraftInput("new:"), tempFile, filename))
            val attachment =
                active.awaitAttachment { it.reference != null }.attachments(home).single()
            advanceUntilIdle()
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
        check { service, store, create ->
            service.enableAttachments()
            val composer = openIdle(create)
            val tempFile = createCaptureFile(store.cacheDir)
            assertFailsWith<IllegalArgumentException> {
                composer.addCapturedPhoto(DraftInput(home.key), tempFile, "../escape.jpg")
            }
            assertTrue(composer.attachments(home).isEmpty())
            assertTrue(composer.uiState.value.readingAttachmentKeys.isEmpty())
        }
}
