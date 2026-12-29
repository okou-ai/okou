@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*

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

/** Observe the tasks queued for this instant without advancing virtual time. */
internal inline fun <T> TestScope.expectCurrent(expectation: () -> T): T {
    runCurrent()
    return expectation()
}

/** Include tasks scheduled exactly at the new virtual time. */
internal inline fun <T> TestScope.expectAfter(millis: Long, expectation: () -> T): T {
    advanceAndRun(millis)
    return expectation()
}

internal fun runChatApiTest(block: suspend TestScope.(ChatListApiFixture) -> Unit) = runTest {
    ChatListApiFixture().use { block(it) }
}

internal fun ChatListApiFixture.installSettings() =
    SettingsApiFixture(this, usageThreadId = CHAT_PERSONAL)

internal fun ChatListApiFixture.installProactiveSettings() =
    ProactiveSettingsApiFixture().also { interceptCommand(it::respond) }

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
