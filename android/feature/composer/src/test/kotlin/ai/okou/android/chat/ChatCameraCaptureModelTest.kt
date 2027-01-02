package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import java.io.*
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@Config(qualifiers = "en-rUS")
internal class ChatCameraCaptureModelTest : ChatComposerModelTestFixture() {
    private val sampleJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
    private val home = ComposerTarget()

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

    private fun assertInvalidPhotoIgnored(
        bytes: ByteArray?,
        checkBeforeAdd: (File, File) -> Unit = { _, _ -> },
    ) = check { service, store, create ->
        service.enableAttachments()
        val composer = openIdle(create, home, text = "Keep draft")
        val tempFile = createCaptureFile(store.cacheDir, bytes = bytes)
        val tempDir = checkNotNull(tempFile.parentFile)
        checkBeforeAdd(tempFile, tempDir)
        settleAfter { composer.addCapturedPhoto(DraftInput(home.key), tempFile, tempFile.name) }
        assertTrue(composer.attachments(home).isEmpty())
        assertEquals("Keep draft", composer.entry(home).text)
        assertFalse(tempDir.exists())
    }

    @Test
    fun clearingWhileInspectingACaptureDiscardsTheTemporaryPhoto() {
        val gate = StorageGate()
        check(storageDispatcher = gate::wrap) { service, store, create ->
            service.enableAttachments()
            val composer = openIdle(create, home, text = "Caption")
            advanceUntilIdle()
            val file = createCaptureFile(store.cacheDir)
            gate.holdingNextRead(
                start = {
                    runStep {
                        assertTrue(composer.addCapturedPhoto(DraftInput(home.key), file, file.name))
                    }
                },
            ) {
                assertFalse(composer.uiState.value.canSend(home))
                composer.clearAttachments(home)
                assertTrue(composer.uiState.value.canSend(home))
            }
            advanceUntilIdle()
            assertTrue(composer.attachments(home).isEmpty())
            assertFalse(checkNotNull(file.parentFile).exists())
        }
    }

    @Test
    fun clearingAfterACaptureMoveFailsDoesNotRestoreAnErrorChip() {
        val gate = StorageGate()
        check(storageDispatcher = gate::wrap) { service, store, create ->
            service.enableAttachments()
            val composer = openIdle(create, home, text = "Caption")
            advanceUntilIdle()
            val file = createCaptureFile(store.cacheDir)
            // A regular file in place of the workspace directory makes staging fail.
            assertTrue(store.attachmentDirectory(identity).createNewFile())
            assertTrue(composer.addCapturedPhoto(DraftInput(home.key), file, file.name))
            // Let the size check finish, then queue Clear after the move but before its return.
            gate.holdingNextRead(start = { runCurrent() }) { assertFalse(composer.canSend(home)) }
            launch { composer.clearAttachments(home) }
            advanceUntilIdle()
            assertTrue(composer.attachments(home).isEmpty())
            assertTrue(composer.canSend(home))
            assertFalse(checkNotNull(file.parentFile).exists())

            val retry = createCaptureFile(store.cacheDir)
            settleAfter { composer.addCapturedPhoto(DraftInput(home.key), retry, retry.name) }
            assertEquals(
                AttachmentFailure.SourceUnavailable,
                composer.attachments(home).single().failure,
            )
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

            openIdle(create, home)
            assertFalse(staleDir.exists())
            assertAllTrue(recentDir.isDirectory, recentFile.isFile)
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
        val expectedCanonicalFile = cameraCapturesRoot(cache).canonicalFile
        assertEquals(expectedCanonicalFile, valid?.parentFile?.parentFile?.canonicalFile)
        assertNull(cameraCaptureFile(cache, "../escape", generated))
        assertNull(cameraCaptureFile(cache, id, "../evil.jpg"))
    }

    @Test
    fun invalidCapturedPhotoFilenameFailsFastWithoutMutatingDraft() =
        check { service, store, create ->
            service.enableAttachments()
            val composer = openIdle(create, home)
            val tempFile = createCaptureFile(store.cacheDir)
            expectFailure<IllegalArgumentException> {
                composer.addCapturedPhoto(DraftInput(home.key), tempFile, "../escape.jpg")
            }
            assertTrue(composer.attachments(home).isEmpty())
            assertTrue(composer.uiState.value.readingAttachmentKeys.isEmpty())
        }
}
