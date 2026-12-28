@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.workspaceStorageKey
import ai.okou.android.cancelAndJoinFixtureJobs
import android.content.Context
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.test.TestDispatcher

/** Reopening retires every editor and the store, keeping only the files and remote state. */
open class ComposerJournalSession(
    private val context: Context,
    val root: File,
    private val dispatcher: TestDispatcher,
    val identity: WorkspaceIdentity,
    private val service: ChatComposerService?,
) {
    var store = ComposerJournalStore(context, root, dispatcher)
        private set

    private val models = ViewModelStore()
    private val jobs = mutableListOf<Job>()

    fun model(
        identity: WorkspaceIdentity = this.identity,
        service: ChatComposerService? = this.service,
    ): ChatComposerModel {
        val model = ChatComposerModel(service, store, identity, { true }, {}, {})
        models.put(jobs.size.toString(), model)
        jobs += model.viewModelScope.coroutineContext.job
        return model
    }

    fun open(
        dest: ComposerTarget = ComposerTarget(threadId = CHAT_PERSONAL),
        identity: WorkspaceIdentity = this.identity,
        service: ChatComposerService? = this.service,
    ) = model(identity, service).also { it.open(dest) }

    fun journalFile() = root.resolve("${identity.workspaceStorageKey()}.json")

    suspend fun journal() = store.load(identity).journal

    suspend fun reopen() {
        close()
        store = ComposerJournalStore(context, root, dispatcher)
    }

    suspend fun close() =
        withContext(NonCancellable) {
            try {
                models.clear()
                // Let detached editors finish without advancing the debounce clock.
                dispatcher.scheduler.runCurrent()
                if (jobs.any { !it.isCompleted }) cancelAndJoinFixtureJobs(jobs)
                jobs.clear()
            } finally {
                withTimeout(5_000) { store.close() }
            }
        }
}
