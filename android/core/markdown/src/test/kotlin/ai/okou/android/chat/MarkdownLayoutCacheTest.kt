package ai.okou.android.chat

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MarkdownLayoutCacheTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun remountHitsLookupWithoutReRenderingOrStoring() {
        val mounted = mutableStateOf(true)
        val cache = mutableMapOf<String, String>()
        val renderCount = AtomicInteger(0)
        val storeCount = AtomicInteger(0)
        val rendered = AtomicReference<String?>(null)
        val current = AtomicReference<Boolean?>(null)

        compose.setContent {
            if (mounted.value) {
                val (layout, isCurrent) =
                    rememberCurrentMarkdownLayout(
                        input = "settled",
                        lookup = cache::get,
                        store = { key, value ->
                            storeCount.incrementAndGet()
                            cache[key] = value
                        },
                    ) { text ->
                        renderCount.incrementAndGet()
                        "layout:$text"
                    }
                rendered.set(layout)
                current.set(isCurrent)
            }
        }

        val first = compose.runOnIdle {
            assertEquals(1, renderCount.get())
            assertEquals(1, storeCount.get())
            assertEquals("layout:settled", rendered.get())
            assertEquals(true, current.get())
            mounted.value = false
            rendered.get()
        }
        compose.runOnIdle {
            rendered.set(null)
            current.set(null)
            mounted.value = true
        }
        compose.runOnIdle {
            assertSame(first, rendered.get())
            assertEquals(true, current.get())
            assertEquals(1, renderCount.get())
            assertEquals(1, storeCount.get())
        }
    }

    @Test
    fun liveUpdateHitsCacheWithoutRunningRenderAndInvokesBeforeUpdate() {
        val input = mutableStateOf("first")
        val cachedSecond = "cached:second"
        val cache = mutableMapOf("second" to cachedSecond)
        val renderedInputs = mutableListOf<String>()
        val storedInputs = mutableListOf<String>()
        val beforeUpdates = AtomicInteger(0)
        val shown = AtomicReference<String?>(null)
        val current = AtomicReference<Boolean?>(null)

        compose.setContent {
            val (layout, isCurrent) =
                rememberCurrentMarkdownLayout(
                    input = input.value,
                    beforeUpdate = { beforeUpdates.incrementAndGet() },
                    lookup = cache::get,
                    store = { key, value ->
                        storedInputs += key
                        cache[key] = value
                    },
                ) { text ->
                    renderedInputs += text
                    "parsed:$text"
                }
            shown.set(layout)
            current.set(isCurrent)
        }

        compose.runOnIdle {
            assertEquals("parsed:first", shown.get())
            assertEquals(true, current.get())
            assertEquals(listOf("first"), renderedInputs)
            assertEquals(listOf("first"), storedInputs)
            input.value = "second"
        }
        compose.waitUntil(5_000) {
            compose.runOnIdle { shown.get() === cachedSecond && current.get() == true }
        }
        compose.runOnIdle {
            assertEquals(listOf("first"), renderedInputs)
            assertEquals(listOf("first"), storedInputs)
            assertEquals(1, beforeUpdates.get())
        }
    }

    @Test
    fun liveUpdateMissParsesOffMainAndStoresResult() {
        val input = mutableStateOf("first")
        val cache = mutableMapOf<String, String>()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val mainThread = AtomicReference<Thread?>(null)
        val backgroundThread = AtomicReference<Thread?>(null)
        val beforeUpdates = AtomicInteger(0)
        val shown = AtomicReference<String?>(null)
        val current = AtomicReference<Boolean?>(null)

        compose.setContent {
            mainThread.compareAndSet(null, Thread.currentThread())
            val (layout, isCurrent) =
                rememberCurrentMarkdownLayout(
                    input = input.value,
                    beforeUpdate = { beforeUpdates.incrementAndGet() },
                    lookup = cache::get,
                    store = { key, value -> cache[key] = value },
                ) { text ->
                    if (text == "second") {
                        backgroundThread.set(Thread.currentThread())
                        started.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                    "parsed:$text"
                }
            shown.set(layout)
            current.set(isCurrent)
        }

        compose.runOnIdle { input.value = "second" }
        compose.waitUntil(5_000) { compose.runOnIdle { started.count == 0L } }
        compose.runOnIdle {
            assertEquals("parsed:first", shown.get())
            assertEquals(false, current.get())
            assertFalse("second" in cache)
        }
        release.countDown()
        compose.waitUntil(5_000) {
            compose.runOnIdle { shown.get() == "parsed:second" && current.get() == true }
        }
        compose.runOnIdle {
            assertNotEquals(mainThread.get(), backgroundThread.get())
            assertEquals("parsed:second", cache["second"])
            assertEquals(1, beforeUpdates.get())
        }
    }

    @Test
    fun disposingDuringOffMainParseSkipsStoreAndBeforeUpdate() {
        val mounted = mutableStateOf(true)
        val input = mutableStateOf("first")
        val stored = mutableMapOf<String, String>()
        val started = CountDownLatch(1)
        val disposed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val beforeUpdates = AtomicInteger(0)

        compose.setContent {
            if (mounted.value) {
                DisposableEffect(Unit) { onDispose { disposed.countDown() } }
                rememberCurrentMarkdownLayout(
                    input = input.value,
                    beforeUpdate = { beforeUpdates.incrementAndGet() },
                    lookup = stored::get,
                    store = { key, value -> stored[key] = value },
                ) { text ->
                    if (text == "second") {
                        started.countDown()
                        try {
                            check(release.await(10, TimeUnit.SECONDS))
                        } finally {
                            finished.countDown()
                        }
                    }
                    "parsed:$text"
                }
            }
        }

        compose.runOnIdle { input.value = "second" }
        compose.waitUntil(5_000) { compose.runOnIdle { started.count == 0L } }
        compose.runOnIdle { mounted.value = false }
        compose.waitUntil(5_000) { compose.runOnIdle { disposed.count == 0L } }
        release.countDown()
        assertTrue(finished.await(10, TimeUnit.SECONDS))
        compose.waitForIdle()
        compose.runOnIdle {
            assertFalse("second" in stored)
            assertEquals(0, beforeUpdates.get())
        }
    }
}
