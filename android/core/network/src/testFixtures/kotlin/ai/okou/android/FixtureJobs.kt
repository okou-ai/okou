package ai.okou.android

import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

suspend fun cancelAndJoinFixtureJobs(jobs: Collection<Job>) {
    withContext(NonCancellable) {
        jobs.forEach { it.cancel() }
        // Use a real deadline while runTest drives the owners and HTTP callbacks return from I/O.
        withContext(Dispatchers.Default) { withTimeout(5.seconds) { jobs.joinAll() } }
    }
}
