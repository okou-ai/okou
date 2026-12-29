package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.artifacts.parseArtifactTimestamp
import ai.okou.android.auth.WorkspaceIdentity
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.lifecycle.viewModelScope
import java.io.*
import java.text.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class ChatSyncPerformanceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val identity = WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a")

    private fun assertIncompatible(msg: String = "", block: () -> Unit) {
        val _ = assertThrows(msg, ApiFailure.IncompatibleResponse::class.java) { block() }
    }

    @Test
    fun chatTimestampAndArtifactTimestampRejectMalformedInputs() {
        val invalid = "2026-11-13T00:00:00.12aZ"
        assertIncompatible(invalid) { chatTimestamp(invalid) }
        assertIncompatible(invalid) { chatTime(invalid) }
        assertIncompatible(invalid) { parseArtifactTimestamp(invalid) }
    }

    @Test
    fun aNewChoiceSurvivesAnOlderWriteThatWasAlreadyInFlight() =
        withPreferencesModel { preferences, store, model ->
            runCurrent()
            val write = CompletableDeferred<Unit>()
            preferences.writeBarrier = write
            runStep { model.toggle("project-a") }
            assertEquals(setOf("project-a"), model.state.value.expandedIds)
            model.toggle("project-a")
            assertEquals(emptySet<String>(), model.state.value.expandedIds)
            expectCurrent { assertEquals(1, preferences.writeAttempts) }

            runStep { write.complete(Unit) }
            assertEquals(2, preferences.writeAttempts)
            assertEquals(emptySet<String>(), model.state.value.expandedIds)
            assertEquals(emptySet<String>(), store.observe(identity).first())
        }

    @Test
    fun readRetriesKeepConfirmedExpansionUntilRecovery() =
        withPreferencesModel(setup = { it.setExpanded(identity, "project-a", true) }) {
            preferences,
            store,
            model ->
            runCurrent()
            runStep { preferences.rejectReads.value = true }
            expectAfter(3_000) { assertEquals(2, preferences.readAttempts) }
            assertEquals(setOf("project-a"), model.state.value.expandedIds)

            preferences.rejectReads.value = false
            store.setExpanded(identity, "project-b", true)
            expectAfter(3_000) { assertEquals(3, preferences.readAttempts) }
            assertEquals(setOf("project-a", "project-b"), model.state.value.expandedIds)
        }

    @Test
    fun anExhaustedReadPreservesTheVisibleChoicesUntilAPostSaveReadSucceeds() =
        withPreferencesModel(rejectReads = true) { preferences, store, model ->
            runCurrent()
            expectAfter(6_000) { assertEquals(3, preferences.readAttempts) }
            assertEquals(null, model.state.value.expandedIds)

            preferences.rejectReads.value = false
            val readback = CompletableDeferred<Unit>()
            preferences.readBarrier = readback
            runStep { model.toggle("project-a") }
            assertEquals(setOf("project-a"), model.state.value.expandedIds)
            runStep { store.setExpanded(identity, "project-a", false) }
            runStep { readback.complete(Unit) }
            assertEquals(emptySet<String>(), model.state.value.expandedIds)
        }

    private fun withPreferencesModel(
        rejectWrites: Boolean = false,
        rejectReads: Boolean = false,
        setup: suspend (ProjectExpansionStore) -> Unit = {},
        exercise:
            suspend TestScope.(
                ControlledPreferences,
                ProjectExpansionStore,
                ProjectExpansionModel,
            ) -> Unit,
    ) = runTest {
        val preferences =
            ControlledPreferences().apply {
                this.rejectWrites = rejectWrites
                this.rejectReads.value = rejectReads
            }
        val store = ProjectExpansionStore(preferences)
        setup(store)
        withTestMain(StandardTestDispatcher(testScheduler)) {
            var model: ProjectExpansionModel? = null
            try {
                val activeModel = ProjectExpansionModel(store, identity)
                model = activeModel
                exercise(preferences, store, activeModel)
            } finally {
                model?.viewModelScope?.cancel()
                runCurrent()
            }
        }
    }

    private class ControlledPreferences : DataStore<Preferences> {
        private val persisted = MutableStateFlow(emptyPreferences())
        var readBarrier: CompletableDeferred<Unit>? = null
        var writeBarrier: CompletableDeferred<Unit>? = null
        val rejectReads = MutableStateFlow(false)
        var rejectWrites = false
        var readAttempts = 0
            private set

        var writeAttempts = 0
            private set

        override val data = flow {
            readAttempts++
            emitAll(
                combine(persisted, rejectReads) { preferences, reject ->
                        if (reject) throw IOException("Storage unavailable")
                        preferences
                    }
                    .mapLatest { preferences ->
                        readBarrier?.await()
                        preferences
                    },
            )
        }

        override suspend fun updateData(
            transform: suspend (Preferences) -> Preferences,
        ): Preferences {
            writeAttempts++
            writeBarrier?.await()
            if (rejectWrites) throw IOException("Storage unavailable")
            return transform(persisted.value).also { persisted.value = it }
        }
    }
}
