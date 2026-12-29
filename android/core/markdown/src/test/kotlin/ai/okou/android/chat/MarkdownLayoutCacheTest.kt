package ai.okou.android.chat

import androidx.compose.runtime.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MarkdownLayoutCacheTest {
    @get:Rule val compose = createComposeRule()

    private val mounted = mutableStateOf(true)
    private val input = mutableStateOf("first")
    private val cache = mutableMapOf<String, String>()
    private val rendered = CopyOnWriteArrayList<String>()
    private val stored = CopyOnWriteArrayList<String>()
    private val beforeUpdates = AtomicInteger()
    private val shown = AtomicReference<String?>()
    private val current = AtomicReference<Boolean?>()
    private val mainThread = AtomicReference<Thread>()
    private val backgroundThread = AtomicReference<Thread>()
    private val started = CountDownLatch(1)
    private val disposed = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val finished = CountDownLatch(1)

    private fun mount(holdParse: Boolean = false) = compose.setContent {
        if (!mounted.value) return@setContent
        mainThread.compareAndSet(null, Thread.currentThread())
        DisposableEffect(Unit) { onDispose { disposed.countDown() } }
        val (layout, isCurrent) =
            rememberCurrentMarkdownLayout(
                input = input.value,
                beforeUpdate = { beforeUpdates.incrementAndGet() },
                lookup = cache::get,
                store = { key, value ->
                    stored += key
                    cache[key] = value
                },
            ) { text ->
                rendered += text
                if (holdParse && text == "second") {
                    backgroundThread.set(Thread.currentThread())
                    started.countDown()
                    try {
                        check(release.await(10, TimeUnit.SECONDS))
                    } finally {
                        finished.countDown()
                    }
                }
                "parsed:$text"
            }
        shown.set(layout)
        current.set(isCurrent)
    }

    private fun assertOnlyInitialLayout() {
        assertEquals(listOf("first"), rendered)
        assertEquals(listOf("first"), stored)
    }

    @Test
    fun liveUpdateHitsCacheWithoutRunningRenderAndInvokesBeforeUpdate() {
        val cachedSecond = "cached:second"
        cache["second"] = cachedSecond
        mount()
        compose.runOnIdle {
            assertEquals("parsed:first", shown.get())
            assertEquals(true, current.get())
            assertOnlyInitialLayout()
            input.value = "second"
        }
        compose.waitUntil(5_000) {
            compose.runOnIdle { shown.get() === cachedSecond && current.get() == true }
        }
        compose.runOnIdle {
            assertOnlyInitialLayout()
            assertEquals(1, beforeUpdates.get())
        }
    }
}
