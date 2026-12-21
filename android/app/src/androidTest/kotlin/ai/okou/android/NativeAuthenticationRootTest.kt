package ai.okou.android

import ai.okou.android.auth.AuthenticationState
import ai.okou.android.core.ui.R as UiR
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeAuthenticationRootTest {
    @Test
    fun pendingAuthenticationShowsBrandWithoutWorkspaceContentAcrossRecreation() =
        runNativeCase("native-authentication-root-failure.png") {
            preserveAuth().state.value = AuthenticationState()
            val scenario = ActivityScenario.launch(MainActivity::class.java)
            onCleanup { scenario.close() }
            fun verify() {
                text(UiR.string.app_name)
                assertFalse(device.hasObject(chatListRegion(app)))
                assertFalse(device.hasObject(app.pkgText(R.string.settings)))
            }
            verify()
            scenario.recreate()
            verify()
        }
}
