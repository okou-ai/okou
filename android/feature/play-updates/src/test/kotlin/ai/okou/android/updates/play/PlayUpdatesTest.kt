package ai.okou.android.updates.play

import ai.okou.android.api.RequiredUpdate
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlayUpdatesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun rejectionDuringRestoreBlocksUntilTheInstalledVersionChanges() = runTest {
        val file = folder.root.resolve("play-updates.preferences_pb")
        val store = PreferenceDataStoreFactory.create(scope = backgroundScope) { file }
        val updates = PlayUpdates("1.0.0", store, backgroundScope)
        assertNull(updates.required.value)

        updates.requireUpdate(RequiredUpdate(null))
        assertTrue(updates.state.value.required)
        assertTrue(updates.state.first { !it.preparing }.required)
        assertTrue(updates.required.filterNotNull().first())

        store.data.first { it.asMap().isNotEmpty() }
        val restarted = PlayUpdates("1.0.0", store, backgroundScope)
        assertNull(restarted.required.value)
        assertTrue(restarted.required.filterNotNull().first())
        assertTrue(restarted.state.first { !it.preparing }.required)
        val upgraded = PlayUpdates("1.1.0", store, backgroundScope)
        assertFalse(upgraded.required.filterNotNull().first())
        assertFalse(upgraded.state.first { !it.preparing }.required)
    }
}
