package ai.okou.android.screenshots

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ConversationShareApiFixture
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.MainActivity
import ai.okou.android.SHARE_ANSWER_ID
import ai.okou.android.SHARE_QUESTION_ID
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.awaitChatList
import ai.okou.android.historyEventWire
import ai.okou.android.testAuthenticationState
import android.app.UiModeManager
import android.content.res.Configuration
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as TestOkouApplication
    private val device = UiDevice.getInstance(instrumentation)
    private val navigation = ScreenshotNavigation(instrumentation)

    private fun selector(label: String) = By.pkg(app.packageName).text(label)

    private fun description(label: String) = By.pkg(app.packageName).desc(label)

    private fun capture(file: String) {
        device.waitForIdle()
        ScreenshotCapture.capture("$file.png")
    }

    @Test
    fun conversation() =
        withChat("conversation", dark = false) {
            text("Use /review for @Launch/notes.md")
            capture("chat-light")
            navigation.await(description("Chat actions")) { it.isEnabled }.click()
            text("Share conversation").click()
            text("Selected: 0")
            text("Select all").click()
            text("Selected: 2")
            capture("selection-light")
            text("Preview").click()
            text("Only me")
            text("Create link")
            capture("preview-light")
            navigation.scrollToEnd(By.pkg(app.packageName).scrollable(true))
            text("Use /review for @Launch/notes.md")
            text("brief.pdf")
            capture("snapshot-light")
        }

    @Test
    fun incompleteReply() =
        withChat("incomplete", dark = true) {
            navigation.await(description("Share reply")) { it.isEnabled }.click()
            text("Only me")
            text("The link may include content you can’t preview.")
            capture("reply-dark")
            navigation.scrollToEnd(By.pkg(app.packageName).scrollable(true))
            text("This content can’t be displayed on Android.")
            capture("snapshot-dark")
        }

    @Test
    fun compactReply() =
        withChat("compact", dark = true, narrow = true) {
            navigation.await(description("Share reply")) { it.isEnabled }.click()
            text("Only me")
            text("Create link")
            navigation.scrollToEnd(By.pkg(app.packageName).scrollable(true))
            text("Use /review for @Launch/notes.md")
            capture("reply-320dp-200pct")
        }

    @Test
    fun compactLightReply() =
        withChat("compact-light", dark = false, narrow = true) {
            navigation.await(description("Share reply")) { it.isEnabled }.click()
            text("Only me")
            text("Create link")
            navigation.scrollToEnd(By.pkg(app.packageName).scrollable(true))
            text("Use /review for @Launch/notes.md")
            capture("reply-light-320dp-200pct")
        }

    private val subject =
        """A new email arrived from team@example.test with subject "December planning and review for the launch of the new project - private budget"."""

    @Test
    fun triggerReply() =
        withChat("trigger", dark = false) {
            navigation.await(description("Share reply")) { it.isEnabled }.click()
            text("Only me")
            text("Create link")
            navigation.scrollToEnd(By.pkg(app.packageName).scrollable(true))
            text(subject)
            capture("trigger-light")
        }

    @Test
    fun workflowAttachmentReply() =
        withChat("report", dark = true) {
            navigation.await(description("Share reply")) { it.isEnabled }.click()
            text("Only me")
            text("Create link")
            navigation.scrollToEnd(By.pkg(app.packageName).scrollable(true))
            text("Weekly report")
            text("brief.pdf")
            capture("workflow-dark")
        }

    @Test
    fun annotatedReply() =
        withChat("annotated", dark = false) {
            navigation.await(description("Share reply")) { it.isEnabled }.click()
            text("Only me")
            text("The link may include content you can’t preview.")
            navigation.scrollToEnd(By.pkg(app.packageName).scrollable(true))
            text("plan.v2.annotated.png")
            text("https://example.org/docs@Reports/artifacts/ab12cd34ef.pdf")
            capture("annotated-light")
        }

    private val upload = "https://api.example.test/api/web/./file-url?file_id=demo#"

    @Test
    fun uploadReply() =
        withChat("upload", dark = true) {
            navigation.await(description("Share reply")) { it.isEnabled }.click()
            text("Only me")
            text("The link may include content you can’t preview.")
            navigation.scrollToEnd(By.pkg(app.packageName).scrollable(true))
            text("$upload/review")
            capture("upload-dark")
        }

    private val ordinary = "https://example.org/browse?next=/artifacts/info#"

    @Test
    fun ordinaryLinkReply() =
        withChat("ordinary", dark = false) {
            navigation.await(description("Share reply")) { it.isEnabled }.click()
            text("Only me")
            text("Create link")
            navigation.scrollToEnd(By.pkg(app.packageName).scrollable(true))
            text("$ordinary/review")
            check(!device.hasObject(selector("The link may include content you can’t preview.")))
            capture("ordinary-light")
        }

    private val longName = "launch-" + "review-".repeat(16) + "🚀"

    @Test
    fun unicodeReply() =
        withChat("unicode", dark = false) {
            navigation.await(description("Share reply")) { it.isEnabled }.click()
            text("Only me")
            text("Create link")
            navigation.scrollToEnd(By.pkg(app.packageName).scrollable(true))
            text("/$longName")
            capture("unicode-light")
        }

    private fun withChat(
        name: String,
        dark: Boolean,
        narrow: Boolean = false,
        exercise: () -> Unit,
    ) {
        val authentication = app.authentication as TestAuthentication
        val originalAuth = authentication.state.value
        val originalChats = app.chatService
        val originalComposer = app.composerService
        val originalConnectors = app.connectorService
        val originalPreferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val fixture = ChatListApiFixture()
        val uiMode = checkNotNull(app.getSystemService(UiModeManager::class.java))
        val nightMode = uiMode.nightMode
        val size = displayOverride("size")
        val density = displayOverride("density")
        val font = device.executeShellCommand("settings get system font_scale").trim()
        val failures = mutableListOf<Throwable>()
        var activity: ActivityScenario<MainActivity>? = null
        try {
            instrumentation.uiAutomation.adoptShellPermissionIdentity(
                "android.permission.MODIFY_DAY_NIGHT_MODE",
            )
            if (narrow) {
                device.executeShellCommand("wm size 320x800")
                device.executeShellCommand("wm density 160")
            } else if (name == "conversation") {
                // Fit the full prompt above the answer in the initial transcript viewport.
                device.executeShellCommand("wm size 1080x2220")
            }
            val requestedFontScale = if (narrow) 2f else 1f
            device.executeShellCommand("settings put system font_scale $requestedFontScale")
            uiMode.nightMode =
                if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO

            val sharing = ConversationShareApiFixture(fixture)
            val file =
                """{"type":"workspace_file","workspaceId":"$CHAT_PERSONAL","entryKind":"file","path":"Launch/notes.md"}"""
            val directory =
                """{"type":"workspace_file","workspaceId":"$CHAT_PERSONAL","entryKind":"directory","path":"Launch/Research/Customer-interviews/December"}"""
            val skill =
                """{"type":"workspace_skill","workspaceId":"$CHAT_PERSONAL","scope":"personal","path":"private/SKILL.md","name":"review"}"""
            val extra =
                if (name == "incomplete") """,{"type":"future","payload":"hidden"}""" else ""
            val feedback =
                """{"type":"feedback","quote":"Review the draft.","note":[{"type":"text","text":"Use "},$skill,{"type":"text","text":" for "},$file$extra]}"""
            val attachment =
                """{"type":"file","filenameSnapshot":"brief.pdf","fileId":"$SHARE_QUESTION_ID","contentType":"application/pdf"}"""
            val parts =
                when (name) {
                    "annotated" -> {
                        val context =
                            """{"suggestionId":"$CHAT_PERSONAL","draftId":"$SHARE_ANSWER_ID","optionId":"custom","titleSnapshot":"Review plan","rationaleSnapshot":"Before publishing","contextVersion":"active","attachmentIds":[]}"""
                        val metadata = JsonPrimitive("Okou suggestion context v1:\n$context")
                        val image =
                            """{"type":"file","fileId":"$SHARE_QUESTION_ID","filenameSnapshot":"plan.v2.jpg","contentType":"image/jpeg","annotatedFileId":"$SHARE_ANSWER_ID","annotations":{"marks":[{"id":"hide","shape":"redact","rect":{"x":0.1,"y":0.2,"width":0.3,"height":0.4}}]}}"""
                        val title =
                            """{"type":"project","projectId":"$CHAT_PERSONAL","nameSnapshot":"https://example.org/docs"}"""
                        val ref =
                            """{"type":"workspace_file","workspaceId":"$CHAT_PERSONAL","entryKind":"directory","path":"Reports/artifacts"},{"type":"text","text":"/ab12cd34ef.pdf"}"""
                        """{"type":"additional_info","text":$metadata},$image,{"type":"feedback","quote":"Original quote","note":[$title,$ref]}"""
                    }
                    "unicode" -> skill.replace("review", longName)
                    "ordinary" -> """{"type":"text","text":"$ordinary"},$skill"""
                    "upload" ->
                        """{"type":"feedback","quote":"Check the link.","note":[{"type":"text","text":"$upload"},$skill]}"""
                    "trigger" ->
                        """{"type":"text","text":${JsonPrimitive(subject)}},{"type":"automation","workflowName":"Private source"}"""
                    "report" ->
                        """$attachment,{"type":"automation","workflowName":"Weekly report"}"""
                    else ->
                        """{"type":"text","text":"Check "},$directory,{"type":"text","text":"."},$feedback,$attachment"""
                }
            fixture.setHistoryEvents(
                CHAT_PERSONAL,
                listOf(
                    historyEventWire(
                        SHARE_QUESTION_ID,
                        1,
                        type =
                            if (name == "trigger" || name == "report") "input.automation"
                            else "input.prompt",
                        payload = """{"userMessage":{"version":1,"parts":[$parts]}}""",
                    ),
                    historyEventWire(
                        SHARE_ANSWER_ID,
                        2,
                        payload =
                            """{"content":"See [Launch plan](/artifacts/ab12cd34ef.pdf) and [guidelines](https://example.org/guide)."}""",
                    ),
                    historyEventWire(
                        HISTORY_LAST_EVENT,
                        3,
                        type = "run.completed",
                        payload = "null",
                    ),
                ),
            )
            app.chatService = fixture.service
            app.composerService = fixture.service
            app.connectorService = fixture.service.connectors
            authentication.state.value = testAuthenticationState()
            activity = ActivityScenario.launch(MainActivity::class.java)
            device.awaitChatList(app)
            activity.onActivity {
                val configuration = it.resources.configuration
                val expected =
                    if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                assertEquals(expected, configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
                assertEquals(requestedFontScale, configuration.fontScale, 0f)
                if (narrow) assertEquals(320, configuration.screenWidthDp)
            }
            text("Personal chat").click()
            exercise()
            check(sharing.creates.isEmpty())
        } catch (failure: Throwable) {
            failures += failure
            runCatching { takeScreenshot().writeToTestStorage("$name-failure") }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
            runCatching {
                    TestStorage().openOutputFile("$name-hierarchy.xml").use {
                        device.dumpWindowHierarchy(it)
                    }
                }
                .exceptionOrNull()
                ?.let(failure::addSuppressed)
        } finally {
            listOf<() -> Unit>(
                    { activity?.close() },
                    fixture::close,
                    cache::restore,
                    { app.restoreApiPreferences(originalPreferences) },
                    { app.chatService = originalChats },
                    { app.composerService = originalComposer },
                    { app.connectorService = originalConnectors },
                    { authentication.state.value = originalAuth },
                    { uiMode.nightMode = nightMode },
                    { device.executeShellCommand("wm size " + (size ?: "reset")) },
                    { device.executeShellCommand("wm density " + (density ?: "reset")) },
                    {
                        val command =
                            if (font.toFloatOrNull() == null) "settings delete system font_scale"
                            else "settings put system font_scale $font"
                        device.executeShellCommand(command)
                    },
                    { instrumentation.uiAutomation.dropShellPermissionIdentity() },
                )
                .forEach { restore -> runCatching(restore).exceptionOrNull()?.let(failures::add) }
        }
        MultipleFailureException.assertEmpty(failures)
    }

    private fun text(value: String) = navigation.await(By.pkg(app.packageName).text(value))

    private fun displayOverride(key: String): String? =
        device
            .executeShellCommand("wm $key")
            .lineSequence()
            .firstOrNull { it.startsWith("Override $key:") }
            ?.substringAfter(':')
            ?.trim()
}
