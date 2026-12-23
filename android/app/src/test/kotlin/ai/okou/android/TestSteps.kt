@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

internal inline fun withTestMain(dispatcher: TestDispatcher, block: () -> Unit) {
    Dispatchers.setMain(dispatcher)
    try {
        block()
    } finally {
        Dispatchers.resetMain()
    }
}

/** Run the action and only the work queued for the current virtual instant. */
internal inline fun TestScope.runStep(action: () -> Unit) {
    action()
    runCurrent()
}

/** Include work scheduled exactly at the end of the interval. */
internal fun TestScope.advanceAndRun(millis: Long) {
    advanceTimeBy(millis)
    runCurrent()
}

internal fun runChatApiTest(block: suspend TestScope.(ChatListApiFixture) -> Unit) = runTest {
    ChatListApiFixture().use { block(it) }
}

internal fun runComposerApiTest(
    simulateHistory: Boolean = true,
    block: suspend TestScope.(ComposerApiFixture) -> Unit,
) = runTest {
    ComposerApiFixture(simulateHistory).use { block(it) }
}

/** Drain the scheduler through delayed work, including retries and debounced writes. */
internal inline fun TestScope.settleAfter(action: () -> Unit) {
    action()
    advanceUntilIdle()
}
