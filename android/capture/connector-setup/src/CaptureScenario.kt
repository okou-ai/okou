package ai.okou.android.capture

import ai.okou.android.CaptureNavigation
import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.ScreenCapture
import ai.okou.android.connectors.ConnectorAuthGrantKind
import ai.okou.android.connectors.ConnectorAuthMethod
import ai.okou.android.connectors.ConnectorAuthorizationSheet
import ai.okou.android.connectors.ConnectorEntry
import ai.okou.android.connectors.ConnectorManualField
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorRead
import ai.okou.android.connectors.ConnectorServiceDetail
import ai.okou.android.pkgText
import ai.okou.android.runNativeCase
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.waitForStableInActiveWindow
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun setupGuide() =
        runNativeCase("setup-failure", "setup-hierarchy") {
            val fixture = autoClose(ChatListApiFixture())
            val host = autoClose(ActivityScenario.launch(ComponentActivity::class.java))
            val dark = mutableStateOf(false)
            // A non-secret sample keeps the platform's secure-window policy unchanged.
            val method =
                ConnectorAuthMethod(
                    "manual",
                    "Account details",
                    description =
                        """
                        1. Open the [setup guide](https://example.org/help).
                        2. Go to **Settings** and select **Workspace**.
                        3. Copy your workspace ID and account ID into the fields above.
                        """
                            .trimIndent(),
                    grantKind = ConnectorAuthGrantKind.Manual,
                    manualFields =
                        listOf(
                            ConnectorManualField("workspace", "Workspace ID", true),
                            ConnectorManualField(
                                "account",
                                "Account ID",
                                true,
                                placeholder = "1234",
                            ),
                        ),
                )
            val detail =
                ConnectorServiceDetail(
                    ConnectorEntry("example", "Example", "Sample service", null, null, null),
                    listOf(method),
                    hasPermissions = false,
                )
            host.onActivity { activity ->
                activity.setContent {
                    val model = viewModel {
                        ConnectorModel(fixture.service.connectors, { true }) { throw it }
                    }
                    OkouTheme(dark = dark.value) {
                        Surface(Modifier.fillMaxSize()) {
                            ConnectorAuthorizationSheet(
                                model,
                                "Example",
                                ConnectorRead(data = detail),
                                account = null,
                                addingAccount = false,
                                canModify = true,
                                action = null,
                                cancel = {},
                                readFeedback = remember { SnackbarHostState() },
                            )
                        }
                    }
                }
            }
            val nav = CaptureNavigation(instrumentation)
            fun capture(name: String) {
                device.waitForStableInActiveWindow(stableTimeoutMs = 700).screenshot?.recycle()
                ScreenCapture.takeScreenshot(name)
            }
            fun button(text: String) =
                By.pkg(app.packageName).clickable(true).hasChild(app.pkgText(text))
            fun input(label: String) =
                By.pkg(app.packageName).clazz("android.widget.EditText").hasChild(By.desc(label))
            val toggle = button("Setup instructions")
            val confirm = button("Connect account")
            val workspace = input("Workspace ID")
            val account = input("Account ID")
            nav.await(workspace)
            val fieldHeight = nav.await(account).visibleBounds.height()
            nav.await(confirm) { !it.isEnabled }
            nav.await(toggle)
            capture("fields.png")
            nav.await(toggle).click()
            nav.await(By.pkg(app.packageName).textContains("setup guide"))
            capture("guide.png")
            nav.await(toggle).click()
            nav.await(workspace).text = "7821"
            nav.await(workspace) { it.text == "7821" }
            nav.await(confirm) { !it.isEnabled }
            host.onActivity { dark.value = true }
            nav.await(account).click()
            nav.await(account) { it.isFocused }.text = "1234"
            nav.await(confirm) { it.isEnabled }
            device.waitForStableInActiveWindow(stableTimeoutMs = 700).screenshot?.recycle()
            nav.await(account) {
                it.isFocused && it.text == "1234" && it.visibleBounds.height() >= fieldHeight - 1
            }
            capture("filled.png")
        }
}
