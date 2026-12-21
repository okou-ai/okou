package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelStore
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    application = TestOkouApplication::class,
    qualifiers = "en-rUS-w412dp-h892dp-mdpi",
)
internal class PackageOpenConfirmationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun chatAttachmentFilePreviewPromptsBeforeOpeningApkAndCancelsCleanly() {
        val attachmentsDir = File(compose.activity.cacheDir, "chat-attachments").apply { mkdirs() }
        val apkFile =
            File(attachmentsDir, "release.apk").apply { writeBytes("apk-data".toByteArray()) }
        val replacementApk =
            File(attachmentsDir, "release-v2.apk").apply { writeBytes("apk-v2".toByteArray()) }
        val fileState = mutableStateOf<LocalFileState>(LocalFileState.Ready(apkFile))
        try {
            compose.setContent {
                OkouTheme(dark = false) {
                    CompositionLocalProvider(LocalDestinationInteractive provides true) {
                        ChatAttachmentFilePreview(
                            filename = "release.apk",
                            contentType = "application/octet-stream",
                            size = apkFile.length(),
                            file = fileState.value,
                            close = {},
                        )
                    }
                }
            }

            val openLabel = str(MediaR.string.artifact_open_with)
            val title = str(MediaR.string.artifact_open_package_title)
            val confirm = str(MediaR.string.artifact_open_package_confirm)
            val cancel = str(UiR.string.settings_cancel)

            compose.onNodeWithText(openLabel).assertIsEnabled().performClick()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose
                .onNodeWithText(
                    compose.activity.getString(
                        MediaR.string.artifact_open_package_message,
                        "release.apk",
                    ),
                )
                .assertIsDisplayed()

            compose.onNodeWithText(cancel).performClick()
            compose.waitForIdle()
            compose.onNodeWithText(title).assertDoesNotExist()
            assertNull(shadowOf(compose.activity).nextStartedActivity)

            // Replacing the backing file at the same display name dismisses the pending prompt.
            compose.onNodeWithText(openLabel).assertIsEnabled().performClick()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose.runOnIdle { fileState.value = LocalFileState.Ready(replacementApk) }
            compose.waitForIdle()
            compose.onNodeWithText(title).assertDoesNotExist()
            assertNull(shadowOf(compose.activity).nextStartedActivity)

            compose.onNodeWithText(openLabel).assertIsEnabled().performClick()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose.onNodeWithText(confirm).performClick()

            var launched: Intent? = null
            compose.waitUntil(5_000) {
                launched = shadowOf(compose.activity).nextStartedActivity
                launched != null
            }
            val view = checkNotNull(launched)
            assertEquals(Intent.ACTION_VIEW, view.action)
            assertEquals("application/vnd.android.package-archive", view.type)
            assertEquals(
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
                view.flags and
                    (Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
            )
            val uri = checkNotNull(view.data)
            assertEquals("content", uri.scheme)
            assertEquals(uri, view.clipData?.getItemAt(0)?.uri)
            assertEquals("release.apk", view.clipData?.description?.label)
        } finally {
            apkFile.delete()
            replacementApk.delete()
        }
    }

    @Test
    fun chatAttachmentFilePreviewPromptsForSplitBundlesAndPreservesConcreteMime() {
        val attachmentsDir = File(compose.activity.cacheDir, "chat-attachments").apply { mkdirs() }
        val bundleFile =
            File(attachmentsDir, "split.apkm").apply { writeBytes("apkm-data".toByteArray()) }
        val filenameState = mutableStateOf("bundle.xapk")
        val contentTypeState = mutableStateOf("application/octet-stream")
        try {
            compose.setContent {
                OkouTheme(dark = false) {
                    CompositionLocalProvider(LocalDestinationInteractive provides true) {
                        ChatAttachmentFilePreview(
                            filename = filenameState.value,
                            contentType = contentTypeState.value,
                            size = bundleFile.length(),
                            file = LocalFileState.Ready(bundleFile),
                            close = {},
                        )
                    }
                }
            }

            val openLabel = str(MediaR.string.artifact_open_with)
            val title = str(MediaR.string.artifact_open_package_title)
            val confirm = str(MediaR.string.artifact_open_package_confirm)

            // .xapk with generic MIME prompts and opens with generic MIME + ClipData.
            compose.onNodeWithText(openLabel).performClick()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose.onNodeWithText(confirm).performClick()
            var xapkLaunched: Intent? = null
            compose.waitUntil(5_000) {
                xapkLaunched = shadowOf(compose.activity).nextStartedActivity
                xapkLaunched != null
            }
            assertEquals("application/octet-stream", checkNotNull(xapkLaunched).type)
            assertEquals("bundle.xapk", checkNotNull(xapkLaunched).clipData?.description?.label)

            // .apkm with concrete MIME prompts and preserves application/vnd.apkm.
            compose.runOnIdle {
                filenameState.value = "split.apkm"
                contentTypeState.value = "application/vnd.apkm"
            }
            compose.waitForIdle()
            compose.onNodeWithText(openLabel).performClick()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose.onNodeWithText(confirm).performClick()
            var apkmLaunched: Intent? = null
            compose.waitUntil(5_000) {
                apkmLaunched = shadowOf(compose.activity).nextStartedActivity
                apkmLaunched != null
            }
            assertEquals("application/vnd.apkm", checkNotNull(apkmLaunched).type)
            assertEquals("split.apkm", checkNotNull(apkmLaunched).clipData?.description?.label)

            // .apks with concrete MIME prompts and preserves application/zip.
            compose.runOnIdle {
                filenameState.value = "set.apks"
                contentTypeState.value = "application/zip"
            }
            compose.waitForIdle()
            compose.onNodeWithText(openLabel).performClick()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose.onNodeWithText(confirm).performClick()
            var apksLaunched: Intent? = null
            compose.waitUntil(5_000) {
                apksLaunched = shadowOf(compose.activity).nextStartedActivity
                apksLaunched != null
            }
            assertEquals("application/zip", checkNotNull(apksLaunched).type)
            assertEquals("set.apks", checkNotNull(apksLaunched).clipData?.description?.label)
        } finally {
            bundleFile.delete()
        }
    }

    @Test
    fun chatAttachmentFilePreviewOpensNonPackageOfficeFileDirectlyWithConcreteMimeAndClipData() {
        val attachmentsDir = File(compose.activity.cacheDir, "chat-attachments").apply { mkdirs() }
        val docxFile =
            File(attachmentsDir, "report.docx").apply {
                writeBytes("PK\u0003\u0004docx".toByteArray())
            }
        try {
            compose.setContent {
                OkouTheme(dark = false) {
                    CompositionLocalProvider(LocalDestinationInteractive provides true) {
                        ChatAttachmentFilePreview(
                            filename = "report.docx",
                            contentType = "application/octet-stream",
                            size = docxFile.length(),
                            file = LocalFileState.Ready(docxFile),
                            close = {},
                        )
                    }
                }
            }

            compose.onNodeWithText(str(MediaR.string.artifact_open_with)).performClick()
            compose
                .onNodeWithText(str(MediaR.string.artifact_open_package_title))
                .assertDoesNotExist()

            var launched: Intent? = null
            compose.waitUntil(5_000) {
                launched = shadowOf(compose.activity).nextStartedActivity
                launched != null
            }
            val view = checkNotNull(launched)
            assertEquals(Intent.ACTION_VIEW, view.action)
            assertEquals(
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                view.type,
            )
            assertEquals(
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
                view.flags and
                    (Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
            )
            val uri = checkNotNull(view.data)
            assertEquals(uri, view.clipData?.getItemAt(0)?.uri)
            assertEquals("report.docx", view.clipData?.description?.label)
        } finally {
            docxFile.delete()
        }
    }

    @Test
    fun localFileViewerPromptsForPackageMimeAndRespectsCancelAndAccessRevocation() {
        val file =
            File(compose.activity.cacheDir, "disguised-package.txt").apply {
                writeText("package payload")
            }
        val canAccessState = mutableStateOf(true)
        val fileState = mutableStateOf<LocalFileState>(LocalFileState.Ready(file))
        try {
            compose.setContent {
                OkouTheme(dark = false) {
                    CompositionLocalProvider(LocalDestinationInteractive provides true) {
                        LocalFileViewer(
                            item =
                                LocalFilePreviewItem(
                                    accessKey = "pkg-local",
                                    kind = LocalFilePreviewKind.Document,
                                    filename = "disguised-package.txt",
                                    contentType = "application/vnd.android.package-archive\u0000",
                                    size = file.length(),
                                    file = fileState.value,
                                ),
                            wide = false,
                            onBack = {},
                            canAccess = { canAccessState.value },
                        )
                    }
                }
            }

            val moreDesc = str(UiR.string.chat_more_actions)
            val openWithLabel = str(MediaR.string.artifact_open_with)
            val title = str(MediaR.string.artifact_open_package_title)
            val confirm = str(MediaR.string.artifact_open_package_confirm)
            val cancel = str(UiR.string.settings_cancel)
            val cache = File(compose.activity.cacheDir, "artifact-shares")
            val beforeCopies = cache.list()?.toSet().orEmpty()

            val moreControl =
                hasContentDescription(moreDesc) and
                    hasAnyAncestor(hasTestTag("artifact_image_toolbar"))

            fun tapOverflowOpenWith() {
                compose.waitUntilExactlyOneExists(moreControl, 5_000)
                compose.onNode(moreControl).performClick()
                compose.waitUntilExactlyOneExists(hasText(openWithLabel), 5_000)
                compose.onNodeWithText(openWithLabel).performClick()
            }

            // Cancel aborts without staging or launching ACTION_VIEW.
            tapOverflowOpenWith()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose.onNodeWithText(cancel).performClick()
            compose.waitForIdle()
            compose.onNodeWithText(title).assertDoesNotExist()
            assertNull(shadowOf(compose.activity).nextStartedActivity)
            assertEquals(beforeCopies, cache.list()?.toSet().orEmpty())

            // Revoking access disables confirmation so the handoff cannot proceed.
            tapOverflowOpenWith()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose.runOnIdle { canAccessState.value = false }
            compose.waitForIdle()
            compose.onNodeWithText(confirm).assertIsNotEnabled()
            compose.onNodeWithText(cancel).performClick()
            compose.waitForIdle()
            assertNull(shadowOf(compose.activity).nextStartedActivity)
            compose.runOnIdle { canAccessState.value = true }
            compose.waitForIdle()

            // Revoking file availability while dialog is visible dismisses it immediately.
            tapOverflowOpenWith()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose.runOnIdle { fileState.value = LocalFileState.Unavailable }
            compose.waitForIdle()
            compose.onNodeWithText(title).assertDoesNotExist()
            compose.onNode(moreControl).assertDoesNotExist()
            assertNull(shadowOf(compose.activity).nextStartedActivity)

            // Restoring file and confirming launches ACTION_VIEW with package-archive MIME.
            compose.runOnIdle { fileState.value = LocalFileState.Ready(file) }
            tapOverflowOpenWith()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose.onNodeWithText(confirm).performClick()

            var launched: Intent? = null
            compose.waitUntil(5_000) {
                launched = shadowOf(compose.activity).nextStartedActivity
                launched != null
            }
            val view = checkNotNull(launched)
            assertEquals(Intent.ACTION_VIEW, view.action)
            assertEquals("application/vnd.android.package-archive", view.type)
            assertEquals("disguised-package.txt", view.clipData?.description?.label)
        } finally {
            file.delete()
        }
    }

    @Test
    fun mailPartPreviewRoutesApkAttachmentThroughConfirmationPrompt() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val service =
            object : MailDraftService {
                override suspend fun get(id: String): MailDraft = error("Unused in test")

                override suspend fun getBatch(id: String): MailDraftBatch = error("Unused in test")

                override fun reviewBatch(id: String) = error("Unused in test")

                override suspend fun sendReviewed(
                    id: String,
                    messageId: String,
                    answer: GmailAnswer?,
                ): Nothing = error("Unexpected Gmail review")

                override suspend fun send(id: String): MailDraft = error("Unused in test")

                override suspend fun sendBatch(ids: List<String>): MailDraftBatchSendResponse =
                    error("Unused in test")

                override suspend fun delete(id: String) = Unit

                override suspend fun part(id: String, partId: String, maxBytes: Long): ByteArray =
                    error("Unused in test")

                override suspend fun downloadPart(
                    id: String,
                    partId: String,
                    file: File,
                    maxBytes: Long,
                ) {
                    file.writeBytes("mail-apk".toByteArray())
                }
            }
        val store = ViewModelStore()
        val switches = WorkspaceFeatureSwitches({ emptySet() }).also { store.put("switches", it) }
        val model = MailDraftModel(service, switches, { throw it }, scope)
        val attachment =
            MailDraftAttachment(
                filename = "ci-build.apk",
                contentType = "application/octet-stream",
                size = 8L,
                partId = "att-apk",
            )
        try {
            compose.setContent {
                OkouTheme(dark = false) {
                    CompositionLocalProvider(LocalDestinationInteractive provides true) {
                        MailPartPreview(
                            model = model,
                            id = "10000000-0000-4000-8000-000000000099",
                            part = attachment,
                            attachmentHost = AppMailAttachmentHost,
                            close = {},
                        )
                    }
                }
            }

            val openLabel = str(MediaR.string.artifact_open_with)
            val title = str(MediaR.string.artifact_open_package_title)
            val confirm = str(MediaR.string.artifact_open_package_confirm)
            val cancel = str(UiR.string.settings_cancel)

            compose.waitUntilExactlyOneExists(hasText(openLabel), 5_000)
            compose.onNodeWithText(openLabel).performClick()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose
                .onNodeWithText(
                    compose.activity.getString(
                        MediaR.string.artifact_open_package_message,
                        "ci-build.apk",
                    ),
                )
                .assertIsDisplayed()

            compose.onNodeWithText(cancel).performClick()
            compose.waitForIdle()
            assertNull(shadowOf(compose.activity).nextStartedActivity)

            compose.onNodeWithText(openLabel).performClick()
            compose.waitUntilExactlyOneExists(hasText(title), 5_000)
            compose.onNodeWithText(confirm).performClick()

            var launched: Intent? = null
            compose.waitUntil(5_000) {
                launched = shadowOf(compose.activity).nextStartedActivity
                launched != null
            }
            val view = checkNotNull(launched)
            assertEquals(Intent.ACTION_VIEW, view.action)
            assertEquals("application/vnd.android.package-archive", view.type)
            assertEquals(
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
                view.flags and
                    (Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
            )
            val uri = checkNotNull(view.data)
            assertEquals("${compose.activity.packageName}.artifact-shares", uri.authority)
            assertEquals(uri, view.clipData?.getItemAt(0)?.uri)
            assertEquals("ci-build.apk", view.clipData?.description?.label)
        } finally {
            scope.cancel()
            compose.runOnIdle { store.clear() }
        }
    }

    @Test
    fun mailPartPreviewOpenWithStagesCopyThatSurvivesSheetDismissal() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var downloadedFile: File? = null
        val service =
            object : MailDraftService {
                override suspend fun get(id: String): MailDraft = error("Unused in test")

                override suspend fun getBatch(id: String): MailDraftBatch = error("Unused in test")

                override fun reviewBatch(id: String) = error("Unused in test")

                override suspend fun sendReviewed(
                    id: String,
                    messageId: String,
                    answer: GmailAnswer?,
                ): Nothing = error("Unexpected Gmail review")

                override suspend fun send(id: String): MailDraft = error("Unused in test")

                override suspend fun sendBatch(ids: List<String>): MailDraftBatchSendResponse =
                    error("Unused in test")

                override suspend fun delete(id: String) = Unit

                override suspend fun part(id: String, partId: String, maxBytes: Long): ByteArray =
                    error("Unused in test")

                override suspend fun downloadPart(
                    id: String,
                    partId: String,
                    file: File,
                    maxBytes: Long,
                ) {
                    downloadedFile = file
                    file.writeBytes("mail-staged-bytes".toByteArray())
                }
            }
        val store = ViewModelStore()
        val switches = WorkspaceFeatureSwitches({ emptySet() }).also { store.put("switches", it) }
        val model = MailDraftModel(service, switches, { throw it }, scope)
        val attachment =
            MailDraftAttachment(
                filename = "brief.docx",
                contentType = "application/octet-stream",
                size = 17L,
                partId = "att-docx",
            )
        val visible = mutableStateOf(true)
        try {
            compose.setContent {
                OkouTheme(dark = false) {
                    CompositionLocalProvider(LocalDestinationInteractive provides true) {
                        if (visible.value) {
                            MailPartPreview(
                                model = model,
                                id = "10000000-0000-4000-8000-000000000100",
                                part = attachment,
                                attachmentHost = AppMailAttachmentHost,
                                close = { visible.value = false },
                            )
                        }
                    }
                }
            }

            val openLabel = str(MediaR.string.artifact_open_with)
            compose.waitUntilExactlyOneExists(hasText(openLabel), 5_000)
            compose.onNodeWithText(openLabel).performClick()

            var launched: Intent? = null
            compose.waitUntil(5_000) {
                launched = shadowOf(compose.activity).nextStartedActivity
                launched != null
            }
            val uri = checkNotNull(checkNotNull(launched).data)
            assertEquals("${compose.activity.packageName}.artifact-shares", uri.authority)

            // Closing the preview sheet deletes MailPartPreview's temp file; the staged copy stays
            // readable.
            compose.onNodeWithText(str(UiR.string.updates_close)).performClick()
            compose.waitUntil(5_000) {
                compose.runOnIdle {
                    shadowOf(Looper.getMainLooper()).idle()
                    downloadedFile?.exists() == false
                }
            }
            val bytes =
                checkNotNull(compose.activity.contentResolver.openInputStream(uri)).use {
                    it.readBytes()
                }
            assertEquals("mail-staged-bytes", bytes.decodeToString())
        } finally {
            scope.cancel()
            compose.runOnIdle { store.clear() }
        }
    }

    @Test
    fun chatAttachmentFilePreviewReportsPrepareFailureAsOpenFailedInsteadOfDenied() {
        val missingFile = File(compose.activity.cacheDir, "missing-attachment.bin")
        missingFile.delete()
        compose.setContent {
            OkouTheme(dark = false) {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    ChatAttachmentFilePreview(
                        filename = "missing-attachment.bin",
                        contentType = "application/octet-stream",
                        size = 12L,
                        file = LocalFileState.Ready(missingFile),
                        close = {},
                    )
                }
            }
        }

        val openLabel = str(MediaR.string.artifact_open_with)
        compose.onNodeWithText(openLabel).assertIsEnabled().performClick()
        compose.waitUntilExactlyOneExists(hasText(str(MediaR.string.artifact_open_failed)), 5_000)
        compose.onNodeWithText(str(MediaR.string.artifact_open_denied)).assertDoesNotExist()
        assertNull(shadowOf(compose.activity).nextStartedActivity)
    }

    private fun str(id: Int): String = compose.activity.getString(id)
}
