package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ComposeRuleFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.TestOkouApplication
import ai.okou.android.assertMissing
import ai.okou.android.bounds
import ai.okou.android.chat.LocalFileViewer
import ai.okou.android.chat.ModalLocalFileViewerDialog
import ai.okou.android.clipboardManager
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.desc
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.hasAny
import ai.okou.android.node
import ai.okou.android.releaseLatches
import ai.okou.android.runWithManualClock
import ai.okou.android.setOkouContent
import ai.okou.android.state.rememberArtifactPageState
import ai.okou.android.tag
import ai.okou.android.text
import ai.okou.android.waitExists
import ai.okou.android.waitTag
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@OptIn(ExperimentalTestApi::class)
internal abstract class ArtifactPreviewUiFixture : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    protected fun str(id: Int, vararg args: Any): String = compose.activity.getString(id, *args)

    protected fun waitText(label: String) = waitExists(hasText(label), 5_000)

    protected fun writeFile(name: String, bytes: ByteArray): File =
        temporary.newFile(name).apply { writeBytes(bytes) }

    protected fun openEntry(name: String) {
        waitText(name)
        text(name).performClick()
    }

    protected fun toolbarMore() =
        node(
            hasContentDescription(str(UiR.string.chat_more_actions)) and
                hasAnyAncestor(hasTestTag("artifact_image_toolbar")),
        )

    protected fun localItem(
        accessKey: String,
        kind: LocalFilePreviewKind,
        file: File,
        contentType: String,
        filename: String = file.name,
        fileState: LocalFileState = LocalFileState.Ready(file),
    ) =
        LocalFilePreviewItem(
            accessKey = accessKey,
            kind = kind,
            filename = filename,
            contentType = contentType,
            size = file.length(),
            file = fileState,
        )

    protected fun mountLocalViewer(
        items: List<LocalFilePreviewItem>,
        scopeTitle: String? = null,
        interactive: Boolean = true,
    ) {
        compose.setOkouContent {
            val viewer: @Composable () -> Unit = {
                LocalFileViewer(
                    items = items,
                    wide = false,
                    onBack = {},
                    scopeTitle = scopeTitle,
                )
            }
            if (interactive) {
                CompositionLocalProvider(
                    LocalDestinationInteractive provides true,
                    content = viewer,
                )
            } else {
                viewer()
            }
        }
    }

    protected fun mountLocalViewer(
        item: LocalFilePreviewItem,
        scopeTitle: String? = null,
        interactive: Boolean = true,
    ) = mountLocalViewer(listOf(item), scopeTitle = scopeTitle, interactive = interactive)

    protected fun createModel(api: ChatListApiFixture): ArtifactCatalogModel =
        compose.runOnUiThread {
            ViewModelProvider(
                compose.activity,
                viewModelFactory {
                    initializer { ArtifactCatalogModel(api.service.artifacts, sessionFailure = {}) }
                },
            )[ArtifactCatalogModel::class.java]
        }

    protected fun awaitViewIntent(
        expectedType: String? = null,
        expectedLabel: String? = null,
        expectedBytes: ByteArray? = null,
    ) {
        var launched: Intent? = null
        compose.waitUntil(5_000) {
            launched = shadowOf(compose.activity).nextStartedActivity
            launched != null
        }
        val view = checkNotNull(launched)
        assertEquals(Intent.ACTION_VIEW, view.action)
        if (expectedType != null) assertEquals(expectedType, view.type)
        if (expectedLabel != null) assertEquals(expectedLabel, view.clipData?.description?.label)
        if (expectedBytes != null) {
            assertEquals(
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
                view.flags and
                    (Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
            )
            val uri = checkNotNull(view.data)
            assertEquals("content", uri.scheme)
            assertEquals(
                expectedBytes.toList(),
                compose.activity.contentResolver
                    .openInputStream(uri)
                    ?.use { it.readBytes() }
                    ?.toList(),
            )
        }
    }

    protected fun backToDirectory(backDescription: String, filename: String, rowTag: String) {
        compose.runWithManualClock {
            desc(backDescription).performClick()
            val title = hasTestTag("artifact_preview_title") and hasText(filename)
            compose.mainClock.advanceTimeUntil(1_000) { hasAny(title) }
            tag(rowTag).assertExists()
        }
    }

    protected fun withRemoteArtifactPreview(
        id: String,
        filename: String,
        kind: ArtifactKind,
        awaitZipContent: Boolean = false,
        routes: ArtifactFileRoutes.() -> Unit,
        block: (ArtifactCatalogModel) -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            ArtifactApiFixture(api).apply { install() }
            ArtifactFileRoutes(api).apply(routes).installOn(api)
            val model = createModel(api)
            val item = ArtifactItem(id, filename, kind, null)
            val visit =
                ArtifactPreviewVisit(
                    CHAT_PERSONAL,
                    listOf(ArtifactPreviewEntry(id, filename, item = item)),
                    start = 0,
                )
            compose.runOnUiThread {
                model.setActive(true, showCatalog = false)
                model.showArtifactVisit(visit)
            }
            compose.setOkouContent {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    val page = rememberArtifactPageState()
                    val saveLauncher = rememberArtifactSaveLauncher(model, page)
                    ArtifactDocumentHost(
                        model = model,
                        visit = visit,
                        wide = false,
                        onBack = {},
                        backLabel = UiR.string.okou_back,
                        page = page,
                        saveLauncher = saveLauncher,
                        actions = rememberArtifactPreviewActions(),
                    )
                }
            }
            if (awaitZipContent) {
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    model.observePreview(id).value?.content is ArtifactContent.Zip
                }
            }
            block(model)
        }
    }
}

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
internal class ArtifactPreviewFindHostTest : ArtifactPreviewUiFixture() {
    private fun clipboardText() =
        compose.activity.clipboardManager().primaryClip?.getItemAt(0)?.text?.toString()

    private fun mountAttachments(items: List<LocalFilePreviewItem>) =
        mountLocalViewer(items, scopeTitle = "Attachments", interactive = false)

    private fun mountAttachments(item: LocalFilePreviewItem) = mountAttachments(listOf(item))

    private fun openPopupItem(label: String): SemanticsNodeInteraction {
        desc("More actions").performClick()
        waitTag("workspace_popup", 5_000)
        return popupItem(label)
    }

    private fun popupItem(label: String) =
        node(hasAnyAncestor(hasTestTag("workspace_popup")) and hasText(label))

    private fun openFindAndSearch(query: String) {
        openPopupItem("Find").performClick()
        waitTag("artifact_find_input", 5_000)
        tag("artifact_find_input").performTextInput(query)
    }

    private fun pressBack() = compose.runOnUiThread {
        compose.activity.onBackPressedDispatcher.onBackPressed()
    }

    private fun showLocalArchive(
        accessKey: String,
        filename: String,
        contentType: String,
        file: File,
    ) =
        mountLocalViewer(
            localItem(accessKey, LocalFilePreviewKind.Zip, file, contentType, filename = filename),
        )

    private fun withRemoteTarPreview(
        id: String,
        fileId: String,
        filename: String,
        refName: String,
        bytesPath: String,
        bytes: ByteArray,
        beforeBytes: () -> Unit = {},
        downloadBytes: () -> ByteArray = { bytes },
        block: (ArtifactCatalogModel) -> Unit,
    ) =
        withRemoteArtifactPreview(
            id = id,
            filename = filename,
            kind = ArtifactKind.File,
            routes = {
                file(
                    id = id,
                    filename = filename,
                    bytes = bytes,
                    ref = refName,
                    fileId = fileId,
                    contentType = "application/gzip",
                    date = "2026-12-18T10:00:00.000Z",
                    path = bytesPath,
                    downloadPath = "/download/$refName",
                    downloadBody = { bytesResponse(downloadBytes()) },
                    body = {
                        beforeBytes()
                        bytesResponse(bytes)
                    },
                )
            },
            block = block,
        )

    private fun openArchiveMenu() {
        toolbarMore().performClick()
        waitText(str(MediaR.string.artifact_save))
        text(str(MediaR.string.artifact_share_file)).assertIsDisplayed()
    }

    private fun assertArchiveExportWithoutOpen() {
        tag("artifact_open_with_button").assertDoesNotExist()
        openArchiveMenu()
        text(str(MediaR.string.artifact_open_with)).assertDoesNotExist()
    }

    private fun assertUnsafeArchiveChrome() {
        waitText(str(ArtifactsR.string.artifact_zip_invalid))
        assertArchiveExportWithoutOpen()
    }

    @Test
    fun overflowMenuCopiesOnlyTheCurrentTextOrMarkdownSourceAfterFind() {
        val logFile = temporary.newFile("server.log").apply { writeText("INFO ready\nERROR boom") }
        val mdFile = temporary.newFile("guide.md").apply { writeText("# Heading\nSome markdown") }
        mountAttachments(
            listOf(
                localItem("log-1", LocalFilePreviewKind.Document, logFile, "text/plain"),
                localItem("md-1", LocalFilePreviewKind.Document, mdFile, "text/markdown"),
            ),
        )

        waitTag("artifact_plain_text_source", 5_000)
        val findBounds = openPopupItem("Find").assertIsDisplayed().bounds()
        val saveBounds = popupItem("Save file").assertIsDisplayed().bounds()
        val copy = text("Copy content")
        val copyBounds = copy.assertIsDisplayed().bounds()
        assertTrue(findBounds.top < copyBounds.top && copyBounds.top < saveBounds.top)
        copy.performClick()
        compose.waitUntil(5_000) { clipboardText() == "INFO ready\nERROR boom" }

        // The Markdown page gets a fresh Find action after switching from the log.
        openPopupItem("Find").performClick()
        waitTag("artifact_find_bar", 5_000)
        desc("Close find").performClick()
        waitTag("artifact_image_toolbar", 5_000)

        tag("image_viewer_pager").performTouchInput { swipeLeft() }
        waitText("Heading")
        val find = openPopupItem("Find")
        assertTrue(find.bounds().top < popupItem("Save file").bounds().top)
        copy.performClick()
        compose.waitUntil(5_000) { clipboardText() == "# Heading\nSome markdown" }
        openFindAndSearch("heading")
        waitText("1 / 1")
    }

    @Test
    fun truncatedLogCopiesOnlyThePreparedPrefixAndLosesCopyWhenAccessIsRevoked() {
        val file =
            temporary.newFile("large.log").apply {
                writeText("complete line\n" + "x".repeat(MAX_ARTIFACT_TEXT_BYTES.toInt()))
            }
        val item = localItem("large-log", LocalFilePreviewKind.Document, file, "text/plain")
        var allowed by mutableStateOf(true)
        compose.setOkouContent {
            LocalFileViewer(item = item, wide = false, onBack = {}, canAccess = { allowed })
        }
        waitText("complete line")
        openPopupItem("Copy preview").performClick()
        compose.waitUntil(5_000) { clipboardText() == "complete line" }
        compose.runOnIdle { allowed = false }
        openPopupItem("Find").assertIsDisplayed()
        assertMissing(text("Copy preview"), text("Copy content"))
    }

    @Test
    fun markdownArchiveEntryFindSearchesItsOwnDocument() {
        val zip = writeFile("docs.zip", textZip("Guide.md" to "# Steps\n\n- Step one\n- Step two"))
        mountAttachments(localItem("docs", LocalFilePreviewKind.Zip, zip, "application/zip"))
        waitTag("artifact_zip_entry_0", 5_000)
        tag("artifact_zip_entry_0").performClick()
        waitText("Steps")
        openPopupItem("Copy content").performClick()
        compose.waitUntil(5_000) { clipboardText() == "# Steps\n\n- Step one\n- Step two" }
        openFindAndSearch("step")
        waitText("1 / 3")
        pressBack()
        waitTag("artifact_image_toolbar", 5_000)
        text("Steps").assertIsDisplayed()
    }

    @Test
    fun localArchiveFilterPreservesStateAcrossEntryDrillDownAndSupportsEntryFind() {
        val zipFile =
            writeFile(
                "bundle.zip",
                textZip(
                    "README.md" to "# Root readme",
                    "src/auth/Token.kt" to "val token = \"abc\"\nval nextToken = token",
                    "src/ui/Theme.kt" to "val palette = 1",
                ),
            )
        mountAttachments(localItem("zip-1", LocalFilePreviewKind.Zip, zipFile, "application/zip"))

        waitTag("artifact_zip_entry_1", 5_000)
        // Filter parent archive to "auth" -> only src/auth/Token.kt remains.
        openFindAndSearch("auth")
        waitText("1 / 3")
        tag("artifact_zip_entry_0").assertDoesNotExist()
        tag("artifact_zip_entry_1").assertIsDisplayed().performClick()

        // Inside ZipEntrySequenceScreen, open independent Find on Token.kt.
        waitTag("artifact_code_preview", 5_000)
        openFindAndSearch("token")
        waitText("1 / 3")

        // First Back closes child entry Find; second Back returns to parent archive with filter
        // intact.
        pressBack()
        waitTag("artifact_image_toolbar", 5_000)
        compose.runWithManualClock {
            pressBack()
            compose.mainClock.advanceTimeUntil(1_000) { hasAny(hasTestTag("artifact_zip_summary")) }
            // The first frame back must already show the filtered directory.
            tag("artifact_zip_entry_1").assertExists()
            assertMissing(tag("artifact_zip_entry_0"), tag("artifact_zip_entry_2"))
        }
        waitTag("artifact_find_bar", 5_000)
        waitText("1 / 3")
        tag("artifact_zip_entry_1").assertIsDisplayed()
        tag("artifact_zip_entry_0").assertDoesNotExist()
    }

    @Test
    fun pagerSwitchResetsOpenFindStateCleanly() {
        val file1 = temporary.newFile("a.txt").apply { writeText("needle one needle two") }
        val file2 = temporary.newFile("b.txt").apply { writeText("other content needle") }
        mountAttachments(
            listOf(
                localItem("txt-1", LocalFilePreviewKind.Document, file1, "text/plain"),
                localItem("txt-2", LocalFilePreviewKind.Document, file2, "text/plain"),
            ),
        )

        waitTag("artifact_plain_text_source", 5_000)
        openFindAndSearch("needle")
        waitText("1 / 2")

        tag("image_viewer_pager").performTouchInput { swipeLeft() }
        waitTag("artifact_image_toolbar", 5_000)
        tag("artifact_find_bar").assertDoesNotExist()
    }

    @Test
    fun localPdfWithoutSearchFeatureHidesFindInOverflowMenu() {
        attachRobolectricDisplay(compose.activity)
        val pdfFile = temporary.newFile("old-api.pdf").apply { writeText("%PDF-1.7") }
        val handle = FakePdfDocumentHandle(Uri.fromFile(pdfFile), pageCount = 2)
        val item = localItem("pdf-1", LocalFilePreviewKind.Pdf, pdfFile, "application/pdf")
        compose.setOkouContent {
            CompositionLocalProvider(
                LocalPdfDocumentOpener provides PdfDocumentOpener { _, _, _ -> handle.document },
                LocalPdfTextSearchSupported provides false,
            ) {
                LocalFileViewer(item = item, wide = false, onBack = {}, scopeTitle = "Attachments")
            }
        }

        waitTag("artifact_pdf_surface", 5_000)
        openPopupItem("Find").assertDoesNotExist()
    }

    @Test
    fun contentBecomingUnavailableClosesOpenFindBarAndHidesFind() {
        val logFile = temporary.newFile("ephemeral.log").apply { writeText("alpha one alpha two") }
        var fileState by mutableStateOf<LocalFileState>(LocalFileState.Ready(logFile))
        compose.setOkouContent {
            val item =
                localItem(
                    "doc-revoke-1",
                    LocalFilePreviewKind.Document,
                    logFile,
                    "text/plain",
                    fileState = fileState,
                )
            LocalFileViewer(item = item, wide = false, onBack = {}, scopeTitle = "Attachments")
        }

        waitTag("artifact_plain_text_source", 5_000)
        openFindAndSearch("alpha")
        waitText("1 / 2")

        compose.runOnIdle { fileState = LocalFileState.Unavailable }
        waitTag("artifact_image_toolbar", 5_000)
        assertMissing(tag("artifact_find_bar"), desc("More actions"))
    }

    @Test
    fun modalLocalFileViewerDialogBackClosesFindBeforeDismissingModal() {
        val logFile = temporary.newFile("modal.log").apply { writeText("alpha one alpha two") }
        val item = localItem("modal-doc-1", LocalFilePreviewKind.Document, logFile, "text/plain")
        var modalOpen by mutableStateOf(true)
        var modalDismissed = 0
        compose.setOkouContent {
            if (modalOpen) {
                val close = {
                    modalDismissed += 1
                    modalOpen = false
                }
                ModalLocalFileViewerDialog(onBack = close) {
                    LocalFileViewer(
                        item = item,
                        wide = false,
                        handleSystemBack = false,
                        onBack = close,
                        scopeTitle = "Attachments",
                    )
                }
            }
        }

        waitTag("artifact_plain_text_source", 5_000)
        openPopupItem("Find").performClick()
        waitTag("artifact_find_bar", 5_000)

        fun pressModalBack() = compose.runOnIdle {
            (ShadowDialog.getLatestDialog() as ComponentDialog)
                .onBackPressedDispatcher
                .onBackPressed()
        }

        // First System Back on the modal Dialog closes Find without dismissing the modal.
        pressModalBack()
        waitTag("artifact_image_toolbar", 5_000)
        tag("artifact_find_bar").assertDoesNotExist()
        assertEquals(0, modalDismissed)

        // Second System Back dismisses the modal Dialog.
        pressModalBack()
        compose.waitUntil(5_000) { modalDismissed == 1 }
    }

    @Test
    fun rendersTarGzDirectoryListAndNestedCrossFormatZipInsideTarGz() {
        val innerZip = buildZipBytes(listOf("hello.txt" to "Inside ZIP inside TarGz".toByteArray()))
        val outerTarGz =
            buildTarGzBytes(
                listOf(
                    "./README.md" to "# Outer".toByteArray(),
                    "./nested/inner.zip" to innerZip,
                ),
            )
        val tarGzId = "20000000-2000-4000-8000-000000000001"

        withRemoteTarPreview(
            id = tarGzId,
            fileId = "file-tgz-ui",
            filename = "release.tar.gz",
            refName = "tgzui00001.gz",
            bytesPath = "/bytes/ui.tar.gz",
            bytes = outerTarGz,
        ) { model ->
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.observePreview(tarGzId).value?.content is ArtifactContent.Zip
            }

            waitTag("artifact_zip_summary", 5_000)
            compose
                .onAllNodesWithText(str(ArtifactsR.string.artifact_zip), substring = true)
                .onFirst()
                .assertIsDisplayed()
            tag("artifact_zip_dir_nested").assertIsDisplayed()
            text("inner.zip").performClick()

            openEntry("hello.txt")
            waitText("Inside ZIP inside TarGz")

            val backToArchive = str(ArtifactsR.string.artifact_zip_back)
            desc(backToArchive).performClick()
            waitText("hello.txt")
            desc(backToArchive).performClick()
            waitTag("artifact_zip_dir_nested", 5_000)
        }
    }

    @Test
    fun rendersLocalZipContainingNestedTarGzAndOpensLeafEntry() {
        val innerTarGz =
            buildTarGzBytes(listOf("./src/leaf.txt" to "Inside TarGz inside ZIP".toByteArray()))
        val outerZipFile =
            writeFile("outer.zip", buildZipBytes(listOf("bundles/nested.tar.gz" to innerTarGz)))

        showLocalArchive("local-outer-zip", "outer.zip", "application/zip", outerZipFile)

        waitTag("artifact_zip_dir_bundles", 5_000)
        text("nested.tar.gz").performClick()
        waitTag("artifact_zip_dir_src", 5_000)
        text("leaf.txt").performClick()
        waitText("Inside TarGz inside ZIP")
    }

    @Test
    fun archiveAllowsSaveAndShareButNotOpenWhileWaitingForBytes() {
        val id = "20000000-2000-4000-8000-000000000003"
        val release = CountDownLatch(1)
        withRemoteTarPreview(
            id = id,
            fileId = "file-pending-ui",
            filename = "pending.tar.gz",
            refName = "pending001.gz",
            bytesPath = "/bytes/pending-ui.tar.gz",
            bytes = buildDeclaredBombTarGzBytes(),
            beforeBytes = { check(release.await(10, TimeUnit.SECONDS)) },
        ) { model ->
            releaseLatches(release) {
                val preview = model.observePreview(id)
                compose.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    preview.value?.access?.save != null && preview.value?.content == null
                }
                assertArchiveExportWithoutOpen()
            }
            waitText(str(ArtifactsR.string.artifact_zip_invalid))
        }
    }

    @Test
    fun openWithChecksTheDownloadedArchiveWhenALiveReferenceChangesAfterPreview() {
        val safe = buildTarGzBytes(listOf("readme.txt" to "ok".toByteArray()))
        val download = AtomicReference(buildDeclaredBombTarGzBytes())
        withRemoteTarPreview(
            id = "20000000-2000-4000-8000-000000000004",
            fileId = "file-live-ui",
            filename = "live.tar.gz",
            refName = "livetar001.gz",
            bytesPath = "/bytes/live-ui.tar.gz",
            bytes = safe,
            downloadBytes = download::get,
        ) {
            waitText("readme.txt")
            val openWith = str(MediaR.string.artifact_open_with)
            openArchiveMenu()
            text(openWith).performClick()
            waitText(str(MediaR.string.artifact_open_denied))
            assertNull(shadowOf(compose.activity).nextStartedActivity)

            download.set(safe)
            openArchiveMenu()
            text(openWith).performClick()
            awaitViewIntent()
        }
    }

    @Test
    fun omitsOpenWithInToolbarAndStatusForRemoteUnsafeTarGz() =
        withRemoteTarPreview(
            id = "20000000-2000-4000-8000-000000000002",
            fileId = "file-bomb-ui",
            filename = "bomb.tar.gz",
            refName = "bombui0001.gz",
            bytesPath = "/bytes/bomb-ui.tar.gz",
            bytes = buildDeclaredBombTarGzBytes(),
        ) {
            assertUnsafeArchiveChrome()
        }

    @Test
    fun omitsOpenWithInToolbarAndStatusForLocalUnsafeTarGz() {
        val bombFile = writeFile("bomb-local.tar.gz", buildDeclaredBombTarGzBytes())
        showLocalArchive("local-bomb-targz", "bomb-local.tar.gz", "application/gzip", bombFile)
        assertUnsafeArchiveChrome()
    }

    @Test
    fun oversizedTarGzTextEntryShowsTruncatedPreviewWithExportNotice() {
        val header = "targz-log-header-line\n"
        val oversizedPayload =
            (header + "t".repeat(MAX_ZIP_TEXT_BYTES.toInt() + 20_000)).encodeToByteArray()
        val tarGzFile =
            writeFile(
                "oversized-log.tar.gz",
                buildTarGzBytes(listOf("./logs/app.log" to oversizedPayload)),
            )
        val previewLabel = Formatter.formatShortFileSize(compose.activity, MAX_ZIP_TEXT_BYTES)
        val totalLabel =
            Formatter.formatShortFileSize(compose.activity, oversizedPayload.size.toLong())

        showLocalArchive(
            "local-oversized-targz",
            "oversized-log.tar.gz",
            "application/gzip",
            tarGzFile,
        )

        openEntry("app.log")
        waitTag("artifact_text_truncation_notice", 5_000)
        text(
                str(
                    ArtifactsR.string.artifact_text_truncated_of_total_exportable,
                    previewLabel,
                    totalLabel,
                ),
            )
            .assertIsDisplayed()
        text("targz-log-header-line", substring = true).assertIsDisplayed()
    }

    @Test
    fun rendersStandaloneGzipAsOneEntryListWithTruncatedTextPreview() {
        val header = "standalone-gzip-header\n"
        val oversizedPayload =
            (header + "g".repeat(MAX_ZIP_TEXT_BYTES.toInt() + 12_000)).encodeToByteArray()
        val standaloneFile = writeFile("opaque-mail-temp.tmp", gzipBytes(oversizedPayload))

        showLocalArchive("local-standalone-gz", "server.log.gz", "application/gzip", standaloneFile)

        openEntry("server.log")
        waitTag("artifact_text_truncation_notice", 5_000)
        text("standalone-gzip-header", substring = true).assertIsDisplayed()
    }

    @Test
    fun rendersNestedGzAndJarEntriesInsideLocalZip() {
        val innerGzBytes = gzipBytes("Inside GZ inside ZIP".toByteArray())
        val innerJarBytes = textZip("README.txt" to "Inside JAR package")
        val outerZipFile =
            writeFile(
                "packages-nested.zip",
                buildZipBytes(
                    listOf(
                        "logs/service.log.gz" to innerGzBytes,
                        "libs/demo.jar" to innerJarBytes,
                    ),
                ),
            )
        val backToArchive = str(ArtifactsR.string.artifact_zip_back)

        showLocalArchive(
            "local-outer-zip-nested",
            "packages-nested.zip",
            "application/zip",
            outerZipFile,
        )

        openEntry("service.log.gz")
        openEntry("service.log")
        waitText("Inside GZ inside ZIP")

        desc(backToArchive).performClick()
        waitText("service.log")
        desc(backToArchive).performClick()

        openEntry("demo.jar")
        openEntry("README.txt")
        waitText("Inside JAR package")
    }

    @Test
    fun localFileViewerRendersSqliteOverviewAndOpensTableDetailOverlay() {
        val db =
            temporary.createSqliteFile(
                "local.sqlite",
                "CREATE TABLE tasks (id INTEGER PRIMARY KEY, title TEXT)",
                "INSERT INTO tasks VALUES (1, 'Ship preview')",
            )
        mountLocalViewer(
            localItem("local-sql-1", LocalFilePreviewKind.Database, db, "application/vnd.sqlite3"),
        )

        waitTag("artifact_sqlite_object_tasks", 5_000)
        tag("artifact_sqlite_object_tasks").performClick()

        waitTag("artifact_sqlite_table_header", 5_000)
        text("Ship preview").assertIsDisplayed()

        desc(str(ArtifactsR.string.artifact_sqlite_back)).performClick()

        waitTag("artifact_sqlite_object_tasks", 5_000)
    }
}
