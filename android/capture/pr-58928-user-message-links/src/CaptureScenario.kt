package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import android.app.UiModeManager
import android.content.res.Configuration
import android.text.Spanned
import android.text.style.ClickableSpan
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    private val id = "12345678-1234-4234-8234-123456789abc"
    private val path = "reports/2026/项目资料/quarterly/long-archive-name/summary.md"
    private val objects =
        """
        {"type":"text","text":"From "},
        {"type":"chat_thread","threadId":"$id","titleSnapshot":"周报"},
        {"type":"text","text":" update "},
        {"type":"artifact","artifactId":"$id","titleSnapshot":"周报"},
        {"type":"text","text":" in "},
        {"type":"project","projectId":"$id","nameSnapshot":"周报"},
        {"type":"text","text":" on "},
        {"type":"remote_device","deviceId":"$id","nameSnapshot":"Mac","chromeProfiles":[{"profileId":"$id","name":"Work"}]},
        {"type":"text","text":"."}
    """
    private val quote =
        """
        {"type":"feedback","quote":"Reuse last week’s layout?","note":[
        {"type":"text","text":"Yes, use "},
        {"type":"template","titleSnapshot":"Weekly","template":{"type":"document","selection":{"documentTemplateId":"memo"}}}
        ]}
    """
    private val summary =
        """
        {"type":"text","text":"从"},
        {"type":"chat_thread","threadId":"$id","titleSnapshot":"周报"},
        {"type":"text","text":"提取数据，更新"},
        {"type":"artifact","artifactId":"$id","titleSnapshot":"周报"},
        {"type":"text","text":"。"}
    """
    private val project =
        """
        {"type":"text","text":"把结果放到"},
        {"type":"project","projectId":"$id","nameSnapshot":"周报"},
        {"type":"text","text":"里。"}
    """
    private val paths =
        """
        {"type":"text","text":"راجع "},
        {"type":"workspace_file","workspaceId":"$id","entryKind":"file","path":"$path"},
        {"type":"text","text":" في "},
        {"type":"workspace_file","workspaceId":"$id","entryKind":"directory","path":"项目资料"},
        {"type":"text","text":" مع "},
        {"type":"workspace_skill","workspaceId":"$id","path":"skills/review/SKILL.md","name":"review","scope":"workspace"}
    """

    private fun noteText(node: AccessibilityNodeInfo): Spanned? {
        val value = node.text
        if (value is Spanned && value.startsWith("Use Chat Weekly or Chat Weekly")) return value
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            noteText(child)?.let {
                return it
            }
        }
        return null
    }

    @Test
    fun references() {
        capture("normal", 360, 1f, false)
        capture("large", 320, 1.5f, true)
        capture("largest", 320, 2f, false)
    }

    private fun capture(name: String, width: Int, scale: Float, dark: Boolean) =
        runNativeCase("failure-$name.png", "failure-$name.xml") {
            val auth = preserveAuth()
            preserveAppState(clearPreferences = true)
            val fixture = autoClose(ComposerApiFixture())
            replace(app::chatService, fixture.service)
            replace(app::composerService, fixture.service)
            replace(app::journalStore, createJournal("reference-$name-"))
            auth.state.value = testAuthenticationState()
            val mode = checkNotNull(app.getSystemService(UiModeManager::class.java))
            val previous = mode.nightMode
            val automation = instrumentation.uiAutomation
            onCleanup { automation.dropShellPermissionIdentity() }
            onCleanup { mode.nightMode = previous }
            automation.adoptShellPermissionIdentity("android.permission.MODIFY_DAY_NIGHT_MODE")
            mode.nightMode = if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
            val title = "周报"
            val long = "Weekly 项目进度 / December"
            val draft = "整理 @$title，更新 @$long"
            val mentions =
                listOf(
                    ComposerInlineMention(3, 6, ComposerMentionTarget.Chat(CHAT_IN_PROJECT, title)),
                    ComposerInlineMention(
                        draft.lastIndexOf('@'),
                        draft.length,
                        ComposerMentionTarget.Project(CHAT_PROJECT, long),
                    ),
                )
            fixture.drafts["/api/chat-drafts/composer"] =
                plainDraftDocument(draft, mentions = mentions)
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
                    text(ai.okou.android.R.string.chat_new_message).click()
                    check(
                        device.waitCondition {
                            findObject(editText(true))?.text?.contains("Project") == true
                        },
                    ) {
                        "Bound draft not visible"
                    }
                    editor(enabled = true).click()
                    awaitIme(scenario, true)
                    val send = app.pkgDesc(UiR.string.composer_send).clickable(true).enabled(true)
                    checkNotNull(device.waitObject(send))
                    snap("edit")
                    check(device.pressKeyCode(KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON))
                    snap("selected")
                    checkNotNull(device.waitObject(send)).click()
                    check(device.waitCondition { fixture.inputs.isNotEmpty() }) {
                        "Missing submission"
                    }
                    val sent = fixture.inputs.values.single()
                    val parts = sent.getValue("userMessage").jsonObject.getValue("parts").jsonArray
                    check(
                        parts.map { it.jsonObject.stringField("type") } ==
                            listOf("text", "chat_thread", "text", "project"),
                    )
                    if (scenario.isImeVisible()) {
                        check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                        awaitIme(scenario, false)
                    }
                    checkNotNull(device.waitObject(app.pkgSelector().textContains("December")))
                    snap("sent")
                    val target = ComposerTarget(sent.getValue("threadId").jsonPrimitive.content)
                    scenario.onActivity {
                        val model =
                            checkNotNull(
                                    ViewModelProvider(it)[SessionModel::class.java]
                                        .uiState
                                        .value
                                        .ready,
                                )
                                .composer
                        check(
                            model.addFeedback(
                                target,
                                ComposerFeedbackSelection("Reuse last week’s layout?"),
                            ),
                        )
                        val block =
                            checkNotNull(model.uiState.value.draft(target)).feedbackBlocks.single()
                        model.edit(target, ComposerInlineContent(draft, mentions), block.id)
                    }
                    checkNotNull(device.waitObject(editText(true).textContains("Project"))).click()
                    awaitIme(scenario, true)
                    checkNotNull(device.waitObject(send))
                    snap("note")
                    check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                    awaitIme(scenario, false)
                    fun rows(
                        tag: String,
                        direction: LayoutDirection,
                        needle: String,
                        vararg docs: String,
                    ) {
                        val messages = docs.mapIndexed { index, doc ->
                            val body = Json.parseToJsonElement("""{"version":1,"parts":[$doc]}""")
                            ConversationMessage(
                                HistoryMessage(
                                    "$tag-$index",
                                    null,
                                    HistoryRole.User,
                                    projectUserMessageBlocks(body),
                                ),
                            )
                        }
                        val palette = OkouColorPalette.DEFAULT
                        val opened = AtomicReference<ConversationLink>()
                        lateinit var view: View
                        scenario.onActivity { activity ->
                            view = activity.window.decorView
                            val config = Configuration(activity.resources.configuration)
                            if (tag.startsWith("zh")) {
                                config.setLocale(java.util.Locale.SIMPLIFIED_CHINESE)
                            }
                            val resources = activity.createConfigurationContext(config).resources
                            activity.setContent {
                                OkouTheme(dark = dark, palette = palette) {
                                    val actions =
                                        UserMessageActions(
                                            ConversationActionContext(CHAT_PERSONAL),
                                            ConversationLinkActions(
                                                { link, _ -> opened.set(link) },
                                                null,
                                                {},
                                            ),
                                            ChatArtifactActions({ _, _ -> }, null, {}),
                                        ) {
                                            true
                                        }
                                    CompositionLocalProvider(
                                        LocalLayoutDirection provides direction,
                                        LocalConfiguration provides config,
                                        LocalResources provides resources,
                                    ) {
                                        Surface(Modifier.fillMaxSize()) {
                                            Column(
                                                Modifier.systemBarsPadding().padding(24.dp),
                                                verticalArrangement = Arrangement.spacedBy(20.dp),
                                            ) {
                                                for (message in messages) ConversationMessageRow(
                                                    message,
                                                    userActions = actions,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        val selector =
                            if (tag == "longpress") app.pkgText(needle)
                            else app.pkgSelector().textContains(needle)
                        val anchor =
                            checkNotNull(device.waitObject(selector)) { "No $needle in $tag" }
                        if (tag == "longpress") {
                            anchor.longClick()
                            checkNotNull(
                                device.waitObject(
                                    By.text(java.util.regex.Pattern.compile("(?i)Copy")),
                                ),
                            ) {
                                "No copy action after long press, opened ${opened.get()}"
                            }
                            check(opened.get() == null)
                        }
                        snap(tag)
                        if (tag == "links") {
                            val text =
                                checkNotNull(
                                    noteText(checkNotNull(automation.rootInActiveWindow)),
                                ) {
                                    "Missing accessible note in $name"
                                }
                            val spans =
                                text.getSpans(0, text.length, ClickableSpan::class.java).sortedBy {
                                    text.getSpanStart(it)
                                }
                            check(
                                spans.map {
                                    text
                                        .subSequence(text.getSpanStart(it), text.getSpanEnd(it))
                                        .toString()
                                } == listOf("Chat Weekly", "Chat Weekly", "Project Q4 进度"),
                            ) {
                                "Unexpected link ranges in $name"
                            }
                            spans[1].onClick(view)
                            check(
                                device.waitCondition {
                                    opened.get() == ConversationLink.Chat(CHAT_PERSONAL, null)
                                },
                            ) {
                                "Second accessible chat action in $name reached ${opened.get()}"
                            }
                        }
                    }
                    rows("objects", LayoutDirection.Ltr, "Template", objects, quote)
                    rows("rtl", LayoutDirection.Rtl, "Skill", paths)
                    val comment =
                        quote
                            .replace("Reuse last week’s layout?", "这次沿用上周的版式吗？")
                            .replace("Yes, use ", "对，套用")
                            .replace("Weekly", "周报")
                    rows("zh", LayoutDirection.Ltr, "聊天", summary, project, comment)
                    val links =
                        """
                      {"type":"text","text":"See https://okou.ai and "},
                      {"type":"artifact","artifactId":"$id","titleSnapshot":"https://example.org"},
                      {"type":"text","text":"."},
                      {"type":"feedback","quote":"Check the latest version.","note":[
                      {"type":"text","text":"Use "},
                      {"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":"Weekly"},
                      {"type":"text","text":" or "},
                      {"type":"chat_thread","threadId":"$CHAT_PERSONAL","titleSnapshot":"Weekly"},
                      {"type":"text","text":" in "},
                      {"type":"project","projectId":"$CHAT_PROJECT","nameSnapshot":"Q4 进度"}
                      ]}
                    """
                    rows("links", LayoutDirection.Ltr, "example.org", links)
                    if (name == "normal") {
                        rows(
                            "longpress",
                            LayoutDirection.Ltr,
                            "Chat Quarterly planning",
                            """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":"Quarterly planning"}""",
                        )
                    } else if (dark) {
                        rows(
                            "longpress",
                            LayoutDirection.Ltr,
                            "https://okou.ai",
                            """{"type":"text","text":"https://okou.ai"}""",
                        )
                    }
                }
            }
        }
}
