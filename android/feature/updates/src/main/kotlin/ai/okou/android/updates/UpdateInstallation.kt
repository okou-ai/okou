package ai.okou.android.updates

import ai.okou.android.api.generated.AndroidUpdatesRelease
import ai.okou.android.feature.updates.R
import ai.okou.android.updates.InstallAttempt.Explain
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** One attempt per updater. Only the foreground handoffs need a resumed Activity. */
class UpdateInstallation
internal constructor(
    private val updates: AppUpdates,
    private val scope: CoroutineScope,
) {
    private var installation: Job? = null

    var attempt by mutableStateOf<InstallAttempt?>(null)
        private set

    init {
        scope.launch {
            updates.state.collect { state ->
                val current = attempt ?: return@collect
                if (state.selectedRelease != current.release) cancelInstallation()
            }
        }
    }

    @StringRes
    fun progressLabel(state: UpdateUiState): Int? {
        val current = attempt ?: return null
        if (!state.canInstall || state.selectedRelease != current.release) return null
        return when (current) {
            is Installing,
            is Confirmation -> R.string.updates_installing
            is PromptShown,
            is Authorizing -> null
            else -> R.string.updates_waiting_to_install
        }
    }

    fun download(release: AndroidUpdatesRelease, advanceRetry: Boolean = false) {
        if (updates.download(release, advanceRetry)) attempt = Requested(release)
    }

    fun install(release: AndroidUpdatesRelease) {
        if (!canInstall(release)) return
        val current = attempt
        when {
            current == null || current is Authorizing -> attempt = Requested(release)
            current is PromptShown && current.release == release -> attempt = current.request
        }
    }

    fun dismissExplanation(explanation: Explain) {
        if (attempt === explanation) attempt = null
    }

    fun beginAuthorization(explanation: Explain, authorized: Boolean): Boolean {
        if (attempt !== explanation || !canInstall(explanation.release)) return false
        attempt =
            if (authorized) Requested(explanation.release) else Authorizing(explanation.release)
        return !authorized
    }

    fun authorizationReturned(authorized: Boolean) {
        val pending = attempt as? Authorizing ?: return
        attempt =
            if (authorized && canInstall(pending.release)) Requested(pending.release) else null
    }

    /** Claim a foreground action synchronously so another window cannot also launch it. */
    fun resume(
        current: InstallAttempt,
        installer: UpdateInstaller,
        canInstallPackages: () -> Boolean,
    ): Intent? {
        val release = current.release
        if (attempt !== current || current !is ForegroundAction || !canInstall(release)) return null
        if (current is Requested) updates.clearInstallFailure(release)
        if (!canInstallPackages()) {
            cancelInstallation()
            attempt = Explain(release)
            return null
        }
        when (current) {
            is Requested -> prepare(release, installer)
            is Staged -> {
                attempt = Installing(release)
                current.commit.complete(Unit)
            }
            is Confirmation -> {
                // Losing the prompt need not produce a terminal status. Only an explicit
                // Continue may reopen it, using the same submitted session.
                attempt = PromptShown(current)
                return current.intent
            }
        }
        return null
    }

    private fun prepare(release: AndroidUpdatesRelease, installer: UpdateInstaller) {
        attempt = Preparing(release)
        installation = scope.launch {
            try {
                val file = updates.installationFile(release) ?: return@launch
                val status =
                    installer.install(
                        file,
                        targetVersion = release.version,
                        awaitForeground = {
                            val staged = Staged(release)
                            attempt = staged
                            staged.commit.await()
                        },
                        confirm = { attempt = Confirmation(release, it) },
                    )
                if (
                    status != PackageInstaller.STATUS_SUCCESS &&
                        status != PackageInstaller.STATUS_FAILURE_ABORTED
                ) {
                    updates.installFailed(release)
                }
            } catch (_: IOException) {
                if (isActive) updates.installFailed(release)
            } catch (_: SecurityException) {
                if (isActive) updates.installFailed(release)
            } finally {
                if (isActive) attempt = null
            }
        }
    }

    fun launchFailed(release: AndroidUpdatesRelease) {
        cancelInstallation()
        updates.installFailed(release)
    }

    private fun cancelInstallation() {
        installation?.cancel()
        attempt = null
    }

    private fun canInstall(release: AndroidUpdatesRelease): Boolean {
        val current = updates.state.value
        return current.canInstall && current.selectedRelease == release
    }
}

sealed class InstallAttempt(val release: AndroidUpdatesRelease) {
    class Explain internal constructor(release: AndroidUpdatesRelease) : InstallAttempt(release)
}

private sealed class ForegroundAction(release: AndroidUpdatesRelease) : InstallAttempt(release)

private class Requested(release: AndroidUpdatesRelease) : ForegroundAction(release)

private class Authorizing(release: AndroidUpdatesRelease) : InstallAttempt(release)

private class Preparing(release: AndroidUpdatesRelease) : InstallAttempt(release)

private class Staged(release: AndroidUpdatesRelease) : ForegroundAction(release) {
    val commit = CompletableDeferred<Unit>()
}

private class Installing(release: AndroidUpdatesRelease) : InstallAttempt(release)

private class Confirmation(release: AndroidUpdatesRelease, val intent: Intent) :
    ForegroundAction(release)

private class PromptShown(val request: Confirmation) : InstallAttempt(request.release)
