package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.CreateSkillImportSessionRequest
import ai.okou.android.api.generated.workflows.CreateSkillImportSessionRequestProvider as Provider
import ai.okou.android.api.generated.workflows.SkillImportSession
import ai.okou.android.api.generated.workflows.importPrompt
import ai.okou.android.api.isAuthorizationLostFailure
import ai.okou.android.api.readWithBoundedRetry
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class ImportProgress(
    val provider: Provider = Provider.CLAUDECODE,
    val copyAttempt: Any? = null,
    val sessionId: String? = null,
    val copyFailed: Boolean = false,
    val resultsFailed: Boolean = false,
    val expired: Boolean = false,
    val imported: Map<String, String> = emptyMap(),
) {
    val copied: Boolean
        get() = sessionId != null

    val copying: Boolean
        get() = copyAttempt != null
}

// Keep the scoped credential out of render state, saved state and diagnostics.
internal class WorkflowImports(
    private val operations: WorkflowOperations,
    private val active: () -> Boolean,
    private val report: (Exception) -> Unit,
    private val changed: () -> Unit,
    private val now: () -> Instant = Instant::now,
) {
    private val mutable = MutableStateFlow<ImportProgress?>(null)
    val progress = mutable.asStateFlow()
    private var session: SkillImportSession? = null
    private val resultRevision = MutableStateFlow(0L)

    fun open(provider: Provider = Provider.CLAUDECODE) {
        if (!active() || mutable.value?.copying == true) return
        session = null
        mutable.value = ImportProgress(provider)
    }

    fun close() {
        mutable.value = null
        session = null
    }

    suspend fun copy(write: suspend (String) -> Unit) {
        val before = mutable.value ?: return
        if (!active() || before.copying) return
        // Results and expiry can update the same dialog while a clipboard write suspends.
        val attempt = Any()
        fun pending() = mutable.value?.takeIf { it.copyAttempt === attempt }
        mutable.value = before.copy(copyAttempt = attempt, copyFailed = false)
        try {
            val previous = session
            val current =
                previous?.takeIf { Instant.parse(it.expiresAt) > now() }
                    ?: operations.createImport(CreateSkillImportSessionRequest(before.provider))
            currentCoroutineContext().ensureActive()
            if (!active() || pending() == null) return
            check(Instant.parse(current.expiresAt) > now())
            write(current.importPrompt(before.provider))
            currentCoroutineContext().ensureActive()
            if (active() && pending() != null && current !== previous) {
                session = current
                mutable.value = ImportProgress(before.provider, sessionId = current.sessionId)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            val state = pending()
            if (active() && state != null) {
                mutable.value = state.copy(copyAttempt = null, copyFailed = true)
                if (error.isAuthorizationLostFailure()) report(error)
            }
        } finally {
            pending()?.let { mutable.value = it.copy(copyAttempt = null) }
        }
    }

    suspend fun expire() {
        val current = session ?: return
        delay(Instant.parse(current.expiresAt).toEpochMilli() - now().toEpochMilli())
        if (session === current) {
            session = null
            mutable.value = mutable.value?.copy(expired = true)
        }
    }

    fun invalidateResults() {
        resultRevision.value++
    }

    // Result reads use member authentication and remain valid after the upload token expires.
    suspend fun observe(id: String) {
        fun valid() = active() && mutable.value?.sessionId == id
        val initial = resultRevision.value
        var dispatched: Long? = null
        resultRevision.collect { revision ->
            if (!valid() || revision == dispatched) return@collect
            val items =
                try {
                    readWithBoundedRetry(::valid) {
                        dispatched = resultRevision.value
                        operations.importedSkills(id)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (valid()) {
                        if (error.isAuthorizationLostFailure()) report(error)
                        else mutable.value = mutable.value?.copy(resultsFailed = true)
                    }
                    return@collect
                }
            currentCoroutineContext().ensureActive()
            val state = mutable.value ?: return@collect
            if (!valid()) return@collect
            val results = items.associate {
                it.id to workflowDisplayTitle(it.name, it.displayName)
            }
            mutable.value = state.copy(resultsFailed = false, imported = results)
            // Member signals already refresh the catalog. Catch up on entry, resume or retry
            // when a result arrived without a signal.
            if (resultRevision.value == initial && results != state.imported) changed()
        }
    }
}
