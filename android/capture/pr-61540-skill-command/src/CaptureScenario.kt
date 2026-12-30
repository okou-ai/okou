package ai.okou.android.capture

import ai.okou.android.LocalWorkflowAsSkills
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.ScreenCapture
import ai.okou.android.runNativeCase
import ai.okou.android.workflowLabel
import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import java.util.Locale
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun createDraftUsesTheSelectedGuide() =
        runNativeCase("draft-failure") {
            val managed = InstrumentationRegistry.getArguments().containsKey("okouCaptureRunId")
            val context = instrumentation.targetContext
            for (tag in
                listOf(
                    "en",
                    "de",
                    "es",
                    "fr",
                    "hi",
                    "id",
                    "it",
                    "ja",
                    "ko",
                    "pt",
                    "zh-Hans",
                    "zh-Hant",
                )) {
                val configuration = Configuration(context.resources.configuration)
                configuration.setLocale(Locale.forLanguageTag(tag))
                val localized = context.createConfigurationContext(configuration)
                val current = localized.getString(R.string.skill_creation_prompt)
                val previous = localized.getString(R.string.workflow_creation_prompt)
                assertTrue(tag, "okou skill guide" in current)
                assertFalse(tag, "okou workflow" in current)
                assertTrue(tag, "okou workflow guide" in previous)
                assertFalse(tag, "okou skill" in previous)
            }
            val enabled = mutableStateOf(false)
            val scenario = autoClose(ActivityScenario.launch(ComponentActivity::class.java))
            scenario.onActivity { activity ->
                activity.setContent {
                    OkouTheme(dark = false) {
                        CompositionLocalProvider(LocalWorkflowAsSkills provides enabled.value) {
                            Surface(Modifier.fillMaxSize()) {
                                Box(Modifier.systemBarsPadding().padding(24.dp)) {
                                    Text(
                                        stringResource(
                                            workflowLabel(
                                                R.string.workflow_creation_prompt,
                                                R.string.skill_creation_prompt,
                                            ),
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            fun checkGuide(expected: String, hidden: String) {
                check(device.wait(Until.hasObject(By.textContains("okou $expected guide")), 8000L))
                instrumentation.waitForIdleSync()
                check(!device.hasObject(By.textContains("okou $hidden guide")))
            }
            checkGuide("workflow", "skill")
            if (managed) ScreenCapture.takeScreenshot("original.png")
            scenario.onActivity { enabled.value = true }
            checkGuide("skill", "workflow")
            if (managed) ScreenCapture.takeScreenshot("skills.png")
            scenario.onActivity { enabled.value = false }
            checkGuide("workflow", "skill")
        }
}
