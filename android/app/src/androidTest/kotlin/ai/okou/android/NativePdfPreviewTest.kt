package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.feature.artifacts.R as ArtifactsR
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfDocument
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.pdf.view.PdfView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class NativePdfPreviewTest {
    @Test
    fun sandboxedPdfLoaderOpensMultiPagePdfInIsolatedProcessAndCachesAcrossSignatureRotation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val auth = app.authentication as TestAuthentication
        val oldAuth = auth.state.value
        val oldChats = app.chatService
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)

        val pdfBytes = samplePdfBytes(pageCount = 2)
        val chatFixture = ChatListApiFixture()
        val artifacts = ArtifactApiFixture(chatFixture).apply { install() }

        val pdfGrants = AtomicInteger()
        val pdfByteReads = AtomicInteger()
        val pdfRef = "guide00001.pdf"

        val baseHandler = chatFixture.commandResponse
        chatFixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/artifacts/catalog/${artifacts.checklist.id}" -> {
                    val response = baseHandler(request)
                    val body = JSONObject(checkNotNull(response?.getBody()).readUtf8())
                    body.getJSONObject("file").apply {
                        put("filename", "release-guide.pdf")
                        put("contentType", "application/pdf")
                        put("size", pdfBytes.size)
                        put("url", "/artifacts/$pdfRef")
                    }
                    jsonResponse(body.toString())
                }
                "/api/artifact-references/$pdfRef" -> {
                    val sig = pdfGrants.incrementAndGet()
                    val url =
                        chatFixture.server
                            .url("/artifact-bytes/release-guide.pdf?X-Amz-Signature=$sig")
                            .toString()
                    jsonResponse(
                        """{"artifactId":"${artifacts.checklist.id}","url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url","filename":"release-guide.pdf","contentType":"application/pdf","downloadAllowed":true,"target":{"kind":"file","id":"${artifacts.checklist.id}"}}""",
                    )
                }
                "/artifact-bytes/release-guide.pdf" -> {
                    pdfByteReads.incrementAndGet()
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/pdf")
                        .setHeader("Content-Length", pdfBytes.size)
                        .setBody(Buffer().write(pdfBytes))
                }
                else -> baseHandler(request)
            }
        }

        app.chatService = chatFixture.service
        auth.state.value = testAuthenticationState()
        val device = UiDevice.getInstance(instrumentation)
        var scenario: ActivityScenario<MainActivity>? = null
        var jobs: List<Job> = emptyList()
        val failures = mutableListOf<Throwable>()

        try {
            scenario = ActivityScenario.launch(MainActivity::class.java)
            val activeScenario = checkNotNull(scenario)

            fun text(value: String) =
                checkNotNull(
                    device.wait(Until.findObject(By.pkg(app.packageName).text(value)), 10_000),
                )
            fun desc(value: String) =
                checkNotNull(
                    device.wait(Until.findObject(By.pkg(app.packageName).desc(value)), 10_000),
                )
            fun awaitPdfView(
                description: String,
                expectedPages: Int,
                minGrants: Int = 1,
                previousViewIdentity: Int? = null,
            ): PdfViewSnapshot {
                val latest = AtomicReference<PdfViewSnapshot?>(null)
                val ready =
                    device.wait(
                        object : Condition<UiDevice, PdfViewSnapshot?> {
                            override fun apply(device: UiDevice): PdfViewSnapshot? {
                                activeScenario.onActivity { activity ->
                                    val pdfView = findPdfView(activity.window.decorView)
                                    latest.set(
                                        pdfView?.let { view ->
                                            val bg =
                                                view.fastScrollPageIndicatorBackgroundDrawable
                                                    as? GradientDrawable
                                            PdfViewSnapshot(
                                                viewIdentity = System.identityHashCode(view),
                                                pageCount = view.pdfDocument?.pageCount ?: 0,
                                                attachedAndSized =
                                                    view.isAttachedToWindow &&
                                                        view.width > 0 &&
                                                        view.height > 0,
                                                saveEnabled = view.isSaveEnabled,
                                                saveFromParentEnabled =
                                                    view.isSaveFromParentEnabled,
                                                indicatorFillResolved =
                                                    bg?.color != null && !bg.canApplyTheme(),
                                                thumbThemeResolved =
                                                    !view.fastScrollVerticalThumbDrawable
                                                        .canApplyTheme(),
                                            )
                                        },
                                    )
                                }
                                val snapshot = latest.get()
                                return snapshot?.takeIf {
                                    pdfGrants.get() >= minGrants &&
                                        it.viewIdentity != previousViewIdentity &&
                                        it.pageCount == expectedPages &&
                                        it.attachedAndSized
                                }
                            }
                        },
                        15_000,
                    )
                if (ready != null) return ready
                throw AssertionError(
                    "$description; snapshot=${latest.get()} pdfGrants=${pdfGrants.get()} pdfReads=${pdfByteReads.get()}",
                )
            }

            device.awaitChatList(app)
            activeScenario.onActivity {
                val ready =
                    checkNotNull(
                        ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                    )
                jobs =
                    listOfNotNull(
                        ready.chats.viewModelScope.coroutineContext[Job],
                        ready.artifacts.viewModelScope.coroutineContext[Job],
                        ready.chatArtifacts.viewModelScope.coroutineContext[Job],
                    )
            }

            desc(app.getString(R.string.chat_search_workspace)).click()
            text(app.getString(R.string.chat_search_artifacts)).click()
            desc(app.getString(ArtifactsR.string.artifact_type_filter)).click()
            text(app.getString(ArtifactsR.string.artifact_filter_files)).click()
            text(artifacts.checklist.title).click()

            val firstOpen =
                awaitPdfView(
                    "Real SandboxedPdfLoader opens PDF in isolated process and mounts PdfView",
                    expectedPages = 2,
                )
            assertFalse(firstOpen.saveEnabled)
            assertFalse(firstOpen.saveFromParentEnabled)
            assertTrue(firstOpen.indicatorFillResolved)
            assertTrue(firstOpen.thumbThemeResolved)
            assertEquals(1, pdfByteReads.get())
            assertNotNull(
                app.pdfDiskCache.directory.toFile().listFiles()?.firstOrNull { it.length() > 0L },
            )

            desc(app.getString(R.string.artifact_return_list)).click()
            text(artifacts.checklist.title).click()

            val secondOpen =
                awaitPdfView(
                    "Reopened PDF after presigned URL rotation renders from pdf_cache",
                    expectedPages = 2,
                    minGrants = 2,
                    previousViewIdentity = firstOpen.viewIdentity,
                )
            assertTrue(pdfGrants.get() >= 2)
            assertEquals(1, pdfByteReads.get())
            assertFalse(secondOpen.saveEnabled)
            assertFalse(secondOpen.saveFromParentEnabled)
            assertTrue(secondOpen.indicatorFillResolved)
            assertTrue(secondOpen.thumbThemeResolved)
        } catch (failure: Throwable) {
            failures += failure
            try {
                takeScreenshot().writeToTestStorage("native-pdf-preview-failure.png")
            } catch (diagnostic: Throwable) {
                failure.addSuppressed(diagnostic)
            }
        } finally {
            for (cleanup in
                listOf<() -> Unit>(
                    { scenario?.close() },
                    { runBlocking { withTimeout(10_000) { jobs.forEach { it.join() } } } },
                    { chatFixture.close() },
                    { cache.restore() },
                    { app.restoreApiPreferences(preferences) },
                    {
                        app.chatService = oldChats
                        auth.state.value = oldAuth
                    },
                )) try {
                cleanup()
            } catch (failure: Throwable) {
                failures += failure
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private data class PdfViewSnapshot(
        val viewIdentity: Int,
        val pageCount: Int,
        val attachedAndSized: Boolean,
        val saveEnabled: Boolean,
        val saveFromParentEnabled: Boolean,
        val indicatorFillResolved: Boolean,
        val thumbThemeResolved: Boolean,
    )

    private fun findPdfView(view: View): PdfView? {
        if (view is PdfView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findPdfView(view.getChildAt(index))?.let {
                    return it
                }
            }
        }
        return null
    }

    private fun samplePdfBytes(pageCount: Int): ByteArray {
        val document = PdfDocument()
        try {
            val paint =
                Paint().apply {
                    color = Color.BLACK
                    textSize = 24f
                }
            for (pageNumber in 1..pageCount) {
                val pageInfo = PdfDocument.PageInfo.Builder(612, 792, pageNumber).create()
                val page = document.startPage(pageInfo)
                page.canvas.drawText("Okou Android PDF test page $pageNumber", 72f, 120f, paint)
                document.finishPage(page)
            }
            return ByteArrayOutputStream().use { output ->
                document.writeTo(output)
                output.toByteArray()
            }
        } finally {
            document.close()
        }
    }
}
