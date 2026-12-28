package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.expectFailure
import ai.okou.android.chat.BrowserUserActionFieldKind as FieldKind
import ai.okou.android.chat.BrowserUserActionFileOperation as FileOperation
import ai.okou.android.chat.BrowserUserActionInputType as InputType
import ai.okou.android.chat.BrowserUserActionState as ActionState
import ai.okou.android.share.rejectedPickerUris
import android.content.*
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = BrowserTestApplication::class)
class BrowserUserActionServiceTest : BrowserUserActionModelFixture() {
    @get:Rule val temporary = TemporaryFolder()

    private fun registerFixtureProvider(
        authority: String,
        name: String,
        bytes: ByteArray,
        beforeInspect: () -> Unit = {},
    ) {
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
                    ): MatrixCursor {
                        beforeInspect()
                        return MatrixCursor(
                                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                            )
                            .apply { addRow(arrayOf(name, null)) }
                    }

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
    fun rejectsPrivateFilesAtSelectionAndWhenReopeningForUpload() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val files = BrowserInputFileSource({ context })
        registerFixtureProvider("browser-fixture", "public.txt", byteArrayOf(1))
        val external = "content://browser-fixture/report".toUri()
        for (uri in rejectedPickerUris(context)) {
            expectFailure<BrowserFileRejected> { files.inspect(listOf(uri), multiple = false) }
            expectFailure<BrowserFileRejected> {
                files.inspect(listOf(external, uri), multiple = true)
            }
            val picked = PickedBrowserFile(uri.toString(), "private.png", "image/png", 1L)
            expectFailure<BrowserFileRejected> { files.uploadBody(picked).writeTo(Buffer()) }
        }
    }

    @Test
    fun unknownSafSizeIsProbedAndPreparedUploadHasExactLengthWithoutSessionCredentials() = runTest {
        val bytes = ByteArray(9_000) { (it % 251).toByte() }
        registerFixtureProvider("browser-fixture", "example.txt", bytes)
        BrowserUserActionTestFixture().use { api ->
            MockWebServer().use { storage ->
                storage.enqueue(httpStatusResponse(204))
                api.prepareUrl = storage.url("/upload?signature=fixture").toString()
                val uris = listOf("content://browser-fixture/report".toUri())
                val selected = api.service.inspectFiles(uris, false)
                assertEquals(bytes.size.toLong(), selected.single().size)
                assertEquals("text/plain", selected.single().type)
                api.service.uploadFiles(browserInputRequest, "file", selected)
                val uploaded = storage.requireRequest()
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

    private class HeldFileRead(
        val api: BrowserUserActionTestFixture,
        val model: BrowserUserActionModel,
        val storage: MockWebServer,
    )

    private fun fileField(
        fingerprint: String,
        required: Boolean = true,
        files: List<BrowserUserActionFileInfo> = emptyList(),
    ) =
        browserInputField("file", FieldKind.FILE, InputType.FILE, required = required) {
            it.copy(
                fileSetFingerprint = fingerprint,
                accept = "text/plain",
                multiple = false,
                files = files,
            )
        }

    private suspend fun TestScope.withHeldFileRead(
        vararg fields: BrowserUserActionField,
        uris: List<Uri>,
        beforeRead: (BrowserUserActionModel) -> Unit = {},
        duringRead: HeldFileRead.() -> Unit = {},
        afterRead: suspend HeldFileRead.() -> Unit,
    ) {
        val readEntered = CompletableDeferred<Unit>()
        val releaseRead = CountDownLatch(1)
        MockWebServer().use { storage ->
            withModel(
                configure = { api ->
                    api.prepareUrl = storage.url("/upload?signature=fixture").toString()
                    api.response = browserInputResponse(*fields)
                },
            ) { api, model, changes ->
                val session = HeldFileRead(api, model, storage)
                releaseLatches(releaseRead) {
                    model.open(request)
                    model.settled { it.editor?.form != null }
                    beforeRead(model)
                    api.beforeRead = {
                        readEntered.complete(Unit)
                        assertTrue(releaseRead.await(5, TimeUnit.SECONDS))
                    }
                    changes.emit(ChatChanges(browserUserActionThreads = setOf(request.threadId)))
                    readEntered.await()
                    val op = model.currentEntry(request)?.operation
                    assertEquals(BrowserActionOperation.Reading, op)
                    model.pickFiles(request, "file", uris)
                    session.duringRead()
                    api.beforeRead = {}
                    releaseRead.countDown()
                    session.afterRead()
                }
            }
        }
    }

    @Test
    fun modelQueuesFilePickDuringReadUploadsBeforeApplyAndKeepsDraftOnUploadFailure() = runTest {
        val bytes = "fixture-file".encodeToByteArray()
        registerFixtureProvider("browser-model-fixture", "upload.txt", bytes)
        val fingerprint = "a".repeat(64)
        val uris = listOf("content://browser-model-fixture/upload".toUri())
        withHeldFileRead(
            fileField(fingerprint),
            browserInputField("note", required = false),
            uris = uris,
            duringRead = { model.edit(request, "note", BrowserFieldEdit.Text("keep note")) },
        ) {
            val picked = model.settled {
                val edit = it.editor?.form?.edits?.get("file") as? BrowserFieldEdit.File
                edit?.operation == FileOperation.REPLACE
            }
            val edits = checkNotNull(picked.editor?.form?.edits)
            val actual = (edits["file"] as BrowserFieldEdit.File).files.single().name
            assertEquals("upload.txt", actual)
            assertEquals(BrowserFieldEdit.Text("keep note"), edits["note"])
            storage.enqueue(httpStatusResponse(500))
            model.submit(request)
            val failed = model.settled { it.editor?.problem == BrowserEditorProblem.FileFailed }
            assertNotNull(failed.editor?.form)
            assertTrue(api.requests.none { it.path.orEmpty().endsWith("/apply") })
            val _ = storage.requireRequest()

            storage.enqueue(httpStatusResponse(204))
            model.submit(request)
            model.settled { it.followup == FollowupState.Sent }
            val uploaded = storage.requireRequest()
            assertEquals("PUT", uploaded.method)
            assertArrayEquals(bytes, uploaded.body.readByteArray())
            assertEquals(2, storage.requestCount)
            val paths = api.requests.mapNotNull { it.requestUrl?.encodedPath }
            val lastPrepare = paths.indexOfLast { it.endsWith("/files/prepare") }
            val applyIndex = paths.indexOfLast { it.endsWith("/apply") }
            assertTrue(lastPrepare in 0 until applyIndex)
            val applied = api.requests.single { it.path.orEmpty().endsWith("/apply") }
            val root = Json.parseToJsonElement(applied.body.readUtf8()).jsonObject
            val values = root.getValue("values").jsonArray
            val byKey = values.associateBy { it.jsonObject.getValue("key").jsonPrimitive.content }
            val fileValue = byKey.getValue("file").jsonObject
            assertEquals("replace", fileValue.getValue("operation").jsonPrimitive.content)
            val fileEntry = fileValue.getValue("files").jsonArray.single().jsonObject
            assertEquals("upload.txt", fileEntry.getValue("name").jsonPrimitive.content)
            val noteValue = byKey.getValue("note").jsonObject
            assertEquals("keep note", noteValue.getValue("value").jsonPrimitive.content)
        }
    }

    @Test
    fun newerClearOrKeepDuringHeldReadSupersedesQueuedFilePick() = runTest {
        val bytes = "fixture-file".encodeToByteArray()
        registerFixtureProvider("browser-supersede-fixture", "upload.txt", bytes)
        val fingerprint = "a".repeat(64)
        val existing = listOf(BrowserUserActionFileInfo("old.txt", "text/plain", 9L))
        val uris = listOf("content://browser-supersede-fixture/upload".toUri())
        val cases = listOf(FileOperation.CLEAR to "clear", FileOperation.KEEP to "keep")
        for ((latest, expectedWire) in cases) {
            withHeldFileRead(
                fileField(fingerprint, required = false, files = existing),
                uris = uris,
                beforeRead = {
                    if (latest == FileOperation.KEEP) {
                        it.edit(request, "file", BrowserFieldEdit.File(FileOperation.CLEAR))
                    }
                },
                duringRead = { model.edit(request, "file", BrowserFieldEdit.File(latest)) },
            ) {
                val settled = model.settled { true }
                val actualEdit = settled.editor?.form?.edits?.get("file")
                assertEquals(BrowserFieldEdit.File(latest), actualEdit)
                model.submit(request)
                model.settled { it.followup == FollowupState.Sent }
                assertEquals(0, storage.requestCount)
                val paths = api.requests.mapNotNull { it.requestUrl?.encodedPath }
                assertTrue(paths.none { it.endsWith("/files/prepare") })
                val applied = api.requests.single { it.path.orEmpty().endsWith("/apply") }
                val root = Json.parseToJsonElement(applied.body.readUtf8()).jsonObject
                val fileValue = root.getValue("values").jsonArray.single().jsonObject
                assertEquals("file", fileValue.getValue("key").jsonPrimitive.content)
                assertEquals(expectedWire, fileValue.getValue("operation").jsonPrimitive.content)
                assertTrue(fileValue.getValue("files").jsonArray.isEmpty())
            }
        }
    }

    @Test
    fun queuedFilePickIsClearedOnDismissAndTerminalRead() = runTest {
        val bytes = "fixture-file".encodeToByteArray()
        registerFixtureProvider("browser-cleanup-fixture", "upload.txt", bytes)
        val fingerprint = "a".repeat(64)
        val existing = listOf(BrowserUserActionFileInfo("old.txt", "text/plain", 9L))
        val uris = listOf("content://browser-cleanup-fixture/upload".toUri())
        val field = fileField(fingerprint, required = false, files = existing)

        withHeldFileRead(field, uris = uris, duringRead = { assertTrue(model.dismiss(request)) }) {
            model.settled { it.editor == null }
            model.open(request)
            val reopened = model.settled { it.editor?.form != null }
            assertTrue(checkNotNull(reopened.editor?.form).edits.isEmpty())
            assertEquals(0, storage.requestCount)
            val paths = api.requests.mapNotNull { it.requestUrl?.encodedPath }
            assertTrue(paths.none { it.endsWith("/files/prepare") })
            assertTrue(paths.none { it.endsWith("/apply") })
        }

        val staleState = ActionState.STALE
        withHeldFileRead(
            field,
            uris = uris,
            duringRead = { api.response = api.response.copy(state = staleState) },
        ) {
            val stale = model.settled { it.action?.state == staleState }
            assertNull(stale.editor)
            assertEquals(0, storage.requestCount)
            val paths = api.requests.mapNotNull { it.requestUrl?.encodedPath }
            assertTrue(paths.none { it.endsWith("/files/prepare") })
            assertTrue(paths.none { it.endsWith("/apply") })
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancelDuringFileInspectionPreemptsQueuedResyncAndUploadStaysProtected() = runTest {
        val bytes = "fixture-file".encodeToByteArray()
        val fingerprint = "a".repeat(64)
        val fileField =
            browserInputField("file", FieldKind.FILE, InputType.FILE) {
                it.copy(
                    fileSetFingerprint = fingerprint,
                    accept = "text/plain",
                    multiple = false,
                    files = emptyList(),
                )
            }
        val inspectEntered = CompletableDeferred<Unit>()
        val releaseInspect = CountDownLatch(1)
        val readGate = CountDownLatch(1)
        registerFixtureProvider("browser-cancel-inspect-fixture", "held.txt", bytes) {
            inspectEntered.complete(Unit)
            releaseInspect.await(5, TimeUnit.SECONDS)
        }
        withModel(configure = { it.response = browserInputResponse(fileField) }) {
            api,
            model,
            changes ->
            releaseLatches(releaseInspect, readGate) {
                model.open(request)
                model.settled { it.editor?.form != null }
                val readsBefore = api.requests.count { it.method == "GET" }
                api.beforeRead = { check(readGate.await(5, TimeUnit.SECONDS)) }
                val uris = listOf("content://browser-cancel-inspect-fixture/held".toUri())
                model.pickFiles(request, "file", uris)
                inspectEntered.await()
                changes.emit(ChatChanges(resync = true))
                runCurrent()
                model.cancel(request)
                val cancelling = checkNotNull(model.currentEntry(request))
                assertNull(cancelling.editor)
                assertEquals(BrowserActionOperation.Cancelling, cancelling.operation)
                val settled = model.settled {
                    it.action?.state == ActionState.CANCELLED && it.followup == FollowupState.Sent
                }
                assertEquals(ActionState.CANCELLED, settled.action?.state)
                assertEquals(ActionState.CANCELLED, api.response.state)
                assertEquals(1, api.requests.count { it.path.orEmpty().endsWith("/cancel") })
                assertEquals(readsBefore, api.requests.count { it.method == "GET" })
                val expectedId = listOf(api.response.callbackIds.cancellation.clientEventId)
                assertEquals(expectedId, api.continuation.sends.map { it.actionId })
            }
        }
        val uploadEntered = CompletableDeferred<Unit>()
        val releaseUpload = CountDownLatch(1)
        registerFixtureProvider("browser-cancel-upload-fixture", "upload-held.txt", bytes)
        MockWebServer().use { storage ->
            storage.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        uploadEntered.complete(Unit)
                        check(releaseUpload.await(5, TimeUnit.SECONDS))
                        return httpStatusResponse(204)
                    }
                }
            withModel(
                configure = { api ->
                    api.prepareUrl = storage.url("/upload?signature=fixture").toString()
                    api.response = browserInputResponse(fileField)
                },
            ) { api, model, _ ->
                releaseLatches(releaseUpload) {
                    model.open(request)
                    model.settled { it.editor?.form != null }
                    val uris = listOf("content://browser-cancel-upload-fixture/upload".toUri())
                    model.pickFiles(request, "file", uris)
                    model.settled {
                        val edit = it.editor?.form?.edits?.get("file") as? BrowserFieldEdit.File
                        edit?.operation == FileOperation.REPLACE
                    }
                    model.submit(request)
                    uploadEntered.await()
                    model.cancel(request)
                    val uploading = checkNotNull(model.currentEntry(request))
                    assertNotNull(uploading.editor)
                    assertEquals(BrowserActionOperation.Uploading, uploading.operation)
                    releaseUpload.countDown()
                    val settled = model.settled { it.followup == FollowupState.Sent }
                    assertEquals(ActionState.SUCCEEDED, settled.action?.state)
                    assertEquals(0, api.requests.count { it.path.orEmpty().endsWith("/cancel") })
                    assertEquals(1, api.requests.count { it.path.orEmpty().endsWith("/apply") })
                }
            }
        }
    }
}
