package ai.okou.android.chat

import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.BrowserUserActionApplyRequestValuesItemVariant7Operation as FileOperation
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemControlInputType as InputType
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemFieldKind as FieldKind
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.net.toUri
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayInputStream
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class BrowserUserActionServiceTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun registerFixtureProvider(authority: String, name: String, bytes: ByteArray) {
        val document = temporary.newFile(name).apply { writeBytes(bytes) }
        ShadowContentResolver.registerProviderInternal(
            authority,
            object : ContentProvider() {
                    override fun onCreate() = true

                    override fun getType(uri: Uri) = "TEXT/PLAIN"

                    override fun query(
                        uri: Uri,
                        projection: Array<out String>?,
                        selection: String?,
                        selectionArgs: Array<out String>?,
                        sortOrder: String?,
                    ) =
                        MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
                            .apply { addRow(arrayOf(name, null)) }

                    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
                        ParcelFileDescriptor.open(document, ParcelFileDescriptor.MODE_READ_ONLY)

                    override fun delete(
                        uri: Uri,
                        selection: String?,
                        selectionArgs: Array<out String>?,
                    ) = error("Unexpected delete")

                    override fun insert(uri: Uri, values: ContentValues?) =
                        error("Unexpected insert")

                    override fun update(
                        uri: Uri,
                        values: ContentValues?,
                        selection: String?,
                        selectionArgs: Array<out String>?,
                    ) = error("Unexpected update")
                }
                .apply {
                    attachInfo(
                        ApplicationProvider.getApplicationContext(),
                        ProviderInfo().apply { this.authority = authority },
                    )
                },
        )
    }

    @Test
    fun unknownSafSizeIsProbedAndPreparedUploadHasExactLengthWithoutSessionCredentials() = runTest {
        val bytes = ByteArray(9_000) { (it % 251).toByte() }
        registerFixtureProvider("browser-fixture", "example.txt", bytes)
        BrowserUserActionFixture().use { api ->
            MockWebServer().use { storage ->
                storage.enqueue(MockResponse().setResponseCode(204))
                api.prepareUrl = storage.url("/upload?signature=fixture").toString()
                val selected =
                    api.service.inspectFiles(
                        listOf("content://browser-fixture/report".toUri()),
                        false,
                    )
                assertEquals(bytes.size.toLong(), selected.single().size)
                assertEquals("text/plain", selected.single().type)
                api.service.uploadFiles(browserInputRequest, "file", selected)
                val uploaded = checkNotNull(storage.takeRequest(5, TimeUnit.SECONDS))
                assertEquals("PUT", uploaded.method)
                assertEquals("application/octet-stream", uploaded.getHeader("Content-Type"))
                assertEquals(bytes.size.toString(), uploaded.getHeader("Content-Length"))
                assertNull(uploaded.getHeader("Authorization"))
                assertNull(uploaded.getHeader("Cookie"))
                assertNull(uploaded.getHeader("X-Client-Type"))
                assertArrayEquals(bytes, uploaded.body.readByteArray())
                val prepared =
                    Json.parseToJsonElement(api.requests.single().body.readUtf8()).jsonObject
                assertEquals(bytes.size.toString(), prepared.getValue("size").jsonPrimitive.content)
            }
        }
    }

    @Test
    fun exactByteCopyRejectsBothTruncatedAndExpandedFiles() {
        assertEquals(0L, countBrowserBytes(ByteArrayInputStream(byteArrayOf()), 0))
        assertThrows(BrowserFileRejected::class.java) {
            countBrowserBytes(ByteArrayInputStream(ByteArray(3)), 2)
        }
        assertThrows(BrowserFileRejected::class.java) {
            copyExactBrowserBytes(ByteArrayInputStream(ByteArray(2)), 3) { _, _ -> }
        }
        assertThrows(BrowserFileRejected::class.java) {
            copyExactBrowserBytes(ByteArrayInputStream(ByteArray(3)), 2) { _, _ -> }
        }
        assertThrows(InterruptedIOException::class.java) {
            copyExactBrowserBytes(ByteArrayInputStream(ByteArray(2)), 2, isActive = { false }) {
                _,
                _ ->
            }
        }
    }

    @Test
    fun documentPickerResolvesMimeTypesAndExtensionsTogether() {
        assertArrayEquals(
            arrayOf("image/png", "text/*"),
            browserPickerMimeTypes("image/png, text/*, "),
        )
        assertArrayEquals(
            listOfNotNull(
                    "image/png",
                    "application/pdf",
                    "text/csv",
                    MimeTypeMap.getSingleton().getMimeTypeFromExtension("csv"),
                )
                .distinct()
                .toTypedArray(),
            browserPickerMimeTypes("image/png, .PDF, .csv, application/pdf"),
        )
        assertArrayEquals(arrayOf("*/*"), browserPickerMimeTypes("image/png,.unknown-extension"))
        assertArrayEquals(arrayOf("*/*"), browserPickerMimeTypes(""))
    }

    @Test
    fun rejectsDisallowedUploadUrlsAndDuplicateResponseKeys() = runTest {
        BrowserUserActionFixture().use { api ->
            api.prepareUrl = "http://storage.example.test/upload"
            val picked = PickedBrowserFile("content://browser-fixture/doc", "doc.txt", "", 1L)
            try {
                api.service.uploadFiles(browserInputRequest, "file", listOf(picked))
                fail("Expected IncompatibleResponse for non-HTTPS upload URL")
            } catch (_: ApiFailure.IncompatibleResponse) {}
            api.response =
                browserInputResponse(
                    fields = listOf(browserInputField("dup"), browserInputField("dup")),
                )
            try {
                api.service.read(browserInputRequest)
                fail("Expected IncompatibleResponse for duplicate field keys")
            } catch (_: ApiFailure.IncompatibleResponse) {}
        }
    }

    @Test
    fun modelQueuesFilePickDuringReadUploadsBeforeApplyAndKeepsDraftOnUploadFailure() = runTest {
        val bytes = "fixture-file".encodeToByteArray()
        registerFixtureProvider("browser-model-fixture", "upload.txt", bytes)
        val fingerprint = "a".repeat(64)
        val readEntered = CompletableDeferred<Unit>()
        val releaseRead = CountDownLatch(1)
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        var scopeJob: Job? = null
        try {
            BrowserUserActionFixture().use { api ->
                MockWebServer().use { storage ->
                    api.prepareUrl = storage.url("/upload?signature=fixture").toString()
                    api.response =
                        browserInputResponse(
                            fields =
                                listOf(
                                    browserInputField("file", FieldKind.FILE, InputType.FILE) {
                                        it.copy(
                                            fileSetFingerprint = fingerprint,
                                            accept = "text/plain",
                                            multiple = false,
                                            files = emptyList(),
                                        )
                                    },
                                ),
                        )
                    val changes = MutableSharedFlow<ChatChanges>()
                    val cards =
                        ConversationActionCards.forTesting(changes) { scope ->
                            ConversationActionCardStores(
                                browserUserActions =
                                    BrowserUserActionModel(
                                        api.service,
                                        api.composer.service,
                                        {},
                                        { throw it },
                                        scope,
                                    ),
                            )
                        }
                    scopeJob = checkNotNull(cards.viewModelScope.coroutineContext[Job])
                    store.put("cards", cards)
                    val model = checkNotNull(cards.browserUserActions)
                    suspend fun settled(check: (BrowserActionEntry) -> Boolean) =
                        checkNotNull(
                            model.observe(browserInputRequest).first {
                                it != null && it.operation == null && check(it)
                            },
                        )
                    try {
                        model.mount(browserInputRequest)
                        model.activate(browserInputRequest)
                        settled { it.action != null }
                        model.open(browserInputRequest, "card")
                        settled { it.editor?.form != null }
                        api.beforeRead = {
                            readEntered.complete(Unit)
                            assertTrue(releaseRead.await(5, TimeUnit.SECONDS))
                        }
                        changes.emit(
                            ChatChanges(
                                browserUserActionThreads = setOf(browserInputRequest.threadId),
                            ),
                        )
                        readEntered.await()
                        model.pickFiles(
                            browserInputRequest,
                            "file",
                            listOf("content://browser-model-fixture/upload".toUri()),
                        )
                        releaseRead.countDown()
                        val picked = settled {
                            val edit = it.editor?.form?.edits?.get("file") as? BrowserFieldEdit.File
                            edit?.operation == FileOperation.REPLACE
                        }
                        assertEquals(
                            "upload.txt",
                            (picked.editor?.form?.edits?.get("file") as BrowserFieldEdit.File)
                                .files
                                .single()
                                .name,
                        )
                        storage.enqueue(MockResponse().setResponseCode(500))
                        model.submit(browserInputRequest)
                        val failed = settled {
                            it.editor?.problem == BrowserEditorProblem.FileFailed
                        }
                        assertNotNull(failed.editor?.form)
                        assertTrue(api.requests.none { it.path.orEmpty().endsWith("/apply") })
                        assertNotNull(storage.takeRequest(5, TimeUnit.SECONDS))

                        storage.enqueue(MockResponse().setResponseCode(204))
                        model.submit(browserInputRequest)
                        settled { it.followup == FollowupState.Sent }
                        val uploaded = checkNotNull(storage.takeRequest(5, TimeUnit.SECONDS))
                        assertEquals("PUT", uploaded.method)
                        assertArrayEquals(bytes, uploaded.body.readByteArray())
                        val paths = api.requests.mapNotNull { it.requestUrl?.encodedPath }
                        val lastPrepare = paths.indexOfLast { it.endsWith("/files/prepare") }
                        val applyIndex = paths.indexOfLast { it.endsWith("/apply") }
                        assertTrue(lastPrepare in 0 until applyIndex)
                    } finally {
                        releaseRead.countDown()
                        store.clear()
                    }
                }
            }
        } finally {
            store.clear()
            scopeJob?.join()
            Dispatchers.resetMain()
        }
    }
}
