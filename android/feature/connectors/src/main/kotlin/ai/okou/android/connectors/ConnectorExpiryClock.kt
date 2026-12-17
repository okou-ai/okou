package ai.okou.android.connectors

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.delay

@Composable
internal fun rememberConnectorExpiryClock(
    expiries: List<Instant>,
    now: () -> Instant = Clock.System::now,
): Instant {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val current by
        produceState(now(), expiries, lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                value = now()
                while (true) {
                    val expiry = expiries.filter { it > value }.minOrNull() ?: break
                    delay(minOf(1.minutes, expiry - value))
                    value = now()
                }
            }
        }
    return current
}
