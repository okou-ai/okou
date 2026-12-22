package ai.okou.android.connectors

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.writeDidNotExecute
import ai.okou.android.isFreshMemorySnapshot
import ai.okou.android.nextPaneFeedbackOrder
import kotlin.time.TimeMark
import kotlin.time.TimeSource

enum class ConnectorReadFailure {
    Network,
    Sustained,
    Unavailable,
}

data class ConnectorRead<T>(
    val data: T? = null,
    val failure: ConnectorReadFailure? = null,
    val confirmedAt: TimeMark? = null,
    val failureRound: Long? = null,
    // The first attempt of an active read, including its retry windows.
    val startedAt: TimeMark? = null,
) {
    val isConfirmed: Boolean
        get() = data != null || failure == ConnectorReadFailure.Unavailable

    fun confirmed(): ConnectorRead<T> =
        if (failure == ConnectorReadFailure.Unavailable) this
        else copy(failure = null, failureRound = null)

    fun forEntry(): ConnectorRead<T> =
        if (confirmedAt.isFreshMemorySnapshot()) confirmed()
        else ConnectorRead(startedAt = startedAt)

    fun retaining(previous: ConnectorRead<T>?): ConnectorRead<T> =
        if (data != null || previous == null || failure == ConnectorReadFailure.Unavailable) this
        else if (previous.failure == ConnectorReadFailure.Unavailable)
            previous.copy(startedAt = startedAt)
        else
            copy(
                data = previous.data,
                confirmedAt = previous.confirmedAt,
            )
}

internal fun <T> ConnectorRead<T>.starting(startedAt: TimeMark): ConnectorRead<T> =
    (if (data == null) confirmed() else this).copy(startedAt = startedAt)

internal fun Exception.isConnectorUnavailable(): Boolean =
    this is ApiFailure.Http && status in 403..404

internal fun Exception.toConnectorReadFailure(): ConnectorReadFailure =
    when {
        isConnectorUnavailable() -> ConnectorReadFailure.Unavailable
        connectionFailed() -> ConnectorReadFailure.Network
        else -> ConnectorReadFailure.Sustained
    }

internal fun <T> Exception.toConnectorRead(clock: TimeSource): ConnectorRead<T> {
    val failure = toConnectorReadFailure()
    return if (failure == ConnectorReadFailure.Unavailable) {
        ConnectorRead(failure = failure, confirmedAt = clock.markNow())
    } else {
        ConnectorRead(failure = failure, failureRound = nextPaneFeedbackOrder())
    }
}

fun Exception.connectionFailed(): Boolean = this is ApiFailure.Network && this.connectionFailed

internal fun Exception.hasUncertainResponse(): Boolean = this is ApiFailure && !writeDidNotExecute()

internal fun Exception.isDefinitiveAuthorizationFailure(): Boolean =
    definitivelyRejectedWrite() ||
        this is ApiFailure.IncompatibleResponse ||
        this is ApiFailure.Http && status == 409
