package ai.okou.android.state

import ai.okou.android.connectors.ConnectorTarget
import androidx.compose.runtime.MutableState
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConnectorsSavedStateTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun connectorDirectoryAndPermissionsSurviveStateRestoration() {
        val restoration = StateRestorationTester(compose)
        val customId = "44444444-4444-4444-8444-444444444444"
        lateinit var directory: ConnectorDirectoryState
        lateinit var open: MutableState<Boolean>
        restoration.setContent {
            directory = rememberConnectorDirectory(initialTarget = ConnectorTarget.Builtin("slack"))
            open = rememberConnectorPermissionsOpen(ConnectorTarget.Builtin("github").wireKey)
        }

        compose.runOnIdle {
            assertFalse(open.value)
            directory.target = ConnectorTarget.Builtin("github")
            directory.category = "Developer"
            directory.scope = ConnectorDirectoryScope.Connected
            open.value = true
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals(ConnectorTarget.Builtin("github"), directory.target)
            assertEquals("Developer", directory.category)
            assertEquals(ConnectorDirectoryScope.Connected, directory.scope)
            assertTrue(open.value)
            directory.target = ConnectorTarget.Custom(customId)
            directory.category = null
            directory.scope = ConnectorDirectoryScope.Custom
        }

        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals(ConnectorTarget.Custom(customId), directory.target)
            assertNull(directory.category)
            assertEquals(ConnectorDirectoryScope.Custom, directory.scope)
            directory.category = "Developer"
            directory.reset()
        }

        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertNull(directory.target)
            assertNull(directory.category)
            assertEquals(ConnectorDirectoryScope.All, directory.scope)
        }
    }
}
