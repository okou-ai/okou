package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.preferences.MemberLocale
import ai.okou.android.remotedevices.WorkspaceFileMatch
import android.app.LocaleManager
import android.app.UiModeManager
import android.content.res.Configuration
import android.os.LocaleList
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    private val path = "reports/项目资料/2026/quarterly-review/brief.md"
    private val short = "周报"

    @Test
    fun paths() {
        capture("normal", 360, 1f, false, "en-US")
        capture("large", 320, 1.5f, true, "zh-Hans")
        capture("largest", 320, 2f, false, "en-US")
    }

    private fun capture(name: String, width: Int, scale: Float, dark: Boolean, lang: String) =
        runNativeCase("failure-$name.png", "failure-$name.xml") {
            val auth = preserveAuth()
            preserveAppState(clearPreferences = true)
            replace(
                app::initialPreferences,
                testPreferences()
                    .copy(
                        locale =
                            if (lang == "zh-Hans") MemberLocale.ZH_HANS else MemberLocale.EN_US,
                    ),
            )
            val fixture = autoClose(ComposerApiFixture())
            val reads = CopyOnWriteArrayList<String>()
            val ready = CountDownLatch(1)
            onCleanup { ready.countDown() }
            fixture.chats.interceptCommandPath("/api/projects/$CHAT_PROJECT", "GET") {
                reads += "project"
                check(ready.await(15, TimeUnit.SECONDS))
                jsonResponse(
                    """{"id":"$CHAT_PROJECT","name":"Research","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","connectionId":"$CHAT_IN_PROJECT","path":"/My Project"}""",
                )
            }
            replace(app::chatService, fixture.service)
            replace(app::composerService, fixture.service)
            replace(app::journalStore, createJournal("paths-$name-"))
            replace(
                app::captureSearch,
                WorkspaceFileSearch { host, root, query, checkOwner ->
                    checkOwner()
                    reads += "query=$query"
                    check(host == CHAT_IN_PROJECT && root == "/My Project")
                    listOf(
                            WorkspaceFileMatch(path, "file"),
                            WorkspaceFileMatch("archive/brief.md", "directory"),
                        )
                        .filter { it.path.contains(query) }
                },
            )
            auth.state.value = testAuthenticationState()
            val locales = checkNotNull(app.getSystemService(LocaleManager::class.java))
            val previousLocales = locales.applicationLocales
            val mode = checkNotNull(app.getSystemService(UiModeManager::class.java))
            val previous = mode.nightMode
            val automation = instrumentation.uiAutomation
            onCleanup { automation.dropShellPermissionIdentity() }
            onCleanup { mode.nightMode = previous }
            onCleanup { locales.applicationLocales = previousLocales }
            automation.adoptShellPermissionIdentity("android.permission.MODIFY_DAY_NIGHT_MODE")
            locales.applicationLocales = LocaleList.forLanguageTags(lang)
            mode.nightMode = if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
            val folder = ComposerMentionTarget.WorkspaceFile(CHAT_PROJECT, short, "directory")
            val mention = ComposerInlineMention(0, short.length + 1, folder)
            val prose = if (dark) "参考" else "see"
            val draft = "@$short $prose"
            fixture.drafts["/api/chat-drafts/composer"] =
                plainDraftDocument(draft, mentions = listOf(mention))
            withDisplayOverrides(
                size = "${width*2}x1920",
                density = 320,
                fontScale = scale.toString(),
            ) {
                withTrackedMain { scenario ->
                    check(
                        device.waitCondition {
                            val config = app.resources.configuration
                            config.fontScale == scale &&
                                config.screenWidthDp == width &&
                                config.locales[0].language == lang.substringBefore('-') &&
                                (config.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                                    Configuration.UI_MODE_NIGHT_YES) == dark
                        },
                    ) {
                        "Display $name: ${app.resources.configuration}"
                    }
                    fun snap(tag: String) {
                        instrumentation.waitForIdleSync()
                        device.waitForIdle()
                        ScreenCapture.takeScreenshot("$name-$tag.png")
                    }
                    fun composer(block: (ChatComposerModel) -> Unit) {
                        scenario.onActivity {
                            block(
                                checkNotNull(
                                        ViewModelProvider(it)[SessionModel::class.java]
                                            .uiState
                                            .value
                                            .ready,
                                    )
                                    .composer,
                            )
                        }
                    }
                    text(R.string.chat_new_message).click()
                    // The visual label may include word joiners between CJK characters.
                    checkNotNull(device.waitObject(editText(true).textContains(prose)))
                    val target = ComposerTarget()
                    composer {
                        checkNotNull(it.workspaceFiles)
                        check(it.uiState.value.mentions(target).single() == mention)
                        it.selectDestination(target, DraftSendDestination(CHAT_PROJECT, "Research"))
                        check(
                            it.uiState.value.entry(target).workspaceProject(target) == CHAT_PROJECT,
                        )
                    }
                    editor(enabled = true).click()
                    awaitIme(scenario, true)
                    // Publish a committed suffix after focus. A tap on the expanding composer
                    // can put the caret on either side of the already bound folder.
                    composer {
                        it.edit(target, ComposerInlineContent("$draft @brief.", listOf(mention)))
                    }
                    checkNotNull(device.waitObject(editText(true).textContains("brief.")))
                    try {
                        text(R.string.chat_search_loading)
                        check(device.waitCondition { "project" in reads })
                        check(
                            !device.hasObject(
                                app.pkgText(app.getString(R.string.composer_mention_no_match)),
                            ),
                        )
                        check(
                            !device.hasObject(
                                app.pkgText(app.getString(R.string.composer_mention_empty)),
                            ),
                        )
                        awaitIme(scenario, true)
                        snap("loading")
                    } finally {
                        ready.countDown()
                    }
                    val result =
                        app.pkgDesc(app.getString(R.string.inline_reference_file) + ", " + path)
                    checkNotNull(device.waitObject(result)) {
                        "Missing file in $name, reads=$reads"
                    }
                    check("query=brief." in reads) { "Wrong query, reads=$reads" }
                    lateinit var ime: InputConnection
                    scenario.onActivity {
                        val view = checkNotNull(it.window.decorView.findFocus())
                        ime = checkNotNull(view.onCreateInputConnection(EditorInfo()))
                        val before = checkNotNull(ime.getTextBeforeCursor(256, 0))
                        check(before.endsWith("@brief."))
                        check(
                            ime.setComposingRegion(before.length - "brief.".length, before.length),
                        )
                    }
                    snap("picker")
                    check(device.hasObject(result))
                    check(reads.count { it == "query=brief." } == 1)
                    scenario.onActivity { check(ime.setComposingText("bri", 1)) }
                    text(R.string.chat_search_loading)
                    awaitIme(scenario, true)
                    snap("composing")
                    check(!device.hasObject(result))
                    check("query=bri" !in reads)
                    scenario.onActivity { check(ime.commitText("brief", 1)) }
                    checkNotNull(device.waitObject(result))
                    check("query=brief" in reads && "query=bri" !in reads) {
                        "Unexpected queries, $reads"
                    }
                    if (scale == 2f) {
                        val row = checkNotNull(device.waitObject(result)).visibleBounds
                        val x = row.centerX()
                        check(device.swipe(x, row.bottom - 12, x, row.top + 12, 24))
                        val directory =
                            app.pkgDesc(
                                app.getString(R.string.inline_reference_folder) +
                                    ", archive/brief.md",
                            )
                        checkNotNull(device.waitObject(directory))
                        awaitIme(scenario, true)
                        snap("scrolled")
                        check(device.swipe(x, row.top + 12, x, row.bottom - 12, 24))
                        device.waitForIdle()
                    }
                    checkNotNull(device.waitObject(result)).click()
                    checkNotNull(device.waitObject(editText(true).textContains("brief.md")))
                    awaitIme(scenario, true)
                    val send = app.pkgDesc(UiR.string.composer_send).clickable(true).enabled(true)
                    checkNotNull(device.waitObject(send))
                    check(fixture.inputs.isEmpty())
                    lateinit var content: ComposerInlineContent
                    composer { content = it.uiState.value.inlineContent(target) }
                    check(content.mentions.size == 2)
                    snap("edit")
                    checkNotNull(device.waitObject(send)).click()
                    check(device.waitCondition { fixture.inputs.isNotEmpty() })
                    val sent = fixture.inputs.values.single()
                    val parts = sent.getValue("userMessage").jsonObject.getValue("parts").jsonArray
                    val refs =
                        parts
                            .map { it.jsonObject }
                            .filter { it.stringField("type") == "workspace_file" }
                    check(refs.map { it.stringField("entryKind") } == listOf("directory", "file"))
                    check(refs.map { it.stringField("path") } == listOf(short, path))
                    check(refs.all { it.stringField("workspaceId") == CHAT_PROJECT })
                    if (scenario.isImeVisible()) {
                        check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                        awaitIme(scenario, false)
                    }
                    checkNotNull(device.waitObject(app.pkgSelector().textContains("brief.md")))
                    snap("sent")
                    val reply =
                        ComposerTarget(
                            sent.getValue("threadId").jsonPrimitive.content,
                            CHAT_PROJECT,
                        )
                    composer { model ->
                        check(model.addFeedback(reply, ComposerFeedbackSelection("Review?")))
                        val block =
                            checkNotNull(model.uiState.value.draft(reply)).feedbackBlocks.single()
                        model.edit(reply, content, block.id)
                    }
                    checkNotNull(device.waitObject(editText(true).textContains("brief.md"))).click()
                    awaitIme(scenario, true)
                    // Clear the transient touch handle from the next line of the note.
                    check(device.pressKeyCode(KeyEvent.KEYCODE_MOVE_END, KeyEvent.META_CTRL_ON))
                    awaitIme(scenario, true)
                    checkNotNull(device.waitObject(send))
                    snap("note")
                }
            }
        }
}
