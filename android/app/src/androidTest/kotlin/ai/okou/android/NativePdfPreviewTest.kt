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
import androidx.test.ext.junit.runners.AndroidJUnit4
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

@RunWith(AndroidJUnit4::class)
class NativePdfPreviewTest {
    @Test
    fun sandboxedPdfLoaderOpensMultiPagePdfInIsolatedProcessAndCachesAcrossSignatureRotation() =
        runNativeCase("native-pdf-preview-failure.png") {
            val auth = preserveAuth()
            val oldChats = app.chatService
            onCleanup { app.chatService = oldChats }
            preserveAppState()
            val chatFixture = ChatListApiFixture()
            onCleanup { chatFixture.close() }

            val pdfBytes = samplePdfBytes(pageCount = 2)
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
            var scenario: ActivityScenario<MainActivity>? = null
            var jobs: List<Job> = emptyList()
            onCleanup { runBlocking { withTimeout(10_000) { jobs.forEach { it.join() } } } }
            onCleanup { scenario?.close() }

            scenario = ActivityScenario.launch(MainActivity::class.java)
            val activeScenario = checkNotNull(scenario)

            fun text(value: String) = checkNotNull(device.waitObject(app.pkgText(value)))
            fun text(id: Int) = checkNotNull(device.waitObject(app.pkgText(id)))
            fun desc(id: Int) = checkNotNull(device.waitObject(app.pkgDesc(id)))
            fun awaitPdfView(
                description: String,
                expectedPages: Int,
                minGrants: Int = 1,
                previousViewIdentity: Int? = null,
            ): PdfViewSnapshot {
                val latest = AtomicReference<PdfViewSnapshot?>(null)
                val ready =
                    device.waitFor(timeoutMs = 15_000) {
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
                                        saveFromParentEnabled = view.isSaveFromParentEnabled,
                                        indicatorFillResolved =
                                            bg?.color != null && !bg.canApplyTheme(),
                                        thumbThemeResolved =
                                            !view.fastScrollVerticalThumbDrawable.canApplyTheme(),
                                    )
                                },
                            )
                        }
                        latest.get()?.takeIf {
                            pdfGrants.get() >= minGrants &&
                                it.viewIdentity != previousViewIdentity &&
                                it.pageCount == expectedPages &&
                                it.attachedAndSized
                        }
                    }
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

            desc(R.string.chat_search_workspace).click()
            text(R.string.chat_search_artifacts).click()
            desc(ArtifactsR.string.artifact_type_filter).click()
            text(ArtifactsR.string.artifact_filter_files).click()
            text(artifacts.checklist.title).click()

            fun PdfViewSnapshot.assertConfigured() {
                assertFalse(saveEnabled)
                assertFalse(saveFromParentEnabled)
                assertTrue(indicatorFillResolved)
                assertTrue(thumbThemeResolved)
            }

            val firstOpen =
                awaitPdfView(
                    "Real SandboxedPdfLoader opens PDF in isolated process and mounts PdfView",
                    expectedPages = 2,
                )
            firstOpen.assertConfigured()
            assertEquals(1, pdfByteReads.get())
            assertNotNull(
                app.pdfDiskCache.directory.toFile().listFiles()?.firstOrNull { it.length() > 0L },
            )

            desc(R.string.artifact_return_list).click()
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
            secondOpen.assertConfigured()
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
