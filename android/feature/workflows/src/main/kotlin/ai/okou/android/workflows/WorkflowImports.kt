package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.CreateSkillImportSessionRequest
import ai.okou.android.api.generated.workflows.CreateSkillImportSessionRequestProvider as Provider
import ai.okou.android.api.generated.workflows.SkillImportSession
import ai.okou.android.api.generated.workflows.importPrompt
import ai.okou.android.api.readWithBoundedRetry
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.onStart

internal data class ImportProgress(
    val provider: Provider = Provider.CLAUDECODE,
    val copying: Boolean = false,
    val copied: Boolean = false,
    val copyFailed: Boolean = false,
    val resultsFailed: Boolean = false,
    val expired: Boolean = false,
    val imported: Map<String, String> = emptyMap(),
)

// Keep the scoped credential out of render state, saved state and diagnostics.
internal class WorkflowImports(
    private val operations: WorkflowOperations,
    private val changes: Flow<Unit>,
    private val active: () -> Boolean,
    private val report: (Exception) -> Unit,
    private val changed: () -> Unit,
    private val now: () -> Instant = Instant::now,
) {
    private val mutable = MutableStateFlow<ImportProgress?>(null)
    val progress = mutable.asStateFlow()
    private var session: SkillImportSession? = null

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
        val pending = before.copy(copying = true, copyFailed = false)
        mutable.value = pending
        try {
            val previous = session
            val current =
                previous?.takeIf { Instant.parse(it.expiresAt) > now() }
                    ?: operations.createImport(CreateSkillImportSessionRequest(before.provider))
            currentCoroutineContext().ensureActive()
            if (!active() || mutable.value !== pending) return
            check(Instant.parse(current.expiresAt) > now())
            session = current
            write(current.importPrompt(before.provider))
            if (mutable.value === pending)
                mutable.value =
                    if (current !== previous) ImportProgress(before.provider, copied = true)
                    else before.copy(copyFailed = false, copied = true, expired = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (active() && mutable.value === pending) {
                mutable.value = before.copy(copyFailed = true)
                report(error)
            }
        } finally {
            if (mutable.value === pending) mutable.value = before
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

    suspend fun observe() {
        val current = session ?: return
        fun valid() = active() && session === current
        changes
            .onStart { emit(Unit) }
            .conflate()
            .collect {
                if (!valid()) return@collect
                val items =
                    try {
                        readWithBoundedRetry(::valid) {
                            operations.importedSkills(current.sessionId)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (valid()) {
                            report(error)
                            mutable.value = mutable.value?.copy(resultsFailed = true)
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
                if (results != state.imported) changed()
            }
    }
}
