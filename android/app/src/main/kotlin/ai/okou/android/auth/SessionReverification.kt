package ai.okou.android.auth

import com.clerk.api.Clerk
import com.clerk.api.network.serialization.ClerkResult
import com.clerk.api.session.ReverificationConfig
import com.clerk.ui.reverification.ReverificationCancellationException
import com.clerk.ui.reverification.ReverificationResult
import com.clerk.ui.reverification.reverify
import java.io.IOException

internal suspend fun presentClerkReverification(): ReverificationOutcome =
    classifyClerkReverificationResult(Clerk.reverify(ReverificationConfig.Strict))

internal fun classifyClerkReverificationResult(
    result: ClerkResult<ReverificationResult, Nothing>,
): ReverificationOutcome =
    when (result) {
        is ClerkResult.Success -> ReverificationOutcome.Verified
        is ClerkResult.Failure ->
            when (val cause = result.throwable) {
                is ReverificationCancellationException -> ReverificationOutcome.Cancelled
                is IllegalStateException -> ReverificationOutcome.Unavailable
                is IOException -> ReverificationOutcome.NetworkFailure(cause)
                else -> ReverificationOutcome.Failed(cause)
            }
    }
