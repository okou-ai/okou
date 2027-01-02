package ai.okou.android.settings

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.retryUnexecutedWrite
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface AccountPrompt {
    val account: ModelAccountSubscription?

    // A reset or disconnect can reopen for the same account before the next frame.
    class Reset(override val account: ModelAccountSubscription) : AccountPrompt

    class Disconnect(
        override val account: ModelAccountSubscription,
        val pending: Boolean = false,
        val failed: Boolean = false,
    ) : AccountPrompt

    data class Link(
        val attempt: LinkAttempt,
        val phase: LinkPhase = LinkPhase.Starting,
        val session: ModelAccountSession? = null,
    ) : AccountPrompt {
        override val account = attempt.account
        val provider = attempt.provider

        val canRestart: Boolean
            get() =
                when (phase) {
                    LinkPhase.Expired,
                    LinkPhase.UnsupportedRegion,
                    LinkPhase.Failed -> true
                    // Claude also rejects a spent grant as invalid input.
                    LinkPhase.InvalidCode -> provider == ModelAccountProvider.Claude
                    else -> false
                }
    }
}

// A retry is distinct even before it has a session, and stays the same attempt across phases.
internal class LinkAttempt(
    val provider: ModelAccountProvider,
    val account: ModelAccountSubscription?,
)

internal enum class LinkPhase {
    Starting,
    Waiting,
    InvalidCode,
    Submitting,
    Expired,
    UnsupportedRegion,
    Failed,
}

internal const val MODEL_ACCOUNT_LIMIT_PER_PROVIDER = 10

internal fun WorkspaceSettingsState.additionEnabled(provider: ModelAccountProvider): Boolean =
    provider != ModelAccountProvider.Grok || conversationOptions.value?.grokSubscription == true

internal fun WorkspaceSettingsState.canAdd(provider: ModelAccountProvider): Boolean =
    additionEnabled(provider) &&
        accounts.value?.let { list ->
            list.count { it.provider == provider } < MODEL_ACCOUNT_LIMIT_PER_PROVIDER
        } == true

/** One workspace-owned browser attempt survives backgrounding but never enters saved state. */
internal class ModelAccountAccess(
    private val scope: CoroutineScope,
    private val service: ModelAccountService,
    private val settings: () -> WorkspaceSettingsState,
    private val authorized: () -> Boolean,
    private val clock: () -> Long,
    private val onFailure: (Exception) -> Unit,
    private val onChanged: (removedId: String?) -> Unit,
) {
    private val mutable = MutableStateFlow<AccountPrompt?>(null)
    val prompt = mutable.asStateFlow()
    private var work: Job? = null
    private var codes: Channel<String>? = null
    private var pendingSend: AtomicBoolean? = null

    fun reconcileAccounts() {
        val current = mutable.value ?: return
        val accounts = settings().accounts.value ?: return dismiss()
        val reviewed = current.account ?: return
        val latest = accounts.find { it.matchesReviewedAccount(reviewed) }
        if (
            latest != null &&
                (current !is AccountPrompt.Reset || latest.availableResetCredits() != null)
        )
            return
        // Retire a stale attempt during token lookup, but keep an in-flight request's receipt.
        val pending = pendingSend
        if (pending == null || pending.compareAndSet(true, false)) dismiss()
    }

    private suspend fun confirmChange(
        session: ModelAccountSession? = null,
        write: suspend (beforeWrite: () -> Unit) -> Boolean,
    ): Boolean =
        retryUnexecutedWrite(
            canWrite = authorized,
            // Only interrupt backoff. An in-flight completion can still return a valid receipt.
            awaitRetired = session?.let { it::awaitExpiry },
        ) {
            session?.checkActive()
            // Reconciliation on Main and dispatch on IO compete for this attempt only.
            val pending = AtomicBoolean(true)
            pendingSend = pending
            var confirmed = false
            try {
                confirmed = write {
                    if (!pending.compareAndSet(true, false))
                        throw CancellationException("Account changed before submission")
                }
                confirmed
            } finally {
                currentCoroutineContext().ensureActive()
                pendingSend = null
                if (!confirmed) reconcileAccounts()
            }
        }

    private fun available(): Boolean {
        val state = settings()
        return authorized() && state.switching.isEmpty() && state.resetting.isEmpty()
    }

    fun connect(provider: ModelAccountProvider, id: String?) {
        if (!available() || mutable.value != null) return
        val state = settings()
        val account = id?.let { target ->
            state.accounts.value?.find { it.id == target && it.provider == provider } ?: return
        }
        if (account == null && !state.canAdd(provider)) return
        val start = AccountPrompt.Link(LinkAttempt(provider, account))
        mutable.value = start
        work = scope.launch {
            var session: ModelAccountSession? = null
            try {
                val created =
                    retryUnexecutedWrite(canWrite = authorized) {
                        service.start(provider, id, clock)
                    }
                session = created
                currentCoroutineContext().ensureActive()
                if (!authorized()) return@launch
                val pending = start.copy(phase = LinkPhase.Waiting, session = created)
                mutable.value = pending
                val completed =
                    try {
                        if (created.interval != null) {
                            poll(created, created.interval)
                        } else {
                            awaitCode(pending, created)
                        }
                    } catch (_: ModelAccountSession.Expired) {
                        false
                    }
                currentCoroutineContext().ensureActive()
                if (!authorized()) return@launch
                if (completed) {
                    session = null
                    mutable.value = null
                    onChanged(null)
                } else {
                    mutable.value = start.copy(phase = LinkPhase.Expired)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                onFailure(error)
                if (authorized()) {
                    val phase =
                        when ((error as? ApiFailure.Http)?.code) {
                            "CODEX_UNSUPPORTED_REGION" -> LinkPhase.UnsupportedRegion
                            "GROK_SIGN_IN_EXPIRED" -> LinkPhase.Expired
                            else -> LinkPhase.Failed
                        }
                    mutable.value = start.copy(phase = phase)
                }
            } finally {
                session?.let { cancelRemote(it) }
            }
        }
    }

    private suspend fun poll(
        session: ModelAccountSession,
        initialInterval: Long,
    ): Boolean {
        var interval = initialInterval
        while (authorized()) {
            delay(minOf(interval * 1000, session.remainingMillis))
            val completed =
                confirmChange(session) { beforeWrite ->
                    interval = service.poll(session, beforeWrite) ?: return@confirmChange true
                    false
                }
            if (completed) return true
        }
        return false
    }

    private suspend fun awaitCode(
        pending: AccountPrompt.Link,
        session: ModelAccountSession,
    ): Boolean {
        val input = Channel<String>()
        codes = input
        try {
            while (authorized()) {
                val code =
                    withTimeoutOrNull(session.remainingMillis) { input.receive() } ?: return false
                if (!authorized() || session.remainingMillis <= 0) return false
                mutable.value = pending.copy(phase = LinkPhase.Submitting)
                try {
                    return confirmChange(session) { beforeWrite ->
                        service.submit(session, code, beforeWrite)
                        true
                    }
                } catch (failure: ApiFailure.Http) {
                    if (failure.code == "ANTIGRAVITY_DEVICE_AUTH_SESSION_ENDED") return false
                    if (failure.status != 400) throw failure
                    currentCoroutineContext().ensureActive()
                    mutable.value = pending.copy(phase = LinkPhase.InvalidCode)
                }
            }
            return false
        } finally {
            if (codes === input) codes = null
            input.close()
        }
    }

    fun submit(link: AccountPrompt.Link, value: String) {
        if (mutable.value != link || !authorized() || value.isBlank()) return
        if (link.phase != LinkPhase.Waiting && link.phase != LinkPhase.InvalidCode) return
        if (link.session?.interval == null) codes?.trySend(value.trim())
    }

    fun restart(link: AccountPrompt.Link) {
        if (mutable.value != link || !link.canRestart || !authorized()) return
        dismiss()
        connect(link.provider, link.account?.id)
    }

    fun dismissLink(link: AccountPrompt.Link) {
        val current = mutable.value as? AccountPrompt.Link ?: return
        if (current.attempt === link.attempt && current.phase != LinkPhase.Submitting) dismiss()
    }

    fun requestReset(id: String) {
        if (!authorized() || mutable.value != null) return
        val state = settings()
        if (id in state.resetting || id in state.switching.values) return
        val account = state.accounts.value?.find { it.id == id } ?: return
        if (account.availableResetCredits() != null) mutable.value = AccountPrompt.Reset(account)
    }

    fun dismissReset(reviewed: AccountPrompt.Reset): Boolean = mutable.compareAndSet(reviewed, null)

    fun requestDisconnect(id: String) {
        if (!available() || mutable.value != null) return
        val account = settings().accounts.value?.find { it.id == id } ?: return
        mutable.value = AccountPrompt.Disconnect(account)
    }

    fun dismissDisconnect(reviewed: AccountPrompt.Disconnect) {
        if (!reviewed.pending && mutable.value === reviewed) dismiss()
    }

    fun disconnect(reviewed: AccountPrompt.Disconnect) {
        if (reviewed.pending || mutable.value !== reviewed) return
        reconcileAccounts()
        if (!available()) return
        val account = reviewed.account
        val pending = AccountPrompt.Disconnect(account, pending = true)
        if (!mutable.compareAndSet(reviewed, pending)) return
        work = scope.launch {
            try {
                confirmChange { beforeWrite ->
                    service.disconnect(account.id, beforeWrite)
                    true
                }
                currentCoroutineContext().ensureActive()
                if (authorized()) {
                    mutable.value = null
                    onChanged(account.id)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                onFailure(error)
                if (authorized()) mutable.value = AccountPrompt.Disconnect(account, failed = true)
            }
        }
    }

    fun dismiss() {
        mutable.value = null
        pendingSend?.set(false)
        pendingSend = null
        work?.cancel()
        work = null
    }

    private fun cancelRemote(session: ModelAccountSession) {
        if (!authorized()) return
        scope.launch {
            try {
                service.cancel(session)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Unused sessions also expire on the server.
                onFailure(error)
            }
        }
    }
}
