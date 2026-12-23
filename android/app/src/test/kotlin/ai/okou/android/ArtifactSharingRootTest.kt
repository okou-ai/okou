package ai.okou.android

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ArtifactSharingRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun saveConfirmsTheCompletedWriteOnceAfterReturningFromThePicker() {
        val fixture = ArtifactApiFixture(app.fixture)
        val finishDownload = CountDownLatch(1)
        fixture.beforeDownload = { finishDownload.waitOrFail() }
        fixture.install()
        openFile(fixture.checklist.title)
        val (destination, uri) = saveDestination()

        val saved = compose.onNodeWithText("File saved")
        try {
            pickDocument(Activity.RESULT_CANCELED, null)
            saved.assertDoesNotExist()
            assertTrue(fixture.requestedDownloads.isEmpty())
            pickDocument(Activity.RESULT_OK, Intent().setData(uri))
            compose.waitUntil(10_000) { fixture.requestedDownloads.isNotEmpty() }
            saved.assertDoesNotExist()
            assertEquals(0L, destination.length())

            finishDownload.countDown()
            compose.waitUntilExactlyOneExists(hasText("File saved"), 10_000)
            compose.onNodeWithTag("artifact_action_feedback").assertIsDisplayed()
            assertEquals(fixture.checklistBody, destination.readText())
            compose.mainClock.advanceTimeBy(5_600)
            saved.assertDoesNotExist()
            compose.onNodeWithContentDescription("Back to artifacts").performClick()
            compose.onNodeWithText(fixture.checklist.title).performClick()
            fixture.checklistBody.lines().forEach { awaitText(it.substringAfter(". ")) }
            saved.assertDoesNotExist()
        } finally {
            finishDownload.countDown()
            destination.delete()
        }
    }

    @Test
    fun authorizedFileSharesOriginalBytesWithAReadOnlyGrant() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        openFile(fixture.checklist.title)
        waitExists(hasContentDescription("Share file"))
        compose.onNodeWithContentDescription("Share file").performClick()

        assertChooserSend(
            awaitLaunchedIntent(),
            "text/markdown",
            "checklist.md",
            fixture.checklistBody,
        )
        assertEquals(
            listOf("/api/artifact-references/checklist1.md/download"),
            fixture.requestedDownloads,
        )
    }

    @Test
    fun leavingForTheSourceRetiresTheSaveConfirmationBeforeReturning() {
        val fixture = ArtifactApiFixture(app.fixture, summaryDownloadAllowed = true)
        val downloadStarted = CountDownLatch(1)
        val finishDownload = CountDownLatch(1)
        fixture.install()
        holdSummaryDownload(downloadStarted, finishDownload)
        openFile(fixture.summary.title)
        awaitSource()
        val (destination, uri) = saveDestination()

        try {
            pickDocument(Activity.RESULT_OK, Intent().setData(uri))
            compose.waitUntil(10_000) { downloadStarted.count == 0L }
            openSource()
            compose.onNodeWithTag("conversation").assertIsDisplayed()
            finishDownload.countDown()
            compose.waitUntil(10_000) {
                compose.runOnIdle { artifactModel.saveResult.value == null }
            }
            compose.onNodeWithContentDescription("Back to artifact preview").performClick()
            awaitText(fixture.summary.title)
            awaitFileAction("Save file")
            compose.onNodeWithText("Save file").assertIsEnabled()
            assertEquals(fixture.summaryBody, destination.readText())
            compose.onNodeWithText("File saved").assertDoesNotExist()
        } finally {
            finishDownload.countDown()
            destination.delete()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE) // The count's height comes from real text metrics.
    fun deniedShareRemovesOriginalActionsAndKeepsPreview() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        openFile(fixture.checklist.title)
        fixture.checklistBody.lines().forEach { awaitText(it.substringAfter(". ")) }
        compose.runOnIdle { artifactModel.save(fixture.checklist.id) { ByteArrayOutputStream() } }
        awaitText("File saved")
        failPath("/api/artifact-references/checklist1.md/download", 403)
        waitExists(hasContentDescription("Share file"))
        compose.onNodeWithContentDescription("Share file").performClick()
        compose.onNodeWithText("File saved").assertDoesNotExist()
        awaitText("Couldn’t share this file.")
        val pane = compose.onNodeWithTag("artifact_preview").getUnclippedBoundsInRoot()
        val feedback = compose.onNodeWithTag("artifact_action_feedback").getUnclippedBoundsInRoot()
        assertEquals(16.dp, feedback.left - pane.left)
        assertEquals(16.dp, pane.right - feedback.right)
        // It stays above the item count, which stands 8 dp over the page's end.
        val count = compose.onNodeWithTag("artifact_preview_count").getUnclippedBoundsInRoot()
        assertEquals(8.dp, pane.bottom - count.bottom)
        assertEquals(8.dp, count.top - feedback.bottom)
        openArtifactActions()
        compose.onNodeWithContentDescription("Share file").assertDoesNotExist()
        compose.onNodeWithText("Save file").assertDoesNotExist()
        closeArtifactActions()
        awaitText(fixture.checklist.title)
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }

    @Test
    fun leavingWhilePreparingDropsTheUnsharedCopy() {
        val fixture = ArtifactApiFixture(app.fixture)
        val release = CountDownLatch(1)
        fixture.beforeDownload = { release.waitOrFail() }
        fixture.install()
        openFile(fixture.checklist.title)
        waitExists(hasContentDescription("Share file"))
        val cache = shareCacheDir()
        val prior = shareCacheFiles(cache)
        releaseLatches(release) {
            compose.onNodeWithContentDescription("Share file").assertIsEnabled().performClick()
            awaitText("Preparing to share…")
            compose.waitUntil(10_000) { fixture.requestedDownloads.isNotEmpty() }
            assertNotNull(shareCacheFiles(cache).firstOrNull { it !in prior })
            compose.onNodeWithContentDescription("Back to artifacts").performClick()
        }
        awaitShareCacheClean(prior, cache)
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }

    @Test
    fun openingSourceCancelsSharingBeforeThePreviewIsDisposed() {
        val fixture = ArtifactApiFixture(app.fixture, summaryDownloadAllowed = true)
        fixture.install()
        val requested = CountDownLatch(1)
        val release = CountDownLatch(1)
        holdSummaryDownload(requested, release)
        openFile(fixture.summary.title)
        awaitSource()
        waitExists(hasContentDescription("Share file"))
        val activity = compose.activity
        val cache = shareCacheDir()
        val priorCopies = shareCacheFiles(cache)
        releaseLatches(release) {
            compose.onNodeWithContentDescription("Share file").performClick()
            compose.waitUntil(10_000) { requested.count == 0L }
            awaitFileAction("View source conversation")
            // Run the source action while the clock holds the old preview in composition.
            awaitCancelledBeforeDisposal(activity, cache, priorCopies, release) {
                compose
                    .onNodeWithText("View source conversation")
                    .performSemanticsAction(SemanticsActions.OnClick)
            }
        }
        compose.onNodeWithTag("conversation").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back to artifact preview").performClick()
        awaitText(fixture.summary.title)
    }

    private fun holdSummaryDownload(started: CountDownLatch, release: CountDownLatch) {
        val url = app.fixture.server.url("/artifact-bytes/summary")
        interceptPath("/api/artifact-references/artifacts2.md/download") { _, _ ->
            started.countDown()
            release.waitOrFail()
            jsonResponse(
                """{"kind":"file","filename":"summary.md","contentType":"text/markdown","url":"$url"}""",
            )
        }
    }

    @Test
    fun sharesSentChatFileAndReturnsToItsMessage() {
        val fixture = ChatFilePreviewFixture(app.fixture)
        openChatFile(fixture)
        awaitFileAction("Save file")
        closeArtifactActions()
        val previewRequests = fixture.requests.size
        compose.onNodeWithContentDescription("Share file").performClick()

        val chooser = awaitLaunchedIntentOrStop {
            compose
                .onAllNodesWithText("Couldn’t", substring = true)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        assertEquals(
            listOf("/api/web/file-url", "/chat-file/download"),
            fixture.requests.drop(previewRequests),
        )
        assertNotNull("The original share did not launch the chooser", chooser)
        assertChooserSend(checkNotNull(chooser), "text/plain", fixture.filename, fixture.original)

        back()
        awaitText(fixture.prompt)
        compose.onNodeWithTag("chat-message-attachments").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun openingSettingsRetiresTheChatFileSaveConfirmation() {
        val fixture = ChatFilePreviewFixture(app.fixture)
        openChatFile(fixture)
        val downloadStarted = CountDownLatch(1)
        val finishDownload = CountDownLatch(1)
        holdPath("/chat-file/download", finishDownload) { downloadStarted.countDown() }
        val (destination, uri) = saveDestination()
        try {
            pickDocument(Activity.RESULT_OK, Intent().setData(uri))
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                downloadStarted.count == 0L
            }
            compose.openChatListSettings()
            compose.onNodeWithText("Settings").assertIsDisplayed()
            finishDownload.countDown()
            compose.waitUntil(10_000) {
                compose.runOnIdle { ready.chatArtifacts.saveResult.value == null }
            }
            compose.onNodeWithContentDescription("Back").performClick()
            awaitText(fixture.preview)
            awaitFileAction("Save file")
            compose.onNodeWithText("Save file").assertIsEnabled()
            assertEquals(fixture.original, destination.readText())
            compose.onNodeWithText("File saved").assertDoesNotExist()
        } finally {
            finishDownload.countDown()
            destination.delete()
        }
    }

    @Test
    fun revokedSentChatFileShareKeepsPreviewAndWithdrawsOriginalActions() {
        val fixture = ChatFilePreviewFixture(app.fixture)
        openChatFile(fixture)
        fixture.denied = true
        compose.onNodeWithContentDescription("Share file").performClick()
        awaitText("Couldn’t share this file.")
        compose.onNodeWithContentDescription("Share file").assertDoesNotExist()
        compose.onNodeWithText("Save file").assertDoesNotExist()
        compose.onNodeWithText(fixture.preview).assertIsDisplayed()
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }

    @Test
    fun unsupportedRemoteOfficeFileShowsInlineOpenWithAndLaunchesActionViewWithConcreteMime() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val docxBody = "PK\u0003\u0004remote-office-report"
        stubChecklistAsFile(fixture, body = docxBody)

        openFile(fixture.checklist.title)
        awaitText("No preview is available for this file")
        val inlineButton =
            compose.onNodeWithTag("artifact_open_with_button").assertIsDisplayed().assertIsEnabled()
        inlineButton.assertHeightIsAtLeast(48.dp)

        // Overflow menu also exposes Open with alongside Share file and Save file.
        openArtifactActions()
        compose.onNodeWithContentDescription("Share file").assertIsDisplayed()
        compose.onNodeWithText("Save file").assertIsDisplayed()
        closeArtifactActions()

        inlineButton.performClick()

        val view = awaitLaunchedIntent()
        assertEquals(Intent.ACTION_VIEW, view.action)
        assertEquals(
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            view.type,
        )
        assertSharedContentUri(
            view,
            checkNotNull(view.data),
            "quarterly-report.docx",
            expectedBody = docxBody,
        )
    }

    @Test
    fun openWithReportsDeniedAccessAndRemovesInlineAndOverflowActions() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        stubChecklistAsFile(fixture, downloadStatusCode = 403)

        openFile(fixture.checklist.title)
        awaitText("No preview is available for this file")
        compose.onNodeWithTag("artifact_open_with_button").assertIsDisplayed().performClick()

        awaitText("Couldn’t open this file.")
        compose.onNodeWithTag("artifact_open_with_button").assertDoesNotExist()
        openArtifactActions()
        compose.onNodeWithText("Open with").assertDoesNotExist()
        compose.onNodeWithContentDescription("Share file").assertDoesNotExist()
        compose.onNodeWithText("Save file").assertDoesNotExist()
        closeArtifactActions()
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }

    @Test
    fun leavingPreviewCancelsOpenWithBeforeThePreviewIsDisposed() {
        val fixture = ArtifactApiFixture(app.fixture)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        fixture.beforeDownload = {
            started.countDown()
            release.waitOrFail()
        }
        fixture.install()
        stubChecklistAsFile(fixture)

        openFile(fixture.checklist.title)
        awaitText("No preview is available for this file")
        val activity = compose.activity
        val cache = shareCacheDir()
        val priorCopies = shareCacheFiles(cache)
        releaseLatches(release) {
            compose.onNodeWithTag("artifact_open_with_button").assertIsEnabled().performClick()
            compose.waitUntil(10_000) { started.count == 0L }
            awaitText("Preparing to open…")
            compose.onNodeWithTag("artifact_open_with_button").assertIsNotEnabled()
            assertNotNull(shareCacheFiles(cache).firstOrNull { it !in priorCopies })
            // Trigger toolbar Back while the clock holds the preview in composition.
            awaitCancelledBeforeDisposal(activity, cache, priorCopies, release) {
                compose
                    .onNodeWithContentDescription("Back to artifacts")
                    .performSemanticsAction(SemanticsActions.OnClick)
            }
        }
        awaitShareCacheClean(priorCopies, cache)
        awaitText(fixture.checklist.title)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun apkPromptsBeforeOpeningWhilePreviewOnlyHidesOpenWithActions() {
        val fixture = ArtifactApiFixture(app.fixture, summaryDownloadAllowed = false)
        fixture.install()
        stubChecklistAsFile(
            fixture = fixture,
            filename = "release-build.apk",
            contentType = "application/vnd.android.package-archive",
            body = "apk",
        )

        val cache = File(compose.activity.cacheDir, "artifact-shares")
        val priorCopies = cache.list()?.toSet().orEmpty()

        // Authorized APK exposes inline and overflow Open with, gated behind confirmation.
        openFile(fixture.checklist.title)
        awaitText("No preview is available for this file")
        compose.onNodeWithTag("artifact_open_with_button").assertIsDisplayed().performClick()
        awaitText("Open app package?")
        compose
            .onNodeWithText(
                "release-build.apk is an Android app package and may install an app on your device. Only open it if you trust the source.",
            )
            .assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Open app package?").assertDoesNotExist()
        assertNull(shadowOf(compose.activity).nextStartedActivity)
        assertEquals(priorCopies, cache.list()?.toSet().orEmpty())

        // Overflow menu exposes Open with alongside Save/Share and confirms before handoff.
        openArtifactActions()
        val overflowOpenWith = compose.onNode(hasText("Open with") and hasAnyAncestor(isPopup()))
        overflowOpenWith.assertIsDisplayed()
        compose.onNodeWithText("Save file").assertIsDisplayed()
        compose.onNodeWithContentDescription("Share file").assertIsDisplayed()
        overflowOpenWith.performClick()
        awaitText("Open app package?")
        compose.onNodeWithText("Open anyway").performClick()

        var launched: Intent? = null
        compose.waitUntil(10_000) {
            launched = shadowOf(compose.activity).nextStartedActivity
            launched != null
        }
        val view = checkNotNull(launched)
        assertEquals(Intent.ACTION_VIEW, view.action)
        assertEquals("application/vnd.android.package-archive", view.type)
        assertEquals(
            Intent.FLAG_GRANT_READ_URI_PERMISSION,
            view.flags and
                (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
        )
        val uri = checkNotNull(view.data)
        assertEquals("content", uri.scheme)
        assertEquals("release-build.apk", view.clipData?.description?.label)
        assertEquals(
            "apk",
            compose.activity.contentResolver.openInputStream(uri)?.use {
                it.readBytes().decodeToString()
            },
        )

        // previewOnly remote file still hides Open with, Share file, and Save file.
        compose.onNodeWithContentDescription("Back to artifacts").performClick()
        awaitText(fixture.summary.title)
        compose.onNodeWithText(fixture.summary.title).performClick()
        fixture.summaryBody.lines().forEach { awaitText(it.substringAfter(". ")) }
        compose.onNodeWithTag("artifact_open_with_button").assertDoesNotExist()
        compose.onNodeWithText("Open with").assertDoesNotExist()
    }

    @Test
    fun oversizedRemoteDocumentShowsTruncatedPreviewAndOpensFullFileViaOverflow() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val oversizedJson = "{\"payload\":\"" + "a".repeat(270 * 1024) + "\"}"
        stubChecklistAsFile(
            fixture = fixture,
            filename = "large-export.json",
            contentType = "application/json",
            body = oversizedJson,
        )

        openFile(fixture.checklist.title)
        compose.waitUntilExactlyOneExists(hasTestTag("artifact_text_truncation_notice"), 10_000)
        compose.onNodeWithTag("artifact_open_with_button").assertDoesNotExist()
        awaitFileAction("Open with")
        compose.onNodeWithText("Open with").performClick()

        val view = awaitLaunchedIntent()
        assertEquals(Intent.ACTION_VIEW, view.action)
        assertEquals("application/json", view.type)
        assertSharedContentUri(
            view,
            checkNotNull(view.data),
            "large-export.json",
            expectedSize = oversizedJson.length,
        )
    }

    private fun awaitLaunchedIntent(): Intent = checkNotNull(awaitLaunchedIntentOrStop { false })

    private fun awaitLaunchedIntentOrStop(stopWhen: () -> Boolean): Intent? {
        var launched: Intent? = null
        compose.waitUntil(10_000) {
            launched = shadowOf(compose.activity).nextStartedActivity
            launched != null || stopWhen()
        }
        return launched
    }

    private fun assertChooserSend(
        chooser: Intent,
        expectedType: String,
        label: String,
        expectedBody: String,
    ) {
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send =
            checkNotNull(
                IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java),
            )
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals(expectedType, send.type)
        val uri =
            checkNotNull(
                IntentCompat.getParcelableExtra(send, Intent.EXTRA_STREAM, Uri::class.java),
            )
        assertSharedContentUri(send, uri, label, expectedBody = expectedBody)
    }

    private fun assertSharedContentUri(
        intent: Intent,
        uri: Uri,
        label: String,
        expectedBody: String? = null,
        expectedSize: Int? = null,
    ) {
        assertEquals(
            Intent.FLAG_GRANT_READ_URI_PERMISSION,
            intent.flags and
                (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
        )
        assertEquals("content", uri.scheme)
        assertEquals("${compose.activity.packageName}.artifact-shares", uri.authority)
        assertEquals(uri, intent.clipData?.getItemAt(0)?.uri)
        assertEquals(label, intent.clipData?.description?.label)
        if (expectedBody != null) {
            assertEquals(
                expectedBody,
                compose.activity.contentResolver.openInputStream(uri)?.bufferedReader()?.use {
                    it.readText()
                },
            )
        }
        if (expectedSize != null) {
            assertEquals(
                expectedSize,
                compose.activity.contentResolver.openInputStream(uri)?.use { it.readBytes().size },
            )
        }
    }

    private fun shareCacheDir(): File = File(compose.activity.cacheDir, "artifact-shares")

    private fun shareCacheFiles(cache: File = shareCacheDir()): Set<String> =
        cache.list()?.toSet().orEmpty()

    private fun awaitShareCacheClean(prior: Set<String>, cache: File = shareCacheDir()) {
        compose.waitUntil(10_000) { shareCacheFiles(cache) == prior }
    }

    private fun awaitCancelledBeforeDisposal(
        activity: Activity,
        cache: File,
        priorCopies: Set<String>,
        release: CountDownLatch,
        leave: () -> Unit,
    ) {
        compose.runWithManualClock {
            leave()
            release.countDown()
            var launched: Intent? = null
            compose.waitUntil(10_000) {
                compose.runOnUiThread { compose.mainClock.scheduler.runCurrent() }
                launched = shadowOf(activity).nextStartedActivity
                launched != null || shareCacheFiles(cache) == priorCopies
            }
            assertNull(launched)
        }
    }

    private fun stubChecklistAsFile(
        fixture: ArtifactApiFixture,
        filename: String = "quarterly-report.docx",
        contentType: String = "application/octet-stream",
        body: String = "docx",
        downloadAllowed: Boolean = true,
        downloadStatusCode: Int = 200,
    ) {
        val bytesUrl = app.fixture.server.url("/artifact-bytes/custom-file").toString()
        interceptCommands { request, prior ->
            when (request.requestUrl?.encodedPath) {
                "/api/artifacts/catalog/${fixture.checklist.id}" ->
                    jsonResponse(
                        """{"id":"${fixture.checklist.id}","kind":"file","title":"${fixture.checklist.title}","thumbnail":null,"createdAt":"2026-12-17T10:00:00.000Z","updatedAt":"2026-12-17T10:00:00.000Z","file":{"id":"${fixture.checklist.id}","filename":"$filename","contentType":"$contentType","size":${body.length},"url":"/artifacts/checklist1.md","previewImageUrl":null}}""",
                    )
                "/api/artifact-references/checklist1.md" ->
                    jsonResponse(
                        """{"artifactId":"${fixture.checklist.id}","url":"$bytesUrl","expiresAt":"2026-12-18T10:00:00.000Z","downloadUrl":"$bytesUrl","downloadAllowed":$downloadAllowed,"filename":"$filename","contentType":"$contentType","target":{"kind":"file","id":"${fixture.checklist.id}"}}""",
                    )
                "/api/artifact-references/checklist1.md/download" -> {
                    fixture.requestedDownloads.add(
                        "/api/artifact-references/checklist1.md/download",
                    )
                    fixture.beforeDownload()
                    if (downloadStatusCode != 200) {
                        MockResponse().setResponseCode(downloadStatusCode)
                    } else {
                        jsonResponse(
                            """{"kind":"file","filename":"$filename","contentType":"$contentType","url":"$bytesUrl"}""",
                        )
                    }
                }
                "/artifact-bytes/custom-file" -> MockResponse().setBody(body)
                else -> prior(request)
            }
        }
    }

    private fun openChatFile(fixture: ChatFilePreviewFixture) {
        fixture.install()
        app.responseGate.countDown()
        clickAfter("Personal chat")
        clickAfter(fixture.filename)
        awaitText(fixture.preview)
        waitExists(hasContentDescription("Share file"))
    }

    private fun openFile(title: String) {
        app.responseGate.countDown()
        waitTag("workspace_search_entry")
        openArtifactsHub()
        clickAfter(title)
    }

    private fun saveDestination(): Pair<File, Uri> {
        val activity = compose.activity
        val authority = "${activity.packageName}.chat-attachments"
        val directory = File(activity.cacheDir, "chat-attachments").apply { mkdirs() }
        val file = File.createTempFile("saved-artifact", ".md", directory)
        return file to FileProvider.getUriForFile(activity, authority, file)
    }

    private fun pickDocument(code: Int, result: Intent?) {
        awaitFileAction("Save file")
        compose.onNodeWithText("Save file").performClick()
        val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
        compose.activityRule.scenario.onActivity {
            assertTrue(it.activityResultRegistry.dispatchResult(launch.requestCode, code, result))
        }
    }
}
