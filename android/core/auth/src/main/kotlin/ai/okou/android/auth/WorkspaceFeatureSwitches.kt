package ai.okou.android.auth

import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job

data class FeatureSwitchSnapshot(
    val full: Set<String>? = null,
    val known: Map<String, Boolean> = emptyMap(),
    // A collector can miss the unknown snapshot if access returns before it resumes.
    val denialVersion: Long = 0,
) {
    operator fun get(key: String): Boolean? = known[key] ?: full?.let { key in it }
}

/**
 * Workspace-scoped owner for `/api/feature-switches`: coalesces concurrent live reads, cancels an
 * unawaited read when its last caller leaves, and shares confirmed switch updates across models.
 */
class WorkspaceFeatureSwitches(
    private val readEnabled: suspend () -> Set<String>,
    private val authorized: () -> Boolean = { true },
) : ViewModel() {
    private val lock = Any()
    private val mutable = MutableStateFlow(FeatureSwitchSnapshot())
    val snapshot: StateFlow<FeatureSwitchSnapshot> = mutable.asStateFlow()
    private var inFlight: Deferred<Result<Set<String>>>? = null
    private var waiters = 0
    private val pendingMutations = mutableMapOf<String, Boolean>()

    suspend fun read(): Set<String> {
        currentCoroutineContext().ensureActive()
        val deferred =
            synchronized(lock) {
                val active = inFlight?.takeIf { it.isInFlight() }
                if (active != null) {
                    waiters++
                    active
                } else {
                    pendingMutations.clear()
                    waiters = 1
                    viewModelScope
                        .async(start = CoroutineStart.LAZY) { readAndPublish() }
                        .also { inFlight = it }
                }
            }
        return try {
            currentCoroutineContext().ensureActive()
            deferred.start()
            deferred.await().getOrThrow()
        } finally {
            synchronized(lock) {
                if (inFlight === deferred) {
                    waiters--
                    if (waiters <= 0) {
                        waiters = 0
                        inFlight = null
                        pendingMutations.clear()
                        if (!deferred.isCompleted) deferred.cancel()
                    }
                }
            }
        }
    }

    private suspend fun readAndPublish(): Result<Set<String>> {
        val owner = currentCoroutineContext().job
        try {
            val result =
                try {
                    Result.success(readEnabled())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Result.failure(error)
                }
            synchronized(lock) {
                if (inFlight !== owner)
                    throw CancellationException("Feature switch read superseded")
                if (!authorized()) return result
                val enabled = result.getOrElse { error ->
                    if (error.isAccessDeniedFailure() && !error.isWorkspaceSessionFailure()) {
                        mutable.value =
                            FeatureSwitchSnapshot(
                                known = pendingMutations.toMap(),
                                denialVersion = mutable.value.denialVersion + 1,
                            )
                    }
                    return result
                }
                val merged = merge(enabled, pendingMutations)
                mutable.value = mutable.value.copy(full = merged, known = emptyMap())
                return Result.success(merged)
            }
        } finally {
            synchronized(lock) {
                if (inFlight === owner) {
                    inFlight = null
                    waiters = 0
                    pendingMutations.clear()
                }
            }
        }
    }

    fun applyEffective(effective: Map<String, Boolean>) {
        if (effective.isEmpty()) return
        synchronized(lock) {
            if (!authorized()) return
            if (inFlight?.isInFlight() == true) pendingMutations.putAll(effective)
            val current = mutable.value
            mutable.value =
                current.copy(
                    full = current.full?.let { merge(it, effective) },
                    known = if (current.full == null) current.known + effective else emptyMap(),
                )
        }
    }

    fun markDisabled(key: String) = applyEffective(mapOf(key to false))

    override fun onCleared() {
        synchronized(lock) {
            inFlight?.cancel()
            inFlight = null
            waiters = 0
            pendingMutations.clear()
        }
    }

    private fun Deferred<*>.isInFlight(): Boolean = !isCompleted && !isCancelled

    private fun merge(base: Set<String>, updates: Map<String, Boolean>): Set<String> =
        if (updates.isEmpty()) base
        else
            base.toMutableSet().apply {
                for ((key, value) in updates) {
                    if (value) add(key) else remove(key)
                }
            }
}
