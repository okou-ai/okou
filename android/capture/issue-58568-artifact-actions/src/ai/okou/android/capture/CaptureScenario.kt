package ai.okou.android.capture

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CaptureNavigation
import ai.okou.android.ChatListApiFixture
import ai.okou.android.R
import ai.okou.android.ScreenCapture
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.artifacts.R as ArtifactsR
import ai.okou.android.isImeVisible
import ai.okou.android.pkgDesc
import ai.okou.android.pkgSelector
import ai.okou.android.pkgText
import ai.okou.android.runNativeCase
import ai.okou.android.testAuthenticationState
import android.view.KeyEvent
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Job
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun artifactActions() =
        runNativeCase("artifact-failure.png", "artifact-hierarchy.xml") {
            val auth = preserveAuth()
            preserveAppState()
            val chats = autoClose(ChatListApiFixture())
            val fixtures =
                ArtifactApiFixture(chats).apply {
                    favoriteIds = setOf(checklist.id, summary.id, site.id)
                    removedCatalogIds = setOf(site.id)
                    editorIds = setOf(summary.id)
                    install()
                }
            replace(app::chatService, chats.service)
            auth.state.value = testAuthenticationState()
            val nav = CaptureNavigation(instrumentation)
            val scenario =
                launchMainAndTrackReadyJobs(
                    readyJobs = {
                        listOf(
                            it.chats.viewModelScope.coroutineContext[Job],
                            it.artifacts.viewModelScope.coroutineContext[Job],
                            it.chatArtifacts.viewModelScope.coroutineContext[Job],
                        )
                    },
                )
            fun capture(name: String) {
                device.waitForIdle()
                instrumentation.waitForIdleSync()
                ScreenCapture.takeScreenshot(name)
            }

            desc(R.string.chat_search_workspace).click()
            text(R.string.chat_search_artifacts).click()
            nav.await(app.pkgText(fixtures.checklist.title))
            if (scenario.isImeVisible()) {
                check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                awaitIme(scenario, false)
            }
            nav.await(app.pkgDesc(ArtifactsR.string.artifact_actions))
            capture("directory.png")
            desc(ArtifactsR.string.artifact_actions).click()
            text(ArtifactsR.string.artifact_unfavorite)
            capture("actions.png")
            text(UiR.string.okou_action_delete).click()
            text(ArtifactsR.string.artifact_delete_title)
            capture("delete.png")
            text(UiR.string.settings_cancel).click()
            desc(ArtifactsR.string.artifact_type_filter).click()
            text(ArtifactsR.string.artifact_favorites).click()
            text(ArtifactsR.string.artifact_unavailable)
            capture("favorites.png")
            val night =
                device.executeShellCommand("cmd uimode night").substringAfterLast(": ").trim()
            try {
                device.executeShellCommand("cmd uimode night yes")
                device.waitForIdle()
                nav.await(app.pkgText(ArtifactsR.string.artifact_unavailable))
                capture("dark.png")
            } finally {
                device.executeShellCommand("cmd uimode night $night")
            }
            withDisplayOverrides(size = "640x1440", density = 320, fontScale = "2.0") {
                device.waitForIdle()
                nav.await(app.pkgText(fixtures.checklist.title))
                capture("narrow.png")
            }
            withDisplayOverrides(size = "1920x1400", density = 320) {
                device.waitForIdle()
                nav.await(app.pkgText(fixtures.checklist.title)).click()
                nav.await(app.pkgSelector().textContains("Check the release notes"))
                capture("wide-preview.png")
                desc(UiR.string.chat_more_actions).click()
                nav.await(app.pkgText(ArtifactsR.string.artifact_unfavorite))
                nav.await(app.pkgText(UiR.string.okou_action_delete))
                capture("wide-menu.png")
            }
        }
}
