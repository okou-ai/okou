package ai.okou.android.chat

import ai.okou.android.TestOkouApplication
import ai.okou.android.api.MaxChatAttachmentBytes
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.File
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
            composer.addAttachments(DraftInput("new:"), listOf(first))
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
            val uri = Uri.parse("content://com.external.gallery/cold.png")
            shadowOf(store.contentResolver).registerInputStream(uri, ByteArray(128).inputStream())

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
                            .apply {
                                addRow(arrayOf<Any>("video.mp4", MaxChatAttachmentBytes + 1))
                            }

                    override fun getType(uri: Uri) = "video/mp4"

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
    fun ignoresShareWhenOutsideProjectFirstSendIsInFlight() = check { service, _, model ->
        val sendGate = service.gate()
        service.firstWrite = { request ->
            sendGate.await()
            checkNotNull(
                service.create(
                    ai.okou.android.api.generated.CreateThreadRequest(
                        clientThreadId = request.clientThreadId,
                        eventId = request.chatThreadEventId,
                    ),
                ),
            )
            ai.okou.android.api.generated.AcceptedInput(request.clientThreadId)
        }
        val composer = model(false, identity)
        composer.open(ComposerTarget())
        advanceUntilIdle()
        composer.edit(ComposerTarget(), "First prompt")
        advanceUntilIdle()
        composer.send(ComposerTarget())
        runCurrent()

        composer.receiveShare("Should wait", emptyList())
        runCurrent()
        assertEquals("", composer.uiState.value.entry(ComposerTarget()).text)

        sendGate.complete(Unit)
        advanceUntilIdle()
        val createdId = checkNotNull(composer.uiState.value.entry(ComposerTarget()).createdThreadId)
        assertEquals("", composer.uiState.value.entry(ComposerTarget(threadId = createdId)).text)
    }

    @Test
    fun ignoresShareWhenProjectFirstSendIsInFlight() = check { service, _, model ->
        val sendGate = service.gate()
        service.firstWrite = { request ->
            sendGate.await()
            checkNotNull(
                service.create(
                    ai.okou.android.api.generated.CreateThreadRequest(
                        clientThreadId = request.clientThreadId,
                        eventId = request.chatThreadEventId,
                        projectId = "proj-1",
                    ),
                ),
            )
            ai.okou.android.api.generated.AcceptedInput(request.clientThreadId)
        }
        val projectTarget = ComposerTarget(projectId = "proj-1")
        val composer = model(false, identity)
        composer.open(projectTarget)
        advanceUntilIdle()
        composer.edit(projectTarget, "Project prompt")
        advanceUntilIdle()
        composer.send(projectTarget)
        runCurrent()

        assertFalse(composer.uiState.value.canReceiveShare)
        composer.receiveShare("Should wait", emptyList())
        runCurrent()
        assertEquals("", composer.uiState.value.entry(ComposerTarget()).text)

        sendGate.complete(Unit)
        advanceUntilIdle()
        val createdId = checkNotNull(composer.uiState.value.entry(projectTarget).createdThreadId)
        assertEquals("", composer.uiState.value.entry(ComposerTarget(threadId = createdId)).text)
        assertTrue(composer.uiState.value.canReceiveShare)

        composer.receiveShare("After project send", emptyList())
        advanceUntilIdle()
        assertEquals("After project send", composer.uiState.value.entry(ComposerTarget()).text)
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
                val draftComposer =
                    ViewModelProvider(
                        startupOwner,
                        viewModelFactory {
                            initializer {
                                ChatComposerModel(null, store, identity, { true }, {}, {})
                            }
                        },
                    )[ChatComposerModel::class.java]

                draftComposer.receiveShare("Retained across retirement", listOf(uri))
                startupOwner.clear()
                advanceUntilIdle()
                assertTrue(enteredRead.await(5, TimeUnit.SECONDS))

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
}
