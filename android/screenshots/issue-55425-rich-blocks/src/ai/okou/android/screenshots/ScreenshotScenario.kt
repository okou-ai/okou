package ai.okou.android.screenshots

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.ChatCacheSnapshot
import ai.okou.android.ChatListApiFixture
import ai.okou.android.ComposerApiFixture
import ai.okou.android.MainActivity
import ai.okou.android.R
import ai.okou.android.ScreenshotCapture
import ai.okou.android.ScreenshotNavigation
import ai.okou.android.TestAuthentication
import ai.okou.android.TestOkouApplication
import ai.okou.android.auth.SessionModel
import ai.okou.android.awaitChatList
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.testAuthenticationState
import android.app.UiModeManager
import android.content.res.Configuration
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.takeScreenshot
import androidx.test.core.graphics.writeToTestStorage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.services.storage.TestStorage
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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
    private val code =
        "```tsx\nconst item = <Badge text=\"Ready\" />\n```\n\n" +
            "```rust\nfn events() -> usize { 42 }\n```\n\n" +
            "```sql\nSELECT title FROM books;\n```"

    private val table =
        "| # | Release task | Status |\n| --- | --- | --- |\n" +
            "| 1 | Draft a short summary | Ready |\n| 2 | Add images | Open |\n| 3 | Publish | Open |"
    private val diagram =
        "```mermaid\nflowchart TD\n  A[Draft] --> B[Review]\n  B --> C[Publish]\n```"

    @Test fun lightCode() = codeCards(false, "code-light")

    @Test fun darkCode() = codeCards(true, "code-dark")

    @Test fun lightTable() = taskTable(false, "table-light")

    @Test fun darkTable() = taskTable(true, "table-dark")

    @Test
    fun styledTable() {
        val reply =
            "| Status | Team | Notes |\n| --- | --- | --- |\n" +
                "| **Completed** | `AndroidTeam` | Follow the route past the station to the office |"
        withChat("styled-table-light", reply, dark = false) {
            text("Completed")
            text("AndroidTeam")
            navigation.await(By.pkg(app.packageName).desc("Copy table"))
            ScreenshotCapture.capture("styled-table-light.png")
        }
    }

    @Test fun decoratedCells() = inlineTable(false, "inline-table-light")

    @Test fun narrowDecoratedCells() = inlineTable(true, "inline-table-320dp-200pct")

    private fun inlineTable(narrow: Boolean, name: String) {
        val note = "Follow the route past the station to the office"
        val chat = "[Release](/chats/$CHAT_IN_PROJECT)"
        val reply =
            if (narrow)
                "| Thread | Notes |\n| --- | --- |\n| $chat | $note |\n\n" +
                    "| Color | Notes |\n| --- | --- |\n| #336699 | $note |"
            else "| Thread | Color | Notes |\n| --- | --- | --- |\n| $chat | #336699 | $note |"
        withChat(name, reply, dark = narrow, narrow = narrow) {
            navigation.await(By.pkg(app.packageName).textContains("Release"))
            navigation.await(By.pkg(app.packageName).textContains("#336699"))
            navigation.await(By.pkg(app.packageName).desc("Copy table"))
            ScreenshotCapture.capture("$name.png")
        }
    }

    @Test fun lightImageCard() = imageCard(false, "image-card-light")

    @Test fun narrowImageCard() = imageCard(true, "image-card-320dp-200pct")

    @Test fun lightViewer() = viewer(false, "viewer-light")

    @Test fun darkViewer() = viewer(true, "viewer-dark")

    @Test
    fun indented() {
        withChat("indented", "    first line\n      nested line\n    last line", dark = false) {
            text("Code")
            navigation.await(By.pkg(app.packageName).desc("Copy code"))
            ScreenshotCapture.capture("indented.png")
        }
    }

    @Test
    fun narrowTable() {
        val wide =
            "| ID | Task | Phase | Owner |\n| --- | --- | --- | --- |\n| 1 | Update notes | Edit | Mei |\n| 2 | Ship | Done | Ali |"
        withChat("narrow", wide, dark = true, narrow = true) {
            val key = text("ID")
            navigation.await(By.pkg(app.packageName).desc("Copy table"))
            val grid =
                checkNotNull(generateSequence(key) { it.parent }.firstOrNull { it.isScrollable })
            ScreenshotCapture.capture("table-320dp-200pct.png")
            grid.scroll(Direction.RIGHT, 0.95f)
            text("Phase")
            navigation.await(By.pkg(app.packageName).desc("Copy table"))
            ScreenshotCapture.capture("table-scrolled-320dp-200pct.png")
        }
    }

    @Test
    fun narrowCode() {
        withChat(
            "large-code",
            "```swift\nlet total = 3\n```\n\n```diff\n-old\n+new\n```",
            dark = false,
            narrow = true,
        ) {
            text("Swift")
            text("Diff")
            ScreenshotCapture.capture("code-320dp-200pct.png")
        }
    }

    private fun codeCards(dark: Boolean, name: String) {
        withChat(name, code, dark) {
            text("TSX")
            text("Rust")
            text("SQL")
            ScreenshotCapture.capture("$name.png")
        }
    }

    private fun taskTable(dark: Boolean, name: String) {
        withChat(name, table, dark) {
            text("Draft a short summary")
            text("Publish")
            navigation.await(By.pkg(app.packageName).desc("Copy table"))
            ScreenshotCapture.capture("$name.png")
        }
    }

    private fun imageCard(narrow: Boolean, name: String) {
        val reply =
            "| Fig | Notes |\n| --- | --- |\n" +
                "| [Map](https://a.okou.io/aaaaaaaaaa.png) | Follow the route past the station |"
        withChat(name, reply, dark = narrow, narrow = narrow) {
            navigation.await(By.pkg(app.packageName).desc("Copy table"))
            val card = action(By.pkg(app.packageName).textContains("Map"))
            // Compose rounds the column and each side of its padding independently.
            val density = app.resources.displayMetrics.density
            val minimum = (240 * density).roundToInt() - 2 * (12 * density).roundToInt()
            check(card.visibleBounds.width() >= minimum)
            navigation.await(By.pkg(app.packageName).textContains("Image"))
            ScreenshotCapture.capture("$name.png")
        }
    }

    private fun viewer(dark: Boolean, name: String) {
        withChat(name, diagram, dark) {
            action(By.pkg(app.packageName).desc("Mermaid diagram")).click()
            action(By.pkg(app.packageName).desc("Image actions")).click()
            action(By.pkg(app.packageName).text("Share image"))
            action(By.pkg(app.packageName).text("Save image"))
            ScreenshotCapture.capture("$name.png")
        }
    }

    // Compose may expose the label on a child of the actionable touch target.
    private fun action(selector: BySelector): UiObject2 {
        val minSize = (48 * app.resources.displayMetrics.density).toInt()
        fun control(label: UiObject2) =
            generateSequence(label) { it.parent }.firstOrNull { it.isClickable }

        val label =
            navigation.await(selector) {
                val item = control(it)
                item != null && item.isEnabled && item.visibleBounds.height() >= minSize
            }
        return checkNotNull(control(label))
    }

    @Test
    fun provisionalTable() {
        val reply = "Here is the plan.\n\n| ID | Task |\n| --- | --- |\n| 1 | Ship |"
        withChat("provisional-table", reply, dark = false, provisional = true) {
            ScreenshotCapture.capture("provisional-table.png")
        }
    }

    private fun withChat(
        name: String,
        reply: String,
        dark: Boolean,
        narrow: Boolean = false,
        provisional: Boolean = false,
        exercise: () -> Unit,
    ) {
        val authentication = app.authentication as TestAuthentication
        val originalAuth = authentication.state.value
        val originalChats = app.chatService
        val originalComposer = app.composerService
        val originalConnectors = app.connectorService
        val originalPreferences = app.snapshotApiPreferences()
        val cache = ChatCacheSnapshot(app.noBackupFilesDir.resolve("chat-list"), app.chatCache)
        val composer = if (provisional) ComposerApiFixture() else null
        val fixture = composer?.chats ?: ChatListApiFixture()
        val originalJournal = app.journalStore
        val originalControl = app.controlService
        val directory = composer?.let {
            Files.createTempDirectory(app.cacheDir.toPath(), "provisional-table-").toFile()
        }
        val journal = directory?.let { ComposerJournalStore(app, it) }
        val sent = CountDownLatch(1)
        val release = CountDownLatch(1)
        var listJob: Job? = null
        var composerJob: Job? = null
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
            }
            val requestedFontScale = if (narrow) 2f else 1f
            device.executeShellCommand("settings put system font_scale $requestedFontScale")
            uiMode.nightMode =
                if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO

            if (composer != null) {
                app.journalStore = journal
                app.controlService = composer.service
                composer.beforeSendReturn = {
                    sent.countDown()
                    release.await()
                }
                composer.beforeListReturn = { if (it) sent.await() }
                val previous = fixture.commandResponse
                fixture.commandResponse = { request ->
                    val id =
                        composer.created
                            .firstOrNull()
                            ?.get("clientThreadId")
                            ?.jsonPrimitive
                            ?.content
                    val path = request.requestUrl?.encodedPath
                    if (
                        id != null &&
                            request.method == "GET" &&
                            path == "/api/chat-threads/$id/event-rows"
                    ) {
                        val since = request.requestUrl?.queryParameter("sinceSeqId")?.toLong() ?: 0L
                        val last = "55241000-0000-4000-8000-000000000003"
                        val rows =
                            if (since == 0L)
                                listOf(
                                    historyEventWire(
                                        "55241000-0000-4000-8000-000000000002",
                                        41,
                                        thread = id,
                                        payload =
                                            buildJsonObject { put("content", reply) }.toString(),
                                    ),
                                    historyEventWire(
                                        last,
                                        42,
                                        thread = id,
                                        type = "run.completed",
                                        payload = "null",
                                    ),
                                )
                            else emptyList()
                        jsonResponse(
                            """{"rows":[${rows.joinToString(",")}],"cursor":{"lastEventId":"$last","lastSeqId":42},"hasMore":false}""",
                        )
                    } else previous(request)
                }
            } else fixture.historyReply = reply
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
            if (composer == null) {
                text("Personal chat").click()
            } else {
                text(app.getString(R.string.composer_new)).click()
                activity.onActivity {
                    val ready =
                        checkNotNull(
                            ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                        )
                    composerJob = ready.composer.viewModelScope.coroutineContext[Job]
                    listJob = ready.chats.viewModelScope.coroutineContext[Job]
                }
                val editor =
                    navigation.await(
                        By.pkg(app.packageName).clazz("android.widget.EditText").enabled(true),
                    )
                editor.text = "Show the release plan"
                navigation
                    .await(
                        By.pkg(app.packageName)
                            .desc(app.getString(R.string.composer_send))
                            .clickable(true)
                            .enabled(true),
                    )
                    .click()
                check(sent.await(10, TimeUnit.SECONDS))
                activity.onActivity {
                    checkNotNull(
                            ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                        )
                        .chats
                        .refresh()
                }
                text("Ship")
                navigation.await(By.pkg(app.packageName).desc("Copy table").enabled(true))
                navigation.await(By.pkg(app.packageName).desc("Copy reply").enabled(true))
                activity.onActivity {
                    val ready =
                        checkNotNull(
                            ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready,
                        )
                    check(ready.composer.uiState.value.entry(ComposerTarget()).pending != null)
                }
                check(release.count == 1L)
            }
            exercise()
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
                    { sent.countDown() },
                    { release.countDown() },
                    { activity?.close() },
                    {
                        runBlocking {
                            withTimeout(10_000) {
                                composerJob?.join()
                                listJob?.join()
                            }
                        }
                    },
                    { runBlocking { journal?.close() } },
                    { if (composer == null) fixture.close() else composer.close() },
                    { app.journalStore = originalJournal },
                    { app.controlService = originalControl },
                    { if (directory != null) check(directory.deleteRecursively()) },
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
