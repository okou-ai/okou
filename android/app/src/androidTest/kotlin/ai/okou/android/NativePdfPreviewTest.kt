package ai.okou.android

import ai.okou.android.api.imageVersion
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.pdf.PdfDocument
import android.os.FileObserver
import android.view.*
import androidx.pdf.view.PdfView
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.*
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativePdfPreviewTest {
    @Test
    fun sandboxedPdfLoaderOpensMultiPagePdfInIsolatedProcessAndCachesAcrossSignatureRotation() =
        runNativeCase("native-pdf-preview-failure.png") {
            val auth = preserveAuth()
            preserveAppState()
            val chatFixture = autoClose(ChatListApiFixture())

            val pdfBytes = samplePdfBytes(pageCount = 2)
            val artifacts = ArtifactApiFixture(chatFixture).apply { install() }

            val pdfGrants = AtomicInteger()
            val pdfByteReads = AtomicInteger()
            val pdfRef = "guide00001.pdf"
            val pdfUrl = chatFixture.server.url("/artifact-bytes/release-guide.pdf")
            val cacheKey = imageVersion(artifacts.checklist.id, pdfUrl)

            val probe = app.createPdfReadFile()
            val workingDirectory = checkNotNull(probe.parentFile)
            assertTrue(probe.delete())
            val writerCloses = AtomicInteger()
            val readEvents = AtomicInteger()
            val released = CountDownLatch(1)
            val observer =
                object :
                    FileObserver(
                        workingDirectory,
                        FileObserver.CLOSE_WRITE or FileObserver.ACCESS or FileObserver.DELETE,
                    ) {
                    override fun onEvent(event: Int, path: String?) {
                        if (path == null) return
                        when (event) {
                            FileObserver.CLOSE_WRITE -> writerCloses.incrementAndGet()
                            FileObserver.ACCESS -> readEvents.incrementAndGet()
                            FileObserver.DELETE -> released.countDown()
                        }
                    }
                }
            onCleanup { observer.stopWatching() }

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
                        body.toString().toJsonResponse()
                    }
                    "/api/artifact-references/$pdfRef" -> {
                        val sig = pdfGrants.incrementAndGet()
                        val url = "$pdfUrl?X-Amz-Signature=$sig"
                        """{"artifactId":"${artifacts.checklist.id}","url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url","filename":"release-guide.pdf","contentType":"application/pdf","downloadAllowed":true,"target":{"kind":"file","id":"${artifacts.checklist.id}"}}"""
                            .toJsonResponse()
                    }
                    pdfUrl.encodedPath -> {
                        // Observe the transfer after file setup, before sending any payload bytes.
                        if (pdfByteReads.incrementAndGet() == 1) observer.startWatching()
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/pdf")
                            .setHeader("Content-Length", pdfBytes.size)
                            .setBody(Buffer().write(pdfBytes))
                    }
                    else -> baseHandler(request)
                }
            }

            replace(app::chatService, chatFixture.service)
            auth.state.value = testAuthenticationState()
            val activeScenario = launchWithArtifactJobs()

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
                            latest.set(
                                findPdfView(activity.window.decorView)?.let { view ->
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

            openArtifactFile(artifacts.checklist.title)

            fun PdfViewSnapshot.assertConfigured() {
                assertFalse(saveEnabled)
                assertFalse(saveFromParentEnabled)
                assertTrue(indicatorFillResolved)
                assertTrue(thumbThemeResolved)
            }

            val message = "Real SandboxedPdfLoader opens PDF in isolated process and mounts PdfView"
            val firstOpen = awaitPdfView(message, expectedPages = 2)
            firstOpen.assertConfigured()
            assertEquals(1, pdfByteReads.get())
            assertTrue(released.await(5, TimeUnit.SECONDS))
            assertEquals(1, writerCloses.get())
            assertEquals(0, readEvents.get())
            val cached =
                checkNotNull(app.pdfDiskCache.openSnapshot(cacheKey)).use {
                    it.data.toFile().also { file -> assertArrayEquals(pdfBytes, file.readBytes()) }
                }

            returnToArtifactList()
            clickArtifactRow(artifacts.checklist.title)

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

            assertTrue(app.pdfDiskCache.remove(cacheKey))
            activeScenario.onActivity { activity ->
                val view = checkNotNull(findPdfView(activity.window.decorView))
                val initialZoom = view.zoom
                view.zoom = initialZoom * 1.5f
                assertTrue(view.zoom > initialZoom)
            }
            assertArrayEquals(pdfBytes, cached.readBytes())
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
            for (index in 0 until view.childCount) findPdfView(view.getChildAt(index))?.let {
                return it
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
