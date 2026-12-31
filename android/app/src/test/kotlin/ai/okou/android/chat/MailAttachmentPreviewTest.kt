package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.artifacts.*
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import androidx.compose.runtime.ProvidedValue
import androidx.compose.ui.test.*
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w412dp-h892dp-mdpi")
internal class MailAttachmentPreviewTest : MailAppPanelFixture() {
    private val viewerToolbarBack =
        hasContentDescription("Back") and inTag("artifact_image_toolbar")

    private fun str(id: Int) = compose.activity.getString(id)

    private fun att(name: String, mime: String, size: Long, id: String) =
        MailDraftAttachment(name, mime, size, id)

    private fun openAttachment(name: String) {
        text(name).scrollAndClick()
    }

    private fun closeViewerAndAssertPanel(waitCondition: (() -> Boolean)? = null) {
        node(viewerToolbarBack).performClick()
        if (waitCondition != null) compose.waitUntil(5_000, waitCondition)
        else waitGone(hasTestTag("artifact_image_toolbar"), 5_000)
        tag("mail-review-panel").assertIsDisplayed()
    }

    private fun withAttachmentPanel(
        vararg attachments: MailDraftAttachment,
        draft: MailDraft = mailDraft().copy(attachments = attachments.toList()),
        extraProviders: List<ProvidedValue<*>> = emptyList(),
        configure: (Fixture) -> Unit,
        onFinally: () -> Unit = {},
        block: (Fixture) -> Unit,
    ) =
        withMailFixture(
            draft = draft,
            mount = extraProviders.isEmpty(),
            configure = configure,
            onFinally = onFinally,
        ) { fixture ->
            if (extraProviders.isNotEmpty()) content(fixture, extraProviders = extraProviders)
            val card = hasTestTag("mail-review-card") and hasText(draft.subject)
            awaitMatch(card, 5_000).performClick()
            block(fixture)
        }

    @Test
    fun inFlightPreviewableDownloadStaysInFullScreenViewerAndCancelsOnBack() {
        val startedFile = AtomicReference<File?>()
        val downloadGate = CompletableDeferred<Unit>()
        val downloadCancelled = CompletableDeferred<Unit>()
        withAttachmentPanel(
            att("notes.txt", "text/plain", 32L, "txt-1"),
            configure = { fixture ->
                fixture.downloadPartHandler = { _, _, file, _ ->
                    startedFile.set(file)
                    try {
                        downloadGate.await()
                    } finally {
                        if (!downloadGate.isCompleted) downloadCancelled.complete(Unit)
                    }
                }
            },
            onFinally = { downloadGate.complete(Unit) },
        ) {
            openAttachment("notes.txt")
            compose.waitUntil(5_000) { startedFile.get() != null }
            val tempFile = checkNotNull(startedFile.get())
            assertTrue(tempFile.exists())
            tag("artifact_image_toolbar").assertIsDisplayed()
            tag("artifact_preview_title").assertTextEquals("notes.txt")
            desc(str(MediaR.string.artifact_share_file)).assertDoesNotExist()
            text(str(MediaR.string.artifact_preview_unavailable)).assertDoesNotExist()
            closeViewerAndAssertPanel { downloadCancelled.isCompleted && !tempFile.exists() }
            tag("artifact_image_toolbar").assertDoesNotExist()
        }
    }

    @Test
    fun failedPreviewableDownloadShowsUnavailableInFullScreenViewer() =
        withAttachmentPanel(
            att("report.pdf", "application/pdf", 512L, "pdf-1"),
            configure = { fixture ->
                fixture.downloadPartHandler = { _, _, _, _ ->
                    throw ApiFailure.IncompatibleResponse()
                }
            },
        ) {
            openAttachment("report.pdf")
            waitExists(hasText(str(ArtifactsR.string.artifact_pdf_unavailable)), 5_000)
            tag("artifact_image_toolbar").assertIsDisplayed()
            assertMissing(desc(str(MediaR.string.artifact_share_file)), text("Open with"))
            closeViewerAndAssertPanel()
        }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideWindowMailAttachmentOpensFullWindowWithoutExpandToggle() =
        withAttachmentPanel(
            att("wide.txt", "text/plain", 24L, "wide-1"),
            configure = { it.partText = "Wide mail attachment body" },
        ) {
            openAttachment("wide.txt")
            waitExists(hasText("Wide mail attachment body"), 5_000)
            desc(str(MediaR.string.artifact_preview_expand)).assertDoesNotExist()
            desc(str(MediaR.string.artifact_preview_collapse)).assertDoesNotExist()
            closeViewerAndAssertPanel()
        }

    @Test
    fun parameterizedJsonAttachmentContentTypePreviewsTextAndCleansStaleTempFiles() {
        val mailDir = compose.activity.cacheDir.resolve("chat-attachments/mail").apply { mkdirs() }
        val orphaned = File(mailDir, "mail-orphaned.part").apply { writeText("stale") }
        withAttachmentPanel(
            att("payload.json", "application/json; charset=utf-8", 12L, "1"),
            configure = { it.partText = """{"ok":true}""" },
        ) {
            openAttachment("payload.json")
            waitTag("artifact_json_preview", 5_000)
            assertDisplayed(partialText("\"ok\": true"), tag("artifact_preview_title"))
            assertMissing("Open with")
            assertFalse(orphaned.exists())
            closeViewerAndAssertPanel { mailDir.listFiles().orEmpty().isEmpty() }
        }
    }
}
