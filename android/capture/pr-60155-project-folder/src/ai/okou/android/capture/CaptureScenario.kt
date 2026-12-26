package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.FolderRead
import ai.okou.android.chat.ProjectComputer
import ai.okou.android.chat.ProjectComputers
import ai.okou.android.chat.ProjectCreationHost
import ai.okou.android.chat.WorkspaceNamePresentation
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.feature.remotedevices.R as ComputerR
import android.view.ViewGroup.LayoutParams
import android.view.accessibility.AccessibilityWindowInfo
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun selectProjectFolder() =
        runNativeCase("folder-failure.png", "folder-failure.xml") {
            val auth = preserveAuth()
            preserveAppState()
            val fixture = autoClose(ChatListApiFixture())
            replace(app::chatService, fixture.service)
            auth.state.value = testAuthenticationState(user = "folder-capture")
            val scenario = launchMainAndTrackReadyJobs()
            val nav = CaptureNavigation(instrumentation)
            device.assertEventually {
                var ready = false
                scenario.onActivity {
                    ready =
                        ViewModelProvider(it)[SessionModel::class.java].uiState.value.ready != null
                }
                ready
            }
            lateinit var draft: WorkspaceNamePresentation
            scenario.onActivity {
                draft = WorkspaceNamePresentation()
                draft.openProjectCreation(restoreFocus = false)
            }
            val computers =
                ProjectComputers(
                    listOf(
                        ProjectComputer(
                            "mac",
                            "MacBook Pro",
                            false,
                            false,
                            ComputerR.drawable.okou_computer_mac,
                        ),
                        ProjectComputer(
                            "mini",
                            "Mac mini",
                            false,
                            true,
                            ComputerR.drawable.okou_computer_mini,
                        ),
                        ProjectComputer(
                            "shared",
                            "Design Studio",
                            true,
                            false,
                            ComputerR.drawable.okou_computer_display,
                        ),
                    ),
                    failed = false,
                    denied = false,
                    retry = {},
                ) { host, path ->
                    check(host == "mac")
                    val home = "/Users/demo"
                    val current = path ?: home
                    val children =
                        when (current) {
                            home -> listOf("Desktop", "Documents", "Downloads", "Projects", "Work")
                            "$home/Projects" -> listOf("Atlas", "Design System", "Notes")
                            else -> listOf("Android", "Design", "iOS")
                        }
                    FolderRead.Listing(
                        current,
                        current.substringBeforeLast('/'),
                        home,
                        children.map { "$current/$it" },
                        false,
                    )
                }
            lateinit var overlay: ComposeView
            fun mount(dark: Boolean) {
                scenario.onActivity { activity ->
                    val model = ViewModelProvider(activity)[SessionModel::class.java]
                    val ready = checkNotNull(model.uiState.value.ready)
                    overlay = ComposeView(activity)
                    overlay.setContent {
                        OkouTheme(dark = dark) {
                            ProjectCreationHost(
                                ready.chats,
                                draft,
                                null,
                                ready.chats.uiState.collectAsState(),
                                true,
                            ) {
                                computers
                            }
                        }
                    }
                    activity.addContentView(
                        overlay,
                        LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
                    )
                }
            }
            mount(false)
            fun find(title: String) = nav.await(By.pkg(app.packageName).textContains(title))
            fun keyboardVisible() =
                instrumentation.uiAutomation.windows.any {
                    it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                }
            fun hideKeyboard() {
                if (keyboardVisible()) {
                    device.pressBackKey()
                    device.assertEventually { !keyboardVisible() }
                }
            }
            val choose = app.getString(ChatListR.string.project_folder)
            find(choose)
            ScreenCapture.takeScreenshot("form.png")
            hideKeyboard()
            find(choose).click()
            find("MacBook Pro")
            find("Design Studio")
            ScreenCapture.takeScreenshot("computers.png")
            find("MacBook Pro").click()
            find("Projects")
            ScreenCapture.takeScreenshot("home.png")
            find("Projects").click()
            find("Atlas").click()
            val select = app.getString(ChatListR.string.project_folder_select, "Atlas")
            find(select)
            find("Android")
            ScreenCapture.takeScreenshot("atlas.png")
            find(select).click()
            find("~/Projects/Atlas")
            device.assertEventually { !keyboardVisible() }
            find(app.getString(ChatListR.string.project_folder_permanent))
            ScreenCapture.takeScreenshot("selected.png")
            scenario.onActivity { (overlay.parent as android.view.ViewGroup).removeView(overlay) }
            withDisplayOverrides(fontScale = "1.4") {
                device.assertEventually {
                    var applied = false
                    scenario.onActivity {
                        applied =
                            it.resources.configuration.fontScale > 1.3f &&
                                ViewModelProvider(it)[SessionModel::class.java]
                                    .uiState
                                    .value
                                    .ready != null
                    }
                    applied
                }
                mount(true)
                find("~/Projects/Atlas")
                find(app.getString(ChatListR.string.project_folder_permanent))
                device.assertEventually { !keyboardVisible() }
                ScreenCapture.takeScreenshot("large-dark.png")
            }
        }
}
