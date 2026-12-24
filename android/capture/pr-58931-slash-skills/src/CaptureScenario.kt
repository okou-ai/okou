package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.R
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
            val realtime = TestRealtimeService()
            replace(app::realtimeService, realtime)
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
            val skillReads = AtomicInteger()
            val recover = scale == 1f
            val firstSuccess = if (recover) 3 else 1
            val workflowName = if (recover) "review-pr" else "review"
            val releaseUnavailable = CountDownLatch(1)
            val releaseSkills = CountDownLatch(1)
            val releaseRefresh = CountDownLatch(1)
            onCleanup {
                releaseUnavailable.countDown()
                releaseSkills.countDown()
                releaseRefresh.countDown()
            }
            val longLabel = "review-季度报表-analytics-team-documentation"
            // Older clients could save confirmed project rows without either folder field.
            val folder =
                if (name == "normal") "" else ""","connectionId":"$CHAT_EVENT","path":"/project""""
            fixture.chats.projects = {
                jsonResponse(
                    """{"projects":[{"id":"$CHAT_PROJECT","name":"Research","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"$folder}],"latestEventId":null,"latestSeqId":0}""",
                )
            }
            fixture.chats.interceptCommandPath("/api/workflows/for-composer") {
                jsonResponse(
                    """[
                        {"id":"${ComposerWorkflowApiFixture.ReviewId}","name":"$workflowName","displayName":null,"description":null},
                        {"id":"${ComposerWorkflowApiFixture.ReleaseId}","name":"check-ci","displayName":null,"description":null},
                        {"id":"94275ba7-29a4-41c4-8248-b623171b1302","name":"check-pr","displayName":null,"description":null}
                    ]""",
                )
            }
            fixture.chats.interceptCommandPath("/api/projects/$CHAT_PROJECT/skills") {
                val attempt = skillReads.incrementAndGet()
                if (recover && attempt == 1) {
                    check(releaseUnavailable.await(45, TimeUnit.SECONDS))
                    return@interceptCommandPath errorResponse("NOT_FOUND", "Unavailable", 404)
                }
                if (attempt < firstSuccess)
                    return@interceptCommandPath errorResponse("BAD_REQUEST", "Unavailable", 400)
                val gate = if (attempt == firstSuccess) releaseSkills else releaseRefresh
                check(gate.await(45, TimeUnit.SECONDS))
                val path = if (recover && attempt > firstSuccess) "~/moved" else "~/mine"
                jsonResponse(
                    """{"projectId":"$CHAT_PROJECT","revision":"1:1","skills":[
                    {"name":"review","scope":"workspace","path":"team/SKILL.md","argumentHint":null,"description":null},
                    {"name":"review-mine","scope":"personal","path":"$path/SKILL.md","argumentHint":"[PR URL]","description":"Summarize changes"}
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
                    text(R.string.chat_new_message).click()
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
                    fun label(value: String) =
                        app.pkgSelector().text(Regex("(?s).*$value.*").toPattern())
                    fun clickableBounds(value: String): android.graphics.Rect {
                        val text = checkNotNull(device.waitObject(label(value)))
                        return generateSequence(text) { it.parent }
                            .first { it.isClickable }
                            .visibleBounds
                    }
                    if (recover) {
                        editor(enabled = true).text = "请用 /che"
                        check(device.pressKeyCode(KeyEvent.KEYCODE_MOVE_END))
                        checkNotNull(device.waitObject(label("Workflows and skills")))
                        val commands = listOf("check-ci", "check-pr")
                        fun bounds() = commands.map(::clickableBounds)
                        check(device.waitCondition { skillReads.get() == 1 })
                        snap("checking")
                        val original = bounds()
                        check(original.all { !it.isEmpty } && original[0].bottom <= original[1].top)
                        ScreenCapture.recordVideo("normal-unavailable.mp4") {
                            releaseUnavailable.countDown()
                            checkNotNull(device.waitObject(app.pkgSelector().text("Workflows")))
                            check(bounds() == original)
                        }
                        snap("unavailable")
                        check(bounds() == original)
                        editor(enabled = true).text = "请用 "
                        check(device.waitCondition { findObject(label("check-pr")) == null })
                    }
                    editor(enabled = true).text = "请用 /rev"
                    check(device.pressKeyCode(KeyEvent.KEYCODE_MOVE_END))
                    val choice = label("Workspace skill")
                    val command = label("Workflow(?!s)")
                    checkNotNull(device.waitObject(command))
                    check(device.waitCondition { skillReads.get() >= 1 })
                    if (recover) {
                        checkNotNull(device.waitObject(label("Couldn’t load skills")))
                        editor(enabled = true).text = "请用 /review"
                        check(device.pressKeyCode(KeyEvent.KEYCODE_MOVE_END))
                        checkNotNull(device.waitObject(label("Couldn’t load skills")))
                    }
                    snap("pending")
                    val before = checkNotNull(device.waitObject(command)).visibleBounds
                    if (recover) {
                        check(skillReads.get() == firstSuccess - 1)
                        ScreenCapture.recordVideo("normal-recovery.mp4") {
                            realtime.invalidate(ChatChanges(workspaceSkills = true))
                            check(device.waitCondition { skillReads.get() >= firstSuccess })
                            releaseSkills.countDown()
                            checkNotNull(device.waitObject(choice))
                            check(checkNotNull(device.waitObject(command)).visibleBounds == before)
                        }
                    } else releaseSkills.countDown()
                    checkNotNull(device.waitObject(choice)) {
                        snap("diagnostic")
                        val texts =
                            device.findObjects(app.pkgSelector()).mapNotNull { it.text }.take(24)
                        "Skill reads ${skillReads.get()}, workflow ${model.workflowCatalog?.state?.value?.snapshot?.workflows?.size}, active ${model.currentSkillWorkspace(target)}, labels $texts"
                    }
                    val workflow =
                        checkNotNull(device.waitObject(command)) {
                            "No workflow choice"
                        }
                    snap("choices")
                    check(workflow.visibleBounds == before) {
                        "Moved from $before to ${workflow.visibleBounds}"
                    }
                    if (scale == 1f) {
                        editor(enabled = true).text = "请用 "
                        check(device.waitCondition { findObject(choice) == null })
                        editor(enabled = true).text = "请用 /rev"
                        check(device.pressKeyCode(KeyEvent.KEYCODE_MOVE_END))
                        check(device.waitCondition { skillReads.get() > firstSuccess })
                        checkNotNull(device.waitObject(choice))
                        checkNotNull(device.waitObject(label("Personal skill")))
                        snap("cached")
                        val survivors = listOf("Workflow(?!s)", "Workspace skill")
                        val cached = survivors.map(::clickableBounds)
                        check(
                            cached.all { !it.isEmpty } &&
                                cached.first().bottom <= cached.last().top,
                        )
                        ScreenCapture.recordVideo("normal-replacement.mp4") {
                            releaseRefresh.countDown()
                            check(
                                device.waitCondition {
                                    findObject(label("Personal skill")) == null
                                },
                            )
                            check(survivors.map(::clickableBounds) == cached)
                        }
                        snap("withdrawn")
                        check(survivors.map(::clickableBounds) == cached)
                        editor(enabled = true).text = "请用 /summarize"
                        check(device.pressKeyCode(KeyEvent.KEYCODE_MOVE_END))
                        checkNotNull(device.waitObject(label("Summarize changes")))
                        check(device.waitCondition { findObject(choice) == null })
                        checkNotNull(device.waitObject(label("Personal skill")))
                        snap("filtered")
                        editor(enabled = true).text = "请用 /rev"
                        check(device.pressKeyCode(KeyEvent.KEYCODE_MOVE_END))
                    }
                    if (scale > 1f) {
                        releaseRefresh.countDown()
                        val row = checkNotNull(device.waitObject(choice)).visibleBounds
                        val x = row.centerX()
                        check(
                            device.swipe(x, row.bottom - 6, x, workflow.visibleBounds.top + 6, 16),
                        )
                        checkNotNull(device.waitObject(label("Personal skill")))
                        snap("scrolled")
                    }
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
                    checkNotNull(device.waitObject(label("请用")))
                    snap("sent")
                    val chat = ComposerTarget(sent.getValue("threadId").jsonPrimitive.content)
                    val note = "确认 /$longLabel"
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
                                longLabel,
                                "~/reports/SKILL.md",
                                "personal",
                            )
                        model.edit(
                            chat,
                            ComposerInlineContent(
                                note,
                                listOf(ComposerInlineMention(3, note.length, skill)),
                            ),
                            block.id,
                        )
                    }
                    checkNotNull(
                            device.waitObject(
                                editText(true).text(Regex("(?s).*Skill.*").toPattern()),
                            ),
                        )
                        .click()
                    awaitIme(scenario, true)
                    check(device.pressKeyCode(KeyEvent.KEYCODE_MOVE_END))
                    checkNotNull(device.waitObject(send))
                    snap("note")
                    if (scale == 2f) {
                        val quote =
                            checkNotNull(device.waitObject(label("Review these changes")))
                                .visibleBounds
                        val x = quote.centerX()
                        check(
                            device.swipe(
                                x,
                                quote.centerY(),
                                x,
                                editor(enabled = true).visibleBounds.centerY(),
                                16,
                            ),
                        )
                        checkNotNull(device.waitObject(app.pkgDesc(R.string.composer_quote_remove)))
                        awaitIme(scenario, true)
                        snap("note-top")
                    }
                    checkNotNull(device.waitObject(send)).click()
                    check(device.waitCondition { fixture.inputs.size == 2 }) {
                        "No quote submission"
                    }
                    val extra =
                        fixture.inputs.values
                            .single { it != sent }
                            .getValue("userMessage")
                            .jsonObject
                    val noteParts =
                        extra
                            .getValue("parts")
                            .jsonArray
                            .single { it.jsonObject.stringField("type") == "feedback" }
                            .jsonObject
                            .getValue("note")
                            .jsonArray
                    val selected =
                        noteParts
                            .single { it.jsonObject.stringField("type") == "workspace_skill" }
                            .jsonObject
                    check(
                        selected.stringField("scope") == "personal" &&
                            selected.stringField("name") == longLabel &&
                            selected.stringField("workspaceId") == CHAT_PROJECT &&
                            selected.stringField("path") == "~/reports/SKILL.md",
                    )
                    if (scenario.isImeVisible()) {
                        check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                        awaitIme(scenario, false)
                    }
                    check(
                        device.waitCondition {
                            findObject(editText(true))?.let { it.text?.contains("季度报表") != true } ==
                                true
                        },
                    )
                    checkNotNull(device.waitObject(label("季度报表")))
                    snap("long")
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
                    checkNotNull(device.waitObject(label("技能.*季度报表")))
                    snap("zh")
                }
            }
        }
}
