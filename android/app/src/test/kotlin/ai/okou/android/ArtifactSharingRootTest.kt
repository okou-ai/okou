package ai.okou.android

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.core.content.*
import java.io.*
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

internal class ArtifactSharingRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun authorizedFileSharesOriginalBytesWithAReadOnlyGrant() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        openFile(fixture.checklist.title)
        awaitDescription("Share file").performClick()

        val intent = awaitLaunchedIntent()
        assertChooserSend(intent, "text/markdown", "checklist.md", fixture.checklistBody)
        val expected = listOf("/api/artifact-references/checklist1.md/download")
        assertEquals(expected, fixture.requestedDownloads)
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
        awaitDescription("Share file").clickAndExpect { text("File saved").assertDoesNotExist() }
        awaitText("Couldn’t share this file.")
        val pane = tag("artifact_preview").bounds()
        val feedback = tag("artifact_action_feedback").bounds()
        assertEquals(16.dp, feedback.left - pane.left)
        assertEquals(16.dp, pane.right - feedback.right)
        // It stays above the item count, which stands 8 dp over the page's end.
        val count = tag("artifact_preview_count").bounds()
        assertEquals(8.dp, pane.bottom - count.bottom)
        assertEquals(8.dp, count.top - feedback.bottom)
        openArtifactActions()
        assertMissing(desc("Share file"), text("Save file"))
        closeArtifactActions()
        awaitText(fixture.checklist.title)
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }

    @Test
    fun revokedSentChatFileShareKeepsPreviewAndWithdrawsOriginalActions() {
        val fixture = ChatFilePreviewFixture(app.fixture)
        openChatFile(fixture)
        fixture.denied = true
        desc("Share file").clickAndExpect { awaitText("Couldn’t share this file.") }
        assertMissing(desc("Share file"), text("Save file"))
        text(fixture.preview).assertIsDisplayed()
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }

    @Test
    fun openWithReportsDeniedAccessAndRemovesInlineAndOverflowActions() {
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        stubChecklistAsFile(fixture, downloadStatusCode = 403)

        openFile(fixture.checklist.title)
        awaitText("No preview is available for this file")
        tag("artifact_open_with_button").assertDisplayedAndClick()

        awaitText("Couldn’t open this file.")
        tag("artifact_open_with_button").assertDoesNotExist()
        openArtifactActions()
        assertMissing(text("Open with"), desc("Share file"), text("Save file"))
        closeArtifactActions()
        assertNull(shadowOf(compose.activity).nextStartedActivity)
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
        val actual =
            intent.flags and
                (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, actual)
        assertEquals("content", uri.scheme)
        assertEquals("${compose.activity.packageName}.artifact-shares", uri.authority)
        assertEquals(uri, intent.clipData?.getItemAt(0)?.uri)
        assertEquals(label, intent.clipData?.description?.label)
        if (expectedBody != null) {
            val actual =
                compose.activity.contentResolver.openInputStream(uri)?.bufferedReader()?.use {
                    it.readText()
                }
            assertEquals(expectedBody, actual)
        }
        if (expectedSize != null) {
            val actual =
                compose.activity.contentResolver.openInputStream(uri)?.use { it.readBytes().size }
            assertEquals(expectedSize, actual)
        }
    }

    private fun stubChecklistAsFile(
        fixture: ArtifactApiFixture,
        filename: String = "quarterly-report.docx",
        contentType: String = "application/octet-stream",
        body: String = "docx",
        downloadStatusCode: Int = 200,
    ) {
        val bytesUrl = app.fixture.server.url("/artifact-bytes/custom-file").toString()
        interceptCommands { request, prior ->
            when (request.requestUrl?.encodedPath) {
                "/api/artifacts/catalog/${fixture.checklist.id}" ->
                    """{"id":"${fixture.checklist.id}","kind":"file","title":"${fixture.checklist.title}","thumbnail":null,"createdAt":"2026-12-17T10:00:00.000Z","updatedAt":"2026-12-17T10:00:00.000Z","file":{"id":"${fixture.checklist.id}","filename":"$filename","contentType":"$contentType","size":${body.length},"url":"/artifacts/checklist1.md","previewImageUrl":null}}"""
                        .toJsonResponse()
                "/api/artifact-references/checklist1.md" ->
                    """{"artifactId":"${fixture.checklist.id}","url":"$bytesUrl","expiresAt":"2026-12-18T10:00:00.000Z","downloadUrl":"$bytesUrl","downloadAllowed":true,"filename":"$filename","contentType":"$contentType","target":{"kind":"file","id":"${fixture.checklist.id}"}}"""
                        .toJsonResponse()
                "/api/artifact-references/checklist1.md/download" -> {
                    fixture.requestedDownloads.add(
                        "/api/artifact-references/checklist1.md/download",
                    )
                    fixture.beforeDownload()
                    if (downloadStatusCode != 200)
                        MockResponse().setResponseCode(downloadStatusCode)
                    else
                        """{"kind":"file","filename":"$filename","contentType":"$contentType","url":"$bytesUrl"}"""
                            .toJsonResponse()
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
        app.responseGate.signalAndAwait { waitTag("workspace_search_entry") }
        openArtifactsHub()
        clickAfter(title)
    }
}
