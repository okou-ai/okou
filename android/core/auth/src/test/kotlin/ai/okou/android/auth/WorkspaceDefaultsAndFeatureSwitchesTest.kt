package ai.okou.android.auth

import ai.okou.android.api.generated.InitializePreferencesRequestLocale
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceDefaultsAndFeatureSwitchesTest {
    @Test
    fun initialLocaleMapsChineseScriptsAndFallbacks() {
        assertEquals(
            InitializePreferencesRequestLocale.ZH_HANS,
            initialLocale(Locale.forLanguageTag("zh-Hans-CN")),
        )
        assertEquals(
            InitializePreferencesRequestLocale.ZH_HANT,
            initialLocale(Locale.forLanguageTag("zh-TW")),
        )
        assertEquals(
            InitializePreferencesRequestLocale.ID_ID,
            initialLocale(Locale.forLanguageTag("id-ID")),
        )
        assertEquals(
            InitializePreferencesRequestLocale.EN_US,
            initialLocale(Locale.forLanguageTag("sv-SE")),
        )
    }

    @Test
    fun initialTimezoneAcceptsKnownIanaIdAndRejectsUnknown() {
        assertEquals("UTC", initialTimezone("UTC"))
        assertNull(initialTimezone("Invalid/Timezone_Does_Not_Exist"))
    }

    @Test
    fun concurrentReadsCoalesceAndApplyEffectiveUpdatesSnapshot() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val reads = AtomicInteger()
            val gate = CompletableDeferred<Unit>()
            val switches =
                ViewModelProvider(
                    store,
                    viewModelFactory {
                        initializer {
                            WorkspaceFeatureSwitches(
                                readEnabled = {
                                    reads.incrementAndGet()
                                    gate.await()
                                    setOf("_debug")
                                },
                            )
                        }
                    },
                )[WorkspaceFeatureSwitches::class.java]
            val first = async { switches.read() }
            val second = async { switches.read() }
            runCurrent()
            assertEquals(1, reads.get())
            switches.applyEffective(mapOf("markdownHtmlPreview" to true))
            gate.complete(Unit)
            assertEquals(setOf("_debug", "markdownHtmlPreview"), first.await())
            assertEquals(setOf("_debug", "markdownHtmlPreview"), second.await())
            assertEquals(true, switches.snapshot.value["markdownHtmlPreview"])
            switches.markDisabled("_debug")
            assertEquals(false, switches.snapshot.value["_debug"])
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }
}
