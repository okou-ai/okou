package ai.okou.android.capture

import ai.okou.android.LocalWorkflowAsSkills
import ai.okou.android.OkouTheme
import ai.okou.android.ScreenCapture
import ai.okou.android.chat.*
import ai.okou.android.runNativeCase
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun sameNamedSources() =
        runNativeCase("sources-failure") {
            val managedCapture =
                InstrumentationRegistry.getArguments().containsKey("okouCaptureRunId")
            val project =
                ComposerMentionTarget.WorkspaceSkill(
                    "project",
                    "review",
                    "team/SKILL.md",
                    "workspace",
                )
            val personal =
                ComposerMentionTarget.WorkspaceSkill(
                    "project",
                    "review-mine",
                    "~/mine/SKILL.md",
                    "personal",
                )
            val command = ComposerWorkflowChoice("saved", "review", "Review")
            val catalog = ComposerWorkflowCatalogSnapshot(listOf(command))
            val skills =
                ComposerSkills.Loaded(listOf(ComposerSkill(project), ComposerSkill(personal)))
            val rows = catalog.slashCandidates("rev", skills).copy(mixedLayout = true)
            val selection = LinkedBlockingQueue<SlashMatch>()
            val enabled = mutableStateOf(false)
            val scenario = autoClose(ActivityScenario.launch(ComponentActivity::class.java))
            scenario.onActivity { activity ->
                activity.setContent {
                    OkouTheme(dark = false) {
                        CompositionLocalProvider(LocalWorkflowAsSkills provides enabled.value) {
                            Surface(Modifier.fillMaxSize()) {
                                Box(Modifier.systemBarsPadding().padding(vertical = 18.dp)) {
                                    ComposerWorkflowRows(
                                        state = ComposerWorkflowState(catalog),
                                        candidates = rows,
                                        position = rememberLazyListState(),
                                        highlighted = null,
                                        focusableRows = false,
                                        select = { selection.add(it) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
            fun label(value: String) =
                checkNotNull(device.wait(Until.findObject(By.textContains(value)), 8000L)) {
                    "Missing $value"
                }
            label("Workflow")
            label("Workspace skill")
            label("Personal skill")
            instrumentation.waitForIdleSync()
            if (managedCapture) ScreenCapture.takeScreenshot("original.png")
            scenario.onActivity { enabled.value = true }
            label("Okou skill")
            label("Project skill")
            label("Personal skill")
            instrumentation.waitForIdleSync()
            if (managedCapture) ScreenCapture.takeScreenshot("skills.png")
            label("Project skill").click()
            assertEquals(project, (selection.poll(5, TimeUnit.SECONDS) as SkillMatch).target)
            label("Okou skill").click()
            assertEquals(command, (selection.poll(5, TimeUnit.SECONDS) as WorkflowMatch).workflow)
            label("Personal skill").click()
            assertEquals(personal, (selection.poll(5, TimeUnit.SECONDS) as SkillMatch).target)
            scenario.onActivity { enabled.value = false }
            label("Workspace skill")
            label("Workflow")
        }
}
