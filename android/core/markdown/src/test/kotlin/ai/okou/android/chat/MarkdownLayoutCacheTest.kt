package ai.okou.android.chat

import androidx.compose.runtime.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import kotlinx.coroutines.CompletableDeferred
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MarkdownLayoutCacheTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun aStartedRevisionLandsBeforeTheNewestInputReplacesIt() {
        var input by mutableStateOf("first")
        var shown: Pair<String, Boolean>? = null
        val before = mutableListOf<String>()
        val started = CompletableDeferred<Unit>()
        val second = CompletableDeferred<String>()
        val latest = CompletableDeferred<String>()
        compose.setContent {
            val layout =
                rememberCurrentMarkdownLayout(
                    input,
                    beforeUpdate = { before += checkNotNull(shown).first },
                    initial = { "formatted $it" },
                ) {
                    when (it) {
                        "second" -> {
                            started.complete(Unit)
                            second.await()
                        }
                        "last" -> latest.await()
                        else -> error("Unexpected input $it")
                    }
                }
            SideEffect { shown = layout }
        }
        compose.runOnIdle {
            assertEquals("formatted first" to true, shown)
            input = "second"
        }
        compose.waitUntil(5_000) { compose.runOnIdle { started.isCompleted } }
        compose.runOnIdle { input = "third" }
        compose.runOnIdle {
            assertEquals("formatted first" to false, shown)
            input = "last"
        }
        compose.runOnIdle { second.complete("formatted second") }
        compose.runOnIdle {
            assertEquals("formatted second" to false, shown)
            latest.complete("formatted last")
        }
        compose.runOnIdle {
            assertEquals("formatted last" to true, shown)
            assertEquals(listOf("formatted first", "formatted second"), before)
        }
    }
}
