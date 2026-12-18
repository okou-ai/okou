package ai.okou.android.state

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
            ConnectorDirectoryState(slug = "github", category = "Developer", connected = true)
        assertEquals("github", state.slug)
        assertEquals("Developer", state.category)
        assertTrue(state.connected)

        state.reset()
        assertNull(state.slug)
        assertNull(state.category)
        assertFalse(state.connected)
    }

    @Test
    fun connectorDirectorySurvivesStateRestoration() {
        val restoration = StateRestorationTester(compose)
        lateinit var directory: ConnectorDirectoryState
        restoration.setContent { directory = rememberConnectorDirectory() }

        compose.runOnIdle {
            directory.slug = "github"
            directory.category = "Developer"
            directory.connected = true
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertEquals("github", directory.slug)
            assertEquals("Developer", directory.category)
            assertTrue(directory.connected)
        }
    }

    @Test
    fun connectorDirectoryRestoresEmptySelectionAsNull() {
        val restoration = StateRestorationTester(compose)
        lateinit var directory: ConnectorDirectoryState
        restoration.setContent { directory = rememberConnectorDirectory(initialSlug = "slack") }

        compose.runOnIdle { directory.reset() }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle {
            assertNull(directory.slug)
            assertNull(directory.category)
            assertFalse(directory.connected)
        }
    }

    @Test
    fun connectorPermissionsOpenSurvivesStateRestoration() {
        val restoration = StateRestorationTester(compose)
        lateinit var open: MutableState<Boolean>
        restoration.setContent { open = rememberConnectorPermissionsOpen("github") }

        compose.runOnIdle {
            assertFalse(open.value)
            open.value = true
        }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle { assertTrue(open.value) }
    }
}
