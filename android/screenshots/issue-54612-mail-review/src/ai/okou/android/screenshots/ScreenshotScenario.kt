package ai.okou.android.screenshots

import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.awaitChatList
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import android.content.res.Configuration
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun reviewsAttachmentAndAmbiguousSend() {
        val replacement = AtomicBoolean()
        withMail("normal", dark = false, replacement = replacement) { ui, sends ->
            ui.text("Product launch batch")
            ui.text("Launch update")
            ScreenshotCapture.capture("mail-cards.png")
            ui.action("Launch update").click()
            ui.text(R.string.mail_review_subject)
            ScreenshotCapture.capture("mail-detail.png")
            ui.reveal("launch-notes.txt").click()
            ui.text("The launch checklist is ready.")
            ScreenshotCapture.capture("mail-attachment.png")
            ui.action(R.string.updates_close).click()
            ui.action(R.string.mail_review_delete).click()
            ui.text(R.string.mail_review_delete_title)
            ScreenshotCapture.capture("mail-delete.png")
            ui.action(R.string.settings_cancel).click()
            replacement.set(true)
            ui.action(R.string.composer_send).click()
            ui.text(R.string.mail_review_changed)
            assertEquals(0, sends.get())
            ui.reveal("launch-notes.txt").click()
            ui.text("The launch checklist is final.")
            ScreenshotCapture.capture("mail-attachment-replaced.png")
            ui.action(R.string.updates_close).click()
            ui.action(R.string.composer_send).click()
            ui.text(R.string.mail_review_send_unconfirmed)
            ui.action(R.string.mail_review_check_status)
            assertEquals(1, sends.get())
            ScreenshotCapture.capture("mail-send-unconfirmed.png")
        }
    }

    @Test
    fun confirmedRateLimitLeavesTheDraftOpen() {
        withMail("rate-limited", dark = false, rateLimited = true) { ui, sends ->
            ui.action("Launch update").click()
            ui.text(R.string.mail_review_subject)
            ui.action(R.string.composer_send).click()
            ui.text(R.string.mail_review_rate_limited)
            ui.action(R.string.composer_send)
            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            assertFalse(
                device.hasObject(By.text(ui.app.getString(R.string.mail_review_check_status))),
            )
            assertEquals(1, sends.get())
            ScreenshotCapture.capture("mail-send-rate-limited.png")
        }
    }

    @Test
    fun batchBackAndDismissAtLargeFont() {
        withMail("large-light", dark = false, size = "320x800") { ui, _ ->
            ui.action("Product launch batch").click()
            ui.text("1 of 2 sent")
            ScreenshotCapture.capture("mail-batch-large-light.png")
            ui.reveal("Follow-up summary").click()
            ui.text(R.string.mail_review_sent)
            ScreenshotCapture.capture("mail-detail-large-light.png")
            ui.navigation
                .await(By.pkg(ui.app.packageName).desc(ui.app.getString(R.string.back)))
                .click()
            ui.text("1 of 2 sent")
            ui.action(R.string.chat_feedback_dismiss).click()
            ui.action("Product launch batch")
        }
    }

    @Test
    fun confirmsDeleteAndShowsReadOnlyReview() {
        withMail("deleted", dark = false) { ui, sends ->
            ui.action("Launch update").click()
            ui.text(R.string.mail_review_subject)
            ui.action(R.string.mail_review_delete).click()
            ui.text(R.string.mail_review_delete_title)
            ui.confirmDelete()
            ui.text(R.string.mail_review_deleted)
            ui.action(R.string.chat_feedback_dismiss)
            assertEquals(0, sends.get())
            ScreenshotCapture.capture("mail-deleted.png")
        }
    }

    @Test
    fun unconfirmedDeleteStaysLockedUntilReadback() {
        val deleted = AtomicBoolean()
        withMail("unconfirmed-delete", dark = false, delayedDelete = deleted) { ui, sends ->
            ui.action("Launch update").click()
            ui.text(R.string.mail_review_subject)
            ui.action(R.string.mail_review_delete).click()
            ui.text(R.string.mail_review_delete_title)
            ui.confirmDelete()
            ui.text(R.string.mail_review_delete_unconfirmed)
            ui.action(R.string.chat_feedback_dismiss).click()

            ui.action("Launch update").click()
            ui.text(R.string.mail_review_delete_unconfirmed)
            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            assertFalse(device.hasObject(By.text(ui.app.getString(R.string.composer_send))))
            assertFalse(device.hasObject(By.text(ui.app.getString(R.string.mail_review_delete))))
            ScreenshotCapture.capture("mail-delete-unconfirmed.png")

            deleted.set(true)
            ui.action(R.string.mail_review_check_status).click()
            ui.text(R.string.mail_review_deleted)
            assertEquals(0, sends.get())
        }
    }

    @Test
    fun outlookDeleteAcknowledgementShowsReconnectWhenTheDraftStillExists() {
        withMail("outlook-delete-reconnect", dark = false, outlookDeleteNeedsReconnect = true) {
            ui,
            _ ->
            ui.action("Launch update").click()
            ui.action(R.string.mail_review_delete).click()
            ui.confirmDelete()
            ui.text(R.string.mail_review_reconnect_required)
            ui.action(R.string.mail_review_reconnect)
            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            assertFalse(device.hasObject(By.text(ui.app.getString(R.string.mail_review_deleted))))
            ScreenshotCapture.capture("mail-outlook-delete-reconnect.png")
        }
    }

    @Test
    fun reconnectInCompactDarkWindow() {
        withMail("large-dark", dark = true, size = "320x460", reconnect = true) { ui, sends ->
            ui.text(R.string.mail_review_reconnect_required)
            ui.navigation
                .await(By.pkg(ui.app.packageName).scrollable(true))
                .scroll(Direction.UP, 0.75f)
            ui.reveal("Launch update").click()
            ui.text(R.string.mail_review_reconnect_required)
            ui.action(R.string.mail_review_reconnect)
            assertEquals(0, sends.get())
            ScreenshotCapture.capture("mail-reconnect-large-dark.png")
        }
    }

    private class MailUi(val app: TestOkouApplication, val navigation: ScreenshotNavigation) {
        fun text(id: Int) = text(app.getString(id))

        fun text(value: String) = navigation.await(By.pkg(app.packageName).text(value))

        fun action(id: Int) = action(app.getString(id))

        fun action(value: String) = navigation.await(selector(value))

        fun confirmDelete() {
            val cancel = action(R.string.settings_cancel)
            val delete = selector(app.getString(R.string.mail_review_delete))
            checkNotNull(cancel.parent?.findObject(delete)).click()
        }

        fun reveal(value: String) =
            navigation.reveal(
                By.pkg(app.packageName).scrollable(true),
                selector(value),
                requireFullAction = true,
            )

        private fun selector(value: String) =
            By.pkg(app.packageName).clickable(true).enabled(true).hasDescendant(By.text(value))
    }

    private fun withMail(
        name: String,
        dark: Boolean,
        size: String? = null,
        reconnect: Boolean = false,
        rateLimited: Boolean = false,
        delayedDelete: AtomicBoolean? = null,
        replacement: AtomicBoolean? = null,
        outlookDeleteNeedsReconnect: Boolean = false,
        exercise: (MailUi, AtomicInteger) -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as TestOkouApplication
        val authentication = app.authentication as TestAuthentication
        val originalAuth = authentication.state.value
        val originalChats = app.chatService
        val originalComposer = app.composerService
        val originalConnectors = app.connectorService
        val preferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val fixture = ChatListApiFixture()
        val device = UiDevice.getInstance(instrumentation)
        val ui = MailUi(app, ScreenshotNavigation(instrumentation))
        val deleted = delayedDelete ?: AtomicBoolean()
        val reconnectAfterDelete = AtomicBoolean()
        val sends = AtomicInteger()
        val originalSize =
            device.executeShellCommand("wm size").substringAfter("Override size:", "").trim()
        val density =
            device.executeShellCommand("wm density").substringAfter("Override density:", "").trim()
        val font = device.executeShellCommand("settings get system font_scale").trim()
        val night = device.executeShellCommand("cmd uimode night").substringAfter(':').trim()
        val failures = mutableListOf<Throwable>()
        var activity: ActivityScenario<MainActivity>? = null
        try {
            if (size != null) {
                device.executeShellCommand("wm size $size")
                device.executeShellCommand("wm density 160")
                device.executeShellCommand("settings put system font_scale 2.0")
            }
            device.executeShellCommand("cmd uimode night ${if (dark) "yes" else "no"}")
            fixture.historyReply =
                if (reconnect || outlookDeleteNeedsReconnect) "/mail/drafts/$first"
                else "/mail/drafts/$first\n\n/mail/drafts/batch?batch=$batch"
            fixture.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/feature-switches/enabled" ->
                        jsonResponse("""{"enabled":["mailBatchSend"]}""")
                    "/api/mail/batches/$batch" -> {
                        val status = if (deleted.get()) "deleted" else "draft"
                        jsonResponse(
                            """{"title":"Product launch batch","drafts":[{"mailDraftId":"$first","provider":"gmail","status":"$status"},{"mailDraftId":"$second","provider":"outlook","status":"sent"}]}""",
                        )
                    }
                    "/api/mail/drafts/$first" ->
                        if (request.method == "DELETE") {
                            if (delayedDelete != null) MockResponse().setResponseCode(503)
                            else {
                                if (outlookDeleteNeedsReconnect) reconnectAfterDelete.set(true)
                                else deleted.set(true)
                                MockResponse().setResponseCode(204)
                            }
                        } else {
                            val status = if (deleted.get()) "deleted" else "draft"
                            draft(
                                first,
                                "Launch update",
                                if (outlookDeleteNeedsReconnect) "outlook" else "gmail",
                                status,
                                reconnect || reconnectAfterDelete.get(),
                                replaced = replacement?.get() == true,
                            )
                        }
                    "/api/mail/drafts/$second" ->
                        draft(second, "Follow-up summary", "outlook", "sent")
                    "/api/mail/drafts/$first/attachments/launch-notes" ->
                        MockResponse()
                            .setHeader("Content-Type", "application/octet-stream")
                            .setBody(
                                if (replacement?.get() == true) "The launch checklist is final."
                                else "The launch checklist is ready.",
                            )
                    "/api/mail/drafts/$first/send" -> {
                        sends.incrementAndGet()
                        if (rateLimited)
                            jsonResponse(
                                    """{"error":{"code":"MAIL_RATE_LIMITED","message":"Wait before trying again."}}""",
                                )
                                .setResponseCode(400)
                                .setHeader("Retry-After", "30")
                        else MockResponse().setResponseCode(503)
                    }
                    else -> null
                }
            }
            app.chatService = fixture.service
            app.composerService = fixture.service
            app.connectorService = fixture.service.connectors
            authentication.state.value = testAuthenticationState()
            activity = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            activity.onActivity {
                val configuration = it.resources.configuration
                assertEquals(
                    if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO,
                    configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK,
                )
                if (size != null) {
                    assertEquals(320, configuration.screenWidthDp)
                    assertEquals(2f, configuration.fontScale, 0.01f)
                }
            }
            ui.text("Personal chat").click()
            exercise(ui, sends)
        } catch (failure: Throwable) {
            failures += failure
            runCatching { takeScreenshot().writeToTestStorage("$name-failure") }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
            runCatching {
                    TestStorage()
                        .openOutputFile("$name-hierarchy.xml")
                        .use(device::dumpWindowHierarchy)
                }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
        } finally {
            val originalFont =
                if (font.toFloatOrNull() == null) "settings delete system font_scale"
                else "settings put system font_scale $font"
            for (cleanup in
                listOf<() -> Unit>(
                    { activity?.close() },
                    fixture::close,
                    cache::restore,
                    { app.restoreApiPreferences(preferences) },
                    { app.chatService = originalChats },
                    { app.composerService = originalComposer },
                    { app.connectorService = originalConnectors },
                    { authentication.state.value = originalAuth },
                    { device.executeShellCommand(originalFont) },
                    { device.executeShellCommand("wm density ${density.ifBlank { "reset" }}") },
                    { device.executeShellCommand("wm size ${originalSize.ifBlank { "reset" }}") },
                    { device.executeShellCommand("cmd uimode night ${night.ifBlank { "auto" }}") },
                )) {
                runCatching(cleanup).exceptionOrNull()?.let(failures::add)
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun draft(
        id: String,
        subject: String,
        provider: String,
        status: String,
        reconnect: Boolean = false,
        replaced: Boolean = false,
    ): MockResponse {
        val messageId =
            if (provider == "gmail") {
                val version = if (replaced) "replaced-message" else "original-message"
                "\"gmailMessageId\":\"$version\","
            } else ""
        return jsonResponse(
            """{"mailDraftId":"$id","mailDraft":{${messageId}"provider":"$provider","from":"team@example.com","fromName":"Product team","to":["editor@example.com","reviewer@example.com"],"cc":["lead@example.com"],"bcc":[],"subject":"$subject","body":"Please review the details for the upcoming launch.","bodyHtml":"<p><strong>Please review</strong> the details for the upcoming launch.</p>","accessStatus":"${if (reconnect) "reconnect" else "ready"}","status":"$status","detailAvailable":${!reconnect},"attachments":[{"filename":"launch-notes.txt","contentType":"text/plain","size":30,"partId":"launch-notes"}]}}""",
        )
    }

    private companion object {
        const val first = "aa9b63e4-1b2c-41c3-8b45-3fc523c23111"
        const val second = "aa9b63e4-1b2c-41c3-8b45-3fc523c23112"
        const val batch = "aa9b63e4-1b2c-41c3-8b45-3fc523c23113"
    }
}
