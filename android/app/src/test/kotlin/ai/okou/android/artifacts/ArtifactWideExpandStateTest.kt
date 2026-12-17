package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.ChatListApiFixture
import ai.okou.android.FakeMediaPlayerRegistry
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceTwoPaneLayout
import ai.okou.android.state.ArtifactPageState
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidedValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.width
import androidx.core.view.allViews
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.pdf.PdfPasswordException
import androidx.pdf.view.PdfView
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w1000dp-h800dp", application = TestOkouApplication::class)
class ArtifactWideExpandStateTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun sequenceWideCollapsePreservesReadingScrollAndHidesListPaneWhileExpanded() {
        withTwoPaneSequence(
            configure = { api, fixture ->
                val longBody =
                    (1..40).joinToString("\n\n") { index ->
                        "Paragraph ${index.toString().padStart(2, '0')}: " +
                            "Detailed release readiness notes covering validation and rollout."
                    }
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath == "/artifact-bytes/summary") {
                        MockResponse().setBody(longBody)
                    } else previous(request)
                }
                listOf(
                    ArtifactItem(
                        fixture.summary.id,
                        fixture.summary.title,
                        ArtifactKind.File,
                        null,
                    ),
                    ArtifactItem(
                        fixture.checklist.id,
                        fixture.checklist.title,
                        ArtifactKind.File,
                        null,
                    ),
                )
            },
        ) { _ ->
            compose.waitUntilExactlyOneExists(hasText("Paragraph 01", substring = true), 5_000)
            val preview = compose.onNodeWithTag("artifact_preview")
            val paneWidth = preview.getUnclippedBoundsInRoot().width
            compose.onNodeWithText("Workspace list item").assertIsDisplayed()

            val verticalScroll =
                SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
            val scrollable =
                compose.onNode(verticalScroll and hasAnyAncestor(hasTestTag("artifact_preview")))
            fun scrollOffset(): Float =
                scrollable
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.VerticalScrollAxisRange]
                    .value()

            scrollable.performSemanticsAction(SemanticsActions.ScrollBy) {
                assertTrue(it(0f, 300f))
            }
            val beforeExpand = scrollOffset()
            assertTrue("Expected document to scroll before expand", beforeExpand > 0f)

            expandPreview(preview, paneWidth)
            compose.onNodeWithText("Workspace list item").assertDoesNotExist()
            assertEquals(beforeExpand, scrollOffset(), 1f)

            scrollable.performSemanticsAction(SemanticsActions.ScrollBy) {
                assertTrue(it(0f, 300f))
            }
            val expandedOffset = scrollOffset()
            assertTrue(
                "Expected document to scroll further while expanded",
                expandedOffset > beforeExpand,
            )

            collapsePreview(preview, paneWidth)
            compose.onNodeWithText("Workspace list item").assertIsDisplayed()
            assertEquals(expandedOffset, scrollOffset(), 1f)
        }
    }

    @Test
    fun sequenceWideExpandAndCollapsePreservesUnlockedPdfDocumentAndView() {
        val pdfFile = temporary.newFile("locked.pdf").apply { writeText("%PDF-1.7") }
        val handle = FakePdfDocumentHandle(Uri.fromFile(pdfFile))
        val openCount = AtomicInteger(0)
        val opener = PdfDocumentOpener { _, _, password ->
            if (password == "open-sesame") {
                openCount.incrementAndGet()
                handle.document
            } else {
                throw PdfPasswordException("Password required")
            }
        }
        val pdfId = "10000000-1000-4000-8000-000000000077"
        withTwoPaneSequence(
            locals =
                arrayOf(
                    LocalPdfDocumentOpener provides opener,
                    LocalPdfPasswordUnlockSupported provides true,
                ),
            beforeContent = { attachRobolectricDisplay(compose.activity) },
            configure = { api, fixture ->
                val pdfUrl = api.server.url("/artifact-bytes/locked-report.pdf").toString()
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifacts/catalog/$pdfId" ->
                            MockResponse()
                                .setHeader("Content-Type", "application/json")
                                .setBody(
                                    """{"id":"$pdfId","kind":"file","title":"Locked report.pdf","thumbnail":null,"createdAt":"2026-12-14T08:00:00.000Z","updatedAt":"2026-12-14T08:30:00.000Z","sourceChatThreadId":"thread-1","file":{"id":"file-pdf-1","filename":"locked-report.pdf","contentType":"application/pdf","size":1024,"url":"$pdfUrl","previewImageUrl":null}}""",
                                )
                        "/artifact-bytes/locked-report.pdf" ->
                            MockResponse()
                                .setHeader("Content-Type", "application/pdf")
                                .setBody("%PDF-1.7 locked")
                        else -> previous(request)
                    }
                }
                listOf(
                    ArtifactItem(pdfId, "Locked report.pdf", ArtifactKind.Pdf, null),
                    ArtifactItem(fixture.image.id, fixture.image.title, ArtifactKind.Image, null),
                )
            },
        ) { _ ->
            compose.waitUntilExactlyOneExists(hasText("Password required"), 5_000)
            compose.onNodeWithTag("artifact_pdf_password_input").performTextInput("open-sesame")
            compose.onNodeWithText("Unlock").performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("artifact_pdf_surface"), 5_000)
            compose.onNodeWithText("Password required").assertDoesNotExist()

            val preview = compose.onNodeWithTag("artifact_preview")
            val paneWidth = preview.getUnclippedBoundsInRoot().width
            val initialPdfView =
                checkNotNull(compose.runOnIdle { findPdfView(compose.activity.window.decorView) })
            fun assertPdfIntact() {
                compose.onNodeWithText("Password required").assertDoesNotExist()
                assertEquals(1, openCount.get())
                assertEquals(0, handle.closeCount.get())
                assertSame(
                    initialPdfView,
                    compose.runOnIdle { findPdfView(compose.activity.window.decorView) },
                )
            }
            assertPdfIntact()
            expandPreview(preview, paneWidth)
            assertPdfIntact()
            collapsePreview(preview, paneWidth)
            assertPdfIntact()
        }
    }

    @Test
    fun sequenceWideExpandPreservesVideoAndPresentationAndSystemBackCollapsesFirst() {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val players = FakeMediaPlayerRegistry()
        app.mediaPlayerFactory = players.factory()
        val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
        var onBackCount = 0
        try {
            withTwoPaneSequence(
                includeVideo = true,
                locals = arrayOf(LocalLifecycleOwner provides lifecycle),
                onBack = { onBackCount++ },
                detailOverlay = { LiveDestinationBackHandler(onBack = { onBackCount++ }) },
                configure = { _, fixture ->
                    listOf(
                        ArtifactItem(
                            fixture.video.id,
                            fixture.video.title,
                            ArtifactKind.Video,
                            null,
                        ),
                        ArtifactItem(
                            fixture.slides.id,
                            fixture.slides.title,
                            ArtifactKind.Presentation,
                            null,
                        ),
                    )
                },
            ) { fixture ->
                compose.waitUntilExactlyOneExists(hasContentDescription("Play"), 5_000)
                val preview = compose.onNodeWithTag("artifact_preview")
                val paneWidth = preview.getUnclippedBoundsInRoot().width
                compose.onNodeWithContentDescription("Play").performClick()
                val initialPlayer = checkNotNull(compose.runOnIdle { players.current })
                compose.runOnIdle {
                    initialPlayer.pause()
                    initialPlayer.seekTo(3_750L)
                }

                fun assertPlayerIntact() {
                    assertSame(initialPlayer, compose.runOnIdle { players.current })
                    assertEquals(3_750L, compose.runOnIdle { players.current?.currentPosition })
                    assertEquals(1, players.maxActiveCount)
                }

                expandPreview(preview, paneWidth)
                assertPlayerIntact()

                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                compose.onNodeWithContentDescription("Expand preview").assertIsDisplayed()
                assertEquals(0, onBackCount)
                assertEquals(paneWidth, preview.getUnclippedBoundsInRoot().width)
                assertPlayerIntact()

                val actions =
                    compose
                        .onNode(
                            hasContentDescription(fixture.video.title) and
                                SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions),
                        )
                        .fetchSemanticsNode()
                        .config[SemanticsActions.CustomActions]
                compose.runOnIdle {
                    assertTrue(actions.single { it.label == "Next item" }.action())
                }
                compose.waitUntilExactlyOneExists(
                    hasContentDescription(fixture.slides.title),
                    5_000,
                )
                compose.waitUntil(5_000) { activeWebView() != null }
                val initialWebView = checkNotNull(activeWebView())
                val initialUrl =
                    checkNotNull(compose.runOnIdle { shadowOf(initialWebView).lastLoadedUrl })
                compose.runOnIdle {
                    initialWebView.webViewClient.onPageCommitVisible(initialWebView, initialUrl)
                    initialWebView.webViewClient.onPageFinished(initialWebView, initialUrl)
                    initialWebView.scrollTo(0, 120)
                }

                expandPreview(preview, paneWidth)
                compose.runOnIdle {
                    assertSame(initialWebView, activeWebView())
                    assertEquals(120, initialWebView.scrollY)
                    initialWebView.scrollTo(0, 240)
                }

                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                compose.onNodeWithContentDescription("Expand preview").assertIsDisplayed()
                assertEquals(0, onBackCount)
                assertEquals(paneWidth, preview.getUnclippedBoundsInRoot().width)
                compose.runOnIdle {
                    assertSame(initialWebView, activeWebView())
                    assertEquals(240, initialWebView.scrollY)
                }

                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                assertEquals(1, onBackCount)
            }
        } finally {
            app.mediaPlayerFactory = null
        }
    }

    private fun withTwoPaneSequence(
        includeVideo: Boolean = false,
        locals: Array<ProvidedValue<*>> = emptyArray(),
        onBack: () -> Unit = {},
        detailOverlay: @Composable () -> Unit = {},
        beforeContent: () -> Unit = {},
        configure: (ChatListApiFixture, ArtifactApiFixture) -> List<ArtifactItem>,
        block: (ArtifactApiFixture) -> Unit,
    ) {
        val viewModels = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture =
                    ArtifactApiFixture(api, includeVideo = includeVideo).apply { install() }
                val items = configure(api, fixture)
                val visit =
                    ArtifactPreviewVisit(
                        threadId = null,
                        entries = items.map { it.previewEntry() },
                        start = 0,
                    )
                val model = createModel(viewModels, api, visit)
                val page = ArtifactPageState(selectedId = items.first().id)
                beforeContent()
                compose.setContent {
                    CompositionLocalProvider(*locals) {
                        OkouTheme(false) {
                            val saveLauncher =
                                rememberLauncherForActivityResult(
                                    ActivityResultContracts.StartActivityForResult(),
                                ) {}
                            WorkspaceTwoPaneLayout(
                                listWidth = 360,
                                showList = true,
                                showDetail = true,
                                animateNavigation = false,
                                list = { modifier ->
                                    Box(modifier) { Text("Workspace list item") }
                                },
                                detail = { modifier ->
                                    Box(modifier) {
                                        detailOverlay()
                                        ArtifactPreviewSequence(
                                            model = model,
                                            visit = visit,
                                            wide = true,
                                            onBack = onBack,
                                            backLabel = R.string.artifact_return_list,
                                            page = page,
                                            saveLauncher = saveLauncher,
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
                block(fixture)
            }
        } finally {
            compose.runOnUiThread { viewModels.clear() }
        }
    }

    private fun expandPreview(preview: SemanticsNodeInteraction, paneWidth: Dp) {
        compose.onNodeWithContentDescription("Expand preview").performClick()
        compose.onNodeWithContentDescription("Collapse preview").assertIsDisplayed()
        assertTrue(preview.getUnclippedBoundsInRoot().width > paneWidth)
    }

    private fun collapsePreview(preview: SemanticsNodeInteraction, paneWidth: Dp) {
        compose.onNodeWithContentDescription("Collapse preview").performClick()
        compose.onNodeWithContentDescription("Expand preview").assertIsDisplayed()
        assertEquals(paneWidth, preview.getUnclippedBoundsInRoot().width)
    }

    private fun createModel(
        viewModels: ViewModelStore,
        api: ChatListApiFixture,
        visit: ArtifactPreviewVisit,
    ): ArtifactCatalogModel = compose.runOnUiThread {
        ViewModelProvider.create(
                viewModels,
                viewModelFactory {
                    initializer {
                        ArtifactCatalogModel(api.service.artifacts) { throw AssertionError(it) }
                    }
                },
            )[ArtifactCatalogModel::class]
            .apply {
                setActive(true, showCatalog = false)
                showArtifactVisit(visit)
            }
    }

    private fun activeWebView(): WebView? = compose.runOnIdle {
        WindowInspector.getGlobalWindowViews()
            .asSequence()
            .flatMap { it.allViews }
            .filterIsInstance<WebView>()
            .singleOrNull()
    }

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
}
