package ai.okou.android.api

/** Dispatch times from the first request through exhaustion under continuous HTTP 429s. */
data class ReadRetryPause(
    val pauseAtMillis: Long,
    val resumeAtMillis: Long,
    val expectedAttemptsMillis: List<Long>,
) {
    companion object {
        const val retryAfterSeconds = 9L
        val cases =
            listOf(
                ReadRetryPause(1_000, 2_000, listOf(0L, 9_000L, 18_000L)),
                ReadRetryPause(1_000, 11_000, listOf(0L, 11_000L, 20_000L)),
                ReadRetryPause(10_000, 20_000, listOf(0L, 9_000L, 20_000L)),
            )
    }
}
