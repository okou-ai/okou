package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@Config(qualifiers = "en-rUS-w412dp-h892dp-mdpi")
internal class MailAttachmentSaveTest : MailAppPanelFixture() {
    private val binary = MailDraftAttachment("notes.bin", "application/octet-stream", 8, "1")
    private val document = MailDraftAttachment("notes.txt", "text/plain", 8, "1")

    @Test
    fun restoredSheetSavesOnceWhenThePartArrivesAfterTheDestination() = verifyRestoredSave(binary)

    @Test
    fun restoredViewerSavesOnceWhenThePartArrivesAfterTheDestination() =
        verifyRestoredSave(document)

    private fun verifyRestoredSave(part: MailDraftAttachment) =
        withSaveDuringReload(part) { reload, output ->
            reload.complete("original")
            waitExists(hasText(str(MediaR.string.artifact_saved)), 5_000)
            assertEquals("original", output.toString(Charsets.UTF_8.name()))
        }

    @Test
    fun restoredSheetRejectsChangedBytesBeforeMessageRefresh() =
        withSaveDuringReload(binary) { reload, old ->
            reload.complete("modified")
            clickSave()
            val current = returnDestination("current.bin")
            waitExists(hasText(str(MediaR.string.artifact_saved)), 5_000)
            assertEquals("modified", current.toString(Charsets.UTF_8.name()))
            assertEquals(0, old.size())
        }

    @Test
    fun restoredSheetStopsSavingWhenThePartDownloadFails() =
        withSaveDuringReload(binary) { reload, output ->
            reload.completeExceptionally(IOException("Unavailable"))
            waitExists(hasText(str(MediaR.string.artifact_save_failed)), 5_000)
            assertEquals(0, output.size())
        }

    private fun withSaveDuringReload(
        part: MailDraftAttachment,
        verify: (CompletableDeferred<String>, ByteArrayOutputStream) -> Unit,
    ) {
        val reloading = CompletableDeferred<Unit>()
        val reload = CompletableDeferred<String>()
        var downloads = 0
        withMailFixture(mount = false, onFinally = { reload.cancel() }) { fixture ->
            fixture.downloadPartHandler = { _, _, file, _ ->
                downloads++
                val contents =
                    if (downloads == 1) "original" else reloading.signalAndAwait { reload.await() }
                file.writeText(contents)
            }
            val scenario = compose.activityRule.scenario
            fun attach() = scenario.onActivity { activity ->
                activity.setContent {
                    OkouTheme(dark = false) {
                        MailPartPreview(
                            model = fixture.model,
                            id = firstMailId,
                            part = part,
                            attachmentHost = AppMailAttachmentHost,
                            canAccess = { true },
                            revision = "message-1",
                            close = {},
                        )
                    }
                }
            }
            attach()
            clickSave(part)
            val output =
                returnDestination(part.filename) {
                    // The full-screen Dialog owns a separate saved state registry.
                    scenario.recreate()
                    attach()
                    compose.waitUntil(5_000) { reloading.isCompleted }
                }
            compose.waitForIdle()
            assertEquals(0, output.size())
            if (part == document) waitExists(hasText(str(MediaR.string.artifact_saving)), 5_000)
            text(str(MediaR.string.artifact_save_failed)).assertDoesNotExist()
            verify(reload, output)
            assertEquals(2, downloads)
        }
    }

    @Test
    fun sheetRejectsPickerResultWhenTheReviewClosesBeforeRecomposition() = verifyRevokedSave(binary)

    @Test
    fun viewerRejectsPickerResultWhenTheReviewClosesBeforeRecomposition() =
        verifyRevokedSave(document)

    private fun verifyRevokedSave(part: MailDraftAttachment) {
        val draft = mailDraft().copy(attachments = listOf(part))
        withMailFixture(draft = draft, mount = false) { fixture ->
            fixture.partText = "original"
            val owner = TestLifecycleOwner(Lifecycle.State.RESUMED)
            content(fixture, extraProviders = listOf(LocalLifecycleOwner provides owner))
            awaitMatch(hasTestTag("mail-review-card") and hasText(draft.subject), 5_000)
                .performClick()
            text(part.filename).scrollAndClick()
            clickSave(part)
            val output =
                returnDestination(part.filename) {
                    // Keep the last ready file on screen while the picker covers the panel.
                    onIdle { owner.currentState = Lifecycle.State.CREATED }
                    onIdle { fixture.model.closeDraftReview(firstMailId) }
                }
            waitExists(hasText(str(MediaR.string.artifact_save_denied)), 5_000)
            assertEquals(0, output.size())
        }
    }

    @Test
    fun replacingGmailMessageWithIdenticalAttachmentMetadataDiscardsOldDestination() {
        val original = mailDraft().copy(gmailMessageId = "message-1", attachments = listOf(binary))
        val replacement = SuspendGate()
        withMailFixture(draft = original, onFinally = { replacement.release.complete(Unit) }) {
            fixture ->
            fixture.partText = "original"
            awaitMatch(hasTestTag("mail-review-card") and hasText(original.subject), 5_000)
                .performClick()
            text(binary.filename).scrollAndClick()
            clickSave()
            val old =
                returnDestination("old.bin") {
                    onIdle {
                        fixture.downloadPartHandler = { _, _, file, _ ->
                            replacement.hold()
                            file.writeText("modified")
                        }
                        fixture.replaceFirstDraft(original.copy(gmailMessageId = "message-2"))
                    }
                    compose.waitUntil(5_000) { replacement.started.isCompleted }
                    waitGone(hasText(str(UiR.string.instructions_save)), 5_000)
                    replacement.release.complete(Unit)
                    waitExists(hasText(str(UiR.string.instructions_save)), 5_000)
                }
            clickSave()
            val current = returnDestination("current.bin")
            waitExists(hasText(str(MediaR.string.artifact_saved)), 5_000)
            assertEquals("modified", current.toString(Charsets.UTF_8.name()))
            assertEquals(0, old.size())
        }
    }

    private fun str(id: Int) = compose.activity.getString(id)

    private fun clickSave(part: MailDraftAttachment = binary) {
        if (part == document) {
            awaitDescription(str(UiR.string.chat_more_actions), 5_000).performClick()
            awaitLabel(str(MediaR.string.artifact_save), 5_000).assertEnabledAndClick()
            return
        }
        awaitMatch(hasText(str(UiR.string.instructions_save)) and isEnabled(), 5_000).performClick()
    }

    private fun returnDestination(
        name: String,
        beforeResult: () -> Unit = {},
    ): ByteArrayOutputStream {
        val launch = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, launch.intent.action)
        val uri = Uri.parse("content://save-fixture/$name")
        val output = ByteArrayOutputStream()
        shadowOf(compose.activity.contentResolver).registerOutputStream(uri, output)
        beforeResult()
        compose.activityRule.scenario.onActivity {
            assertTrue(
                it.activityResultRegistry.dispatchResult(
                    launch.requestCode,
                    Activity.RESULT_OK,
                    Intent().setData(uri),
                ),
            )
        }
        return output
    }
}
