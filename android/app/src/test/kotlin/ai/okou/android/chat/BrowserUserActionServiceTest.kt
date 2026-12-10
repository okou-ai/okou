package ai.okou.android.chat

import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayInputStream
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class BrowserUserActionServiceTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun unknownSafSizeIsProbedAndPreparedUploadHasExactLengthWithoutSessionCredentials() = runTest {
        val bytes = ByteArray(9_000) { (it % 251).toByte() }
        val document = temporary.newFile("example.txt").apply { writeBytes(bytes) }
        ShadowContentResolver.registerProviderInternal(
            "browser-fixture",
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
                            .apply {
                                addRow(arrayOf("example.txt", null))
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
                        ProviderInfo().apply { authority = "browser-fixture" },
                    )
                },
        )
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
        assertArrayEquals(
            arrayOf("image/png", "text/*"),
            browserPickerMimeTypes("image/png, text/*, "),
        )
        assertArrayEquals(arrayOf("*/*"), browserPickerMimeTypes("image/png, .pdf"))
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
}
