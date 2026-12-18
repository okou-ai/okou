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
    fun connectorDirectoryStateResetsSelectionAndFilters() {
        val state =
            ConnectorDirectoryState(
                target = ConnectorTarget.Builtin("github"),
                category = "Developer",
                scope = ConnectorDirectoryScope.Connected,
            )
        assertEquals(ConnectorTarget.Builtin("github"), state.target)
        assertEquals("Developer", state.category)
        assertEquals(ConnectorDirectoryScope.Connected, state.scope)

        state.reset()
        assertNull(state.target)
        assertNull(state.category)
        assertEquals(ConnectorDirectoryScope.All, state.scope)
    }

    @Test
    fun connectorDirectorySurvivesStateRestoration() {
        val restoration = StateRestorationTester(compose)
        lateinit var directory: ConnectorDirectoryState
        restoration.setContent { directory = rememberConnectorDirectory() }

        compose.runOnIdle {
            directory.target = ConnectorTarget.Builtin("github")
            directory.category = "Developer"
            directory.scope = ConnectorDirectoryScope.Connected
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertEquals(ConnectorTarget.Builtin("github"), directory.target)
            assertEquals("Developer", directory.category)
            assertEquals(ConnectorDirectoryScope.Connected, directory.scope)
        }
    }

    @Test
    fun connectorDirectoryRestoresCustomTargetAndScope() {
        val restoration = StateRestorationTester(compose)
        val customId = "44444444-4444-4444-8444-444444444444"
        lateinit var directory: ConnectorDirectoryState
        restoration.setContent { directory = rememberConnectorDirectory() }

        compose.runOnIdle {
            directory.target = ConnectorTarget.Custom(customId)
            directory.scope = ConnectorDirectoryScope.Custom
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertEquals(ConnectorTarget.Custom(customId), directory.target)
            assertNull(directory.category)
            assertEquals(ConnectorDirectoryScope.Custom, directory.scope)
        }
    }

    @Test
    fun connectorDirectoryRestoresEmptySelectionAsNull() {
        val restoration = StateRestorationTester(compose)
        lateinit var directory: ConnectorDirectoryState
        restoration.setContent {
            directory = rememberConnectorDirectory(initialTarget = ConnectorTarget.Builtin("slack"))
        }

        compose.runOnIdle { directory.reset() }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertNull(directory.target)
            assertNull(directory.category)
            assertEquals(ConnectorDirectoryScope.All, directory.scope)
        }
    }

    @Test
    fun connectorPermissionsOpenSurvivesStateRestoration() {
        val restoration = StateRestorationTester(compose)
        lateinit var open: MutableState<Boolean>
        restoration.setContent {
            open = rememberConnectorPermissionsOpen(ConnectorTarget.Builtin("github").wireKey)
        }

        compose.runOnIdle {
            assertFalse(open.value)
            open.value = true
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle { assertTrue(open.value) }
    }
}
