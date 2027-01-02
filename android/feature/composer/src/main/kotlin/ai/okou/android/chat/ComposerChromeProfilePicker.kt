package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.auth.WorkspaceFeatureSwitches
import java.util.Locale
import kotlin.time.Clock
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ChromeExtensionSwitch = "okouChromeExtension"

data class ComposerChromeProfileTarget(val host: String, val expiresAt: Instant?)

fun interface ChromeProfileDiscovery {
    suspend fun list(host: String, checkOwner: suspend () -> Unit): List<ComputerChromeProfile>
}

class ComposerChromeProfilePicker(
    private val switches: WorkspaceFeatureSwitches,
    private val resolveTarget: suspend (deviceId: String) -> ComposerChromeProfileTarget?,
    private val discovery: ChromeProfileDiscovery,
    private val invalidations: Flow<Unit>,
    private val authorized: () -> Boolean,
    private val sessionFailure: (Exception) -> Unit,
    private val now: () -> Instant = Clock.System::now,
) : ComposerChromeProfiles {
    override val enabled: Flow<Boolean> =
        switches.snapshot
            .map { authorized() && it[ChromeExtensionSwitch] == true }
            .distinctUntilChanged()

    override fun isEnabledNow(): Boolean =
        authorized() && switches.snapshot.value[ChromeExtensionSwitch] == true

    override suspend fun ensureEnabled() {
        if (!authorized() || switches.snapshot.value[ChromeExtensionSwitch] != null) return
        try {
            switches.read()
        } catch (error: ApiFailure) {
            currentCoroutineContext().ensureActive()
            if (authorized() && error.isWorkspaceSessionFailure()) sessionFailure(error)
        }
    }

    override fun observeProfiles(
        deviceId: String,
        isRequestCurrent: () -> Boolean,
    ): Flow<ComposerChromeProfileRead> = channelFlow {
        // Serialize editor checks and publication on Main. Cancelling this child ends the
        // observation normally and retires its subscriptions, even after publishing choices.
        launch(Dispatchers.Main.immediate) {
            val request = coroutineContext.job
            val denialVersion = switches.snapshot.value.denialVersion
            var expiresAt: Instant? = null

            fun current(): Boolean {
                val deadline = expiresAt
                val snapshot = switches.snapshot.value
                return request.isActive &&
                    authorized() &&
                    snapshot[ChromeExtensionSwitch] == true &&
                    snapshot.denialVersion == denialVersion &&
                    (deadline == null || now() < deadline)
            }

            fun invalidate() {
                if (!request.isActive) return
                request.cancel()
                trySend(ComposerChromeProfileRead.Unavailable)
            }

            fun checkOwner() {
                when {
                    !current() -> invalidate()
                    !isRequestCurrent() -> request.cancel()
                }
                request.ensureActive()
            }

            // Device changes have no replay. Both subscriptions must precede Loading and lookup.
            launch(start = CoroutineStart.UNDISPATCHED) { invalidations.collect { invalidate() } }
            launch(start = CoroutineStart.UNDISPATCHED) {
                switches.snapshot.collect { if (!current()) invalidate() }
            }
            request.ensureActive()
            send(ComposerChromeProfileRead.Loading)

            try {
                checkOwner()
                val target = resolveTarget(deviceId)
                expiresAt = target?.expiresAt
                checkOwner()
                if (target == null) return@launch invalidate()
                target.expiresAt?.let { deadline ->
                    launch {
                        while (true) {
                            val remaining = deadline - now()
                            if (remaining <= ZERO) break
                            delay(minOf(1.minutes, remaining))
                        }
                        invalidate()
                    }
                }

                val profiles =
                    discovery.list(target.host) {
                        withContext(Dispatchers.Main.immediate) { checkOwner() }
                    }
                checkOwner()
                if (
                    profiles.size > MaxComputerChromeProfiles ||
                        !profiles.all(ComputerChromeProfile::isValid)
                ) {
                    return@launch invalidate()
                }
                val distinct = profiles.distinctBy { it.profileId.lowercase(Locale.ROOT) }
                send(ComposerChromeProfileRead.Available(distinct, ::current))
            } catch (cancelled: CancellationException) {
                // A discovery operation can also cancel independently of the request.
                invalidate()
                throw cancelled
            } catch (error: Exception) {
                // The Control handshake can also reject missing fields in a remote frame.
                request.ensureActive()
                if (authorized() && error.isWorkspaceSessionFailure()) sessionFailure(error)
                invalidate()
            }
        }
    }
}
