package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import android.app.UiModeManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.takeScreenshot as captureScreen
import androidx.test.ext.junit.runners.AndroidJUnit4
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
                    ComposerInlineMention(3, 6, ComposerMentionTarget.Chat(id, title)),
                    ComposerInlineMention(
                        draft.lastIndexOf('@'),
                        draft.length,
                        ComposerMentionTarget.Project(id, long),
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
                    text(UiR.string.composer_new).click()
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
                        val palette =
                            when (tag) {
                                "zh" -> OkouColorPalette.DEEP_LAGOON
                                "zhblue" -> OkouColorPalette.BLUE_HORIZON
                                "zhberry" -> OkouColorPalette.BERRY_BLUSH
                                else -> OkouColorPalette.DEFAULT
                            }
                        scenario.onActivity { activity ->
                            val config = Configuration(activity.resources.configuration)
                            if (tag.startsWith("zh")) {
                                config.setLocale(java.util.Locale.SIMPLIFIED_CHINESE)
                            }
                            val resources = activity.createConfigurationContext(config).resources
                            activity.setContent {
                                OkouTheme(dark = dark, palette = palette) {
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
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        checkNotNull(device.waitObject(app.pkgSelector().textContains(needle))) {
                            "No $needle in $tag"
                        }
                        // The same labels can still match the previous palette for a frame.
                        if (tag.startsWith("zh")) {
                            val surface = resolvePalette(palette, dark).surface.toArgb()
                            check(
                                device.waitCondition {
                                    val shot = captureScreen()
                                    val frame =
                                        checkNotNull(shot.copy(Bitmap.Config.ARGB_8888, false))
                                    try {
                                        frame.getPixel(16, 320) == surface
                                    } finally {
                                        frame.recycle()
                                        shot.recycle()
                                    }
                                },
                            ) {
                                "Palette not drawn for $tag"
                            }
                        }
                        snap(tag)
                    }
                    rows("objects", LayoutDirection.Ltr, "Template", objects, quote)
                    rows("rtl", LayoutDirection.Rtl, "Skill", paths)
                    val comment =
                        quote
                            .replace("Reuse last week’s layout?", "这次沿用上周的版式吗？")
                            .replace("Yes, use ", "对，套用")
                            .replace("Weekly", "周报")
                    for (tag in listOf("zh", "zhdefault", "zhblue", "zhberry")) {
                        rows(tag, LayoutDirection.Ltr, "聊天", summary, project, comment)
                    }
                }
            }
        }
}
