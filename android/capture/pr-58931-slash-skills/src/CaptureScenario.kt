package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import android.app.UiModeManager
import android.content.res.Configuration
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun slashSkills() {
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
            replace(app::workflows, fixture.service.workflowService)
            replace(app::journalStore, createJournal("reference-$name-"))
            auth.state.value = testAuthenticationState()
            val mode = checkNotNull(app.getSystemService(UiModeManager::class.java))
            val previous = mode.nightMode
            val automation = instrumentation.uiAutomation
            onCleanup { automation.dropShellPermissionIdentity() }
            onCleanup { mode.nightMode = previous }
            automation.adoptShellPermissionIdentity("android.permission.MODIFY_DAY_NIGHT_MODE")
            mode.nightMode = if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
            ComposerWorkflowApiFixture(fixture)
            fixture.chats.projects = {
                jsonResponse(
                    """{"projects":[{"id":"$CHAT_PROJECT","name":"Research","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","connectionId":"$CHAT_EVENT","path":"/project"}],"latestEventId":null,"latestSeqId":0}""",
                )
            }
            fixture.chats.interceptCommandPath("/api/workflows/for-composer") {
                jsonResponse(
                    """[{"id":"${ComposerWorkflowApiFixture.ReviewId}","name":"review","displayName":null,"description":null}]""",
                )
            }
            fixture.chats.interceptCommandPath("/api/workspaces/$CHAT_PROJECT/skills") {
                jsonResponse(
                    """{"workspaceId":"$CHAT_PROJECT","revision":"1:1","skills":[
                    {"name":"review","scope":"workspace","path":"team/SKILL.md","argumentHint":null,"description":null},
                    {"name":"review","scope":"personal","path":"mine/SKILL.md","argumentHint":null,"description":null}
                ]}""",
                )
            }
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
                    editor(enabled = true)
                    lateinit var model: ChatComposerModel
                    scenario.onActivity { activity ->
                        model =
                            checkNotNull(
                                    ViewModelProvider(activity)[SessionModel::class.java]
                                        .uiState
                                        .value
                                        .ready,
                                )
                                .composer
                    }
                    val target = ComposerTarget()
                    check(
                        device.waitCondition {
                            model.uiState.value.journal != null &&
                                model.skillContext?.value?.projects?.isNotEmpty() == true
                        },
                    ) {
                        "No project"
                    }
                    scenario.onActivity {
                        model.selectDestination(target, DraftSendDestination(CHAT_PROJECT))
                    }
                    editor(enabled = true).click()
                    awaitIme(scenario, true)
                    editor(enabled = true).text = "请用 /rev"
                    val choice = app.pkgSelector().textContains("Workspace skill")
                    checkNotNull(device.waitObject(choice)) { "Missing skill choice" }
                    checkNotNull(device.waitObject(app.pkgSelector().textContains("Workflow"))) {
                        "No workflow choice"
                    }
                    snap("choices")
                    checkNotNull(device.waitObject(choice)).click()
                    check(
                        device.waitCondition {
                            findObject(editText(true))?.text?.contains("Skill") == true
                        },
                    ) {
                        "Skill not inserted"
                    }
                    check(fixture.inputs.isEmpty())
                    awaitIme(scenario, true)
                    val send = app.pkgDesc(UiR.string.composer_send).clickable(true).enabled(true)
                    checkNotNull(device.waitObject(send))
                    snap("edit")
                    checkNotNull(device.waitObject(send)).click()
                    check(device.waitCondition { fixture.inputs.isNotEmpty() }) { "No submission" }
                    val sent = fixture.inputs.values.single()
                    val document = sent.getValue("userMessage").jsonObject
                    val parts = document.getValue("parts").jsonArray
                    val reference =
                        parts
                            .single { it.jsonObject.stringField("type") == "workspace_skill" }
                            .jsonObject
                    check(
                        reference.stringField("workspaceId") == CHAT_PROJECT &&
                            reference.stringField("scope") == "workspace" &&
                            reference.stringField("path") == "team/SKILL.md" &&
                            reference.stringField("name") == "review",
                    )
                    check(
                        sent.getValue("destination").jsonObject.stringField("projectId") ==
                            CHAT_PROJECT,
                    )
                    if (scenario.isImeVisible()) {
                        check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                        awaitIme(scenario, false)
                    }
                    check(
                        device.waitCondition {
                            findObject(editText(true))?.let { it.text?.contains("请用") != true } ==
                                true
                        },
                    )
                    checkNotNull(device.waitObject(app.pkgSelector().textContains("请用")))
                    snap("sent")
                    val chat = ComposerTarget(sent.getValue("threadId").jsonPrimitive.content)
                    scenario.onActivity {
                        check(
                            model.addFeedback(
                                chat,
                                ComposerFeedbackSelection("Review these changes?"),
                            ),
                        )
                        val block =
                            checkNotNull(model.uiState.value.draft(chat)).feedbackBlocks.single()
                        val skill =
                            ComposerMentionTarget.WorkspaceSkill(
                                CHAT_PROJECT,
                                "review",
                                "mine/SKILL.md",
                                "personal",
                            )
                        model.edit(
                            chat,
                            ComposerInlineContent(
                                "确认 /review",
                                listOf(ComposerInlineMention(3, 10, skill)),
                            ),
                            block.id,
                        )
                    }
                    checkNotNull(device.waitObject(editText(true).textContains("Skill"))).click()
                    awaitIme(scenario, true)
                    checkNotNull(device.waitObject(send))
                    snap("note")
                    check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                    awaitIme(scenario, false)
                    val longLabel = "review-季度报表-analytics-team-documentation"
                    val extra =
                        Json.parseToJsonElement(
                            """{"version":1,"parts":[{"type":"feedback","quote":"核对数据","note":[{"type":"text","text":"确认 "},{"type":"workspace_skill","workspaceId":"$CHAT_PROJECT","name":"$longLabel","path":"mine/SKILL.md","scope":"personal"}]}]}""",
                        )
                    scenario.onActivity { activity ->
                        val config = Configuration(activity.resources.configuration)
                        config.setLocale(java.util.Locale.SIMPLIFIED_CHINESE)
                        val resources = activity.createConfigurationContext(config).resources
                        activity.setContent {
                            OkouTheme(dark = dark) {
                                CompositionLocalProvider(
                                    LocalConfiguration provides config,
                                    LocalResources provides resources,
                                ) {
                                    Surface(Modifier.fillMaxSize()) {
                                        Column(
                                            Modifier.systemBarsPadding().padding(20.dp),
                                            verticalArrangement = Arrangement.spacedBy(16.dp),
                                        ) {
                                            listOf(document, extra).forEachIndexed { index, message
                                                ->
                                                ConversationMessageRow(
                                                    ConversationMessage(
                                                        HistoryMessage(
                                                            "zh-$index",
                                                            null,
                                                            HistoryRole.User,
                                                            projectUserMessageBlocks(message),
                                                        ),
                                                    ),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    checkNotNull(device.waitObject(app.pkgSelector().textContains("季度报表")))
                    snap("zh")
                }
            }
        }
}
