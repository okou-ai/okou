package ai.okou.android.chat

import ai.okou.android.auth.WorkspaceIdentity
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectExpansionModelTest {
    @get:Rule val temporary = TemporaryFolder()

    private val identity = WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a")

    @Test
    fun retriesSaveTheLatestChoicesForTwoProjects() = runTest {
        val preferences = ControlledPreferences().apply { rejectWrites = true }
        val store = ProjectExpansionStore(preferences)
        withModel(store) { model ->
            model.toggle("project-a")
            model.toggle("project-b")
            assertEquals(setOf("project-a", "project-b"), model.state.value.expandedIds)
            runCurrent()
            assertEquals(2, preferences.writeAttempts)

            model.toggle("project-a")
            assertEquals(setOf("project-b"), model.state.value.expandedIds)
            advanceTimeBy(2_999)
            runCurrent()
            assertEquals(2, preferences.writeAttempts)

            preferences.rejectWrites = false
            advanceTimeBy(1)
            runCurrent()
            assertEquals(4, preferences.writeAttempts)
            assertEquals(setOf("project-b"), model.state.value.expandedIds)
            assertEquals(setOf("project-b"), store.observe(identity).first())
        }
    }

    @Test
    fun exhaustedSaveKeepsTheVisibleChoiceAndAllowsAnotherToggle() = runTest {
        val preferences = ControlledPreferences().apply { rejectWrites = true }
        val store = ProjectExpansionStore(preferences)
        withModel(store) { model ->
            model.toggle("project-a")
            val optimistic = model.state.value
            runCurrent()
            advanceTimeBy(5_999)
            runCurrent()
            assertEquals(2, preferences.writeAttempts)
            assertEquals(optimistic, model.state.value)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(3, preferences.writeAttempts)
            assertEquals(optimistic, model.state.value)
            assertEquals(emptySet<String>(), store.observe(identity).first())
            advanceTimeBy(12_000)
            runCurrent()
            assertEquals(3, preferences.writeAttempts)

            preferences.rejectWrites = false
            model.toggle("project-a")
            runCurrent()
            assertEquals(emptySet<String>(), model.state.value.expandedIds)
        }
    }

    @Test
    fun aNewChoiceSurvivesAnOlderWriteThatWasAlreadyInFlight() = runTest {
        val preferences = ControlledPreferences()
        val store = ProjectExpansionStore(preferences)
        withModel(store) { model ->
            runCurrent()
            val write = CompletableDeferred<Unit>()
            preferences.writeBarrier = write
            model.toggle("project-a")
            runCurrent()
            assertEquals(setOf("project-a"), model.state.value.expandedIds)
            model.toggle("project-a")
            assertEquals(emptySet<String>(), model.state.value.expandedIds)
            runCurrent()
            assertEquals(1, preferences.writeAttempts)

            write.complete(Unit)
            runCurrent()
            assertEquals(2, preferences.writeAttempts)
            assertEquals(emptySet<String>(), model.state.value.expandedIds)
            assertEquals(emptySet<String>(), store.observe(identity).first())
        }
    }

    @Test
    fun readRetriesKeepConfirmedExpansionUntilRecovery() = runTest {
        val preferences = ControlledPreferences()
        val store = ProjectExpansionStore(preferences)
        store.setExpanded(identity, "project-a", true)
        withModel(store) { model ->
            runCurrent()
            preferences.rejectReads.value = true
            runCurrent()
            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(2, preferences.readAttempts)
            assertEquals(setOf("project-a"), model.state.value.expandedIds)

            preferences.rejectReads.value = false
            store.setExpanded(identity, "project-b", true)
            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(3, preferences.readAttempts)
            assertEquals(setOf("project-a", "project-b"), model.state.value.expandedIds)
        }
    }

    @Test
    fun anExhaustedReadPreservesTheVisibleChoicesUntilAPostSaveReadSucceeds() = runTest {
        val preferences = ControlledPreferences().apply { rejectReads.value = true }
        val store = ProjectExpansionStore(preferences)
        withModel(store) { model ->
            runCurrent()
            advanceTimeBy(6_000)
            runCurrent()
            assertEquals(3, preferences.readAttempts)
            assertEquals(null, model.state.value.expandedIds)

            preferences.rejectReads.value = false
            val readback = CompletableDeferred<Unit>()
            preferences.readBarrier = readback
            model.toggle("project-a")
            runCurrent()
            assertEquals(setOf("project-a"), model.state.value.expandedIds)
            store.setExpanded(identity, "project-a", false)
            runCurrent()
            readback.complete(Unit)
            runCurrent()
            assertEquals(emptySet<String>(), model.state.value.expandedIds)
        }
    }

    @Test
    fun choicesSurviveReopeningAndStayWithTheirAccountWorkspaceAndOrigin() = runTest {
        val file = temporary.root.resolve("project-expansion.preferences_pb")
        val otherWorkspace = identity.copy(workspaceId = "org-b")
        val otherAccount = identity.copy(userId = "user-b")
        val otherOrigin = identity.copy(apiOrigin = "https://preview.okou.ai/")
        withStore(file) { store ->
            assertEquals(emptySet<String>(), store.observe(identity).first())
            coroutineScope {
                launch { store.setExpanded(identity, "project-a", true) }
                launch { store.setExpanded(identity, "project-b", true) }
                launch { store.setExpanded(otherWorkspace, "project-b", true) }
            }
        }
        withStore(file) { store ->
            val newSession = identity.copy(sessionId = "session-b")
            assertEquals(setOf("project-a", "project-b"), store.observe(newSession).first())
            assertEquals(setOf("project-b"), store.observe(otherWorkspace).first())
            assertEquals(emptySet<String>(), store.observe(otherAccount).first())
            assertEquals(emptySet<String>(), store.observe(otherOrigin).first())
            store.setExpanded(newSession, "project-b", false)
        }
        withStore(file) { store ->
            assertEquals(setOf("project-a"), store.observe(identity).first())
            assertEquals(setOf("project-b"), store.observe(otherWorkspace).first())
        }
    }

    private suspend fun withStore(file: File, exercise: suspend (ProjectExpansionStore) -> Unit) =
        coroutineScope {
            val job = Job(coroutineContext[Job])
            try {
                val store =
                    ProjectExpansionStore(
                        PreferenceDataStoreFactory.create(
                            scope = CoroutineScope(coroutineContext + job),
                        ) {
                            file
                        },
                    )
                exercise(store)
            } finally {
                withContext(NonCancellable) { job.cancelAndJoin() }
            }
        }

    private suspend fun TestScope.withModel(
        store: ProjectExpansionStore,
        exercise: suspend (ProjectExpansionModel) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        var model: ProjectExpansionModel? = null
        try {
            val activeModel = ProjectExpansionModel(store, identity)
            model = activeModel
            exercise(activeModel)
        } finally {
            try {
                model?.viewModelScope?.cancel()
                runCurrent()
            } finally {
                Dispatchers.resetMain()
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
