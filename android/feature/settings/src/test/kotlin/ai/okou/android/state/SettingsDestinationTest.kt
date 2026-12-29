package ai.okou.android.state

import ai.okou.android.state.SettingsDestination.*
import org.junit.Assert.*
import org.junit.Test

internal class SettingsDestinationTest {
    @Test
    fun instructionsDismissesWithoutAddingAnotherOverviewScreen() {
        assertEquals(Overview, Instructions.screen)
        assertTrue(Instructions.isOverlay)
        assertEquals(1, Overview.depth)
        assertEquals(Overview.depth, Instructions.depth)
        assertTrue(Instructions.ancestors(false).isEmpty())
        assertEquals(Overview, Instructions.backDestination(false))
        assertNull(Overview.backDestination(false))
        assertTrue(Instructions.belongsToOverviewOrigin(Instructions))
        assertFalse(Instructions.belongsToOverviewOrigin(Overview))
    }
}
