package ai.okou.android.chat

import ai.okou.android.CHAT_PROJECT
import ai.okou.android.api.httpError
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
internal class ComposerLookupRetryTest(
    private val pauseAt: Long,
    private val resumeAt: Long,
    private val expected: List<Long>,
) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "pause at {0} ms, resume at {1} ms")
        fun pauses() =
            listOf(
                arrayOf(1_000L, 2_000L, listOf(0L, 9_000L, 18_000L)),
                arrayOf(1_000L, 11_000L, listOf(0L, 11_000L, 20_000L)),
                arrayOf(10_000L, 20_000L, listOf(0L, 9_000L, 20_000L)),
            )
    }

    private fun TestScope.throttled(times: MutableList<Long>): Nothing {
        times += currentTime
        throw httpError(429, retryAfter = 9)
    }

    @Test
    fun slashVisitRetainsTheProjectBudget() = runTest {
        val times = mutableListOf<Long>()
        val project = SkillProject(CHAT_PROJECT, "host", "/repo")
        val catalog =
            ComposerSkillCatalog(this, { throttled(times) }, emptyFlow(), { true }, { throw it })
        val visit = catalog.Visit(project)
        val first = launch { visit.results.collect() }
        advanceTimeBy(pauseAt)
        first.cancelAndJoin()
        advanceTimeBy(resumeAt - pauseAt)
        val resumed = launch { visit.results.collect() }
        advanceUntilIdle()
        assertEquals(expected, times)
        assertEquals(ComposerSkills.Failed, catalog.initial(project))
        resumed.cancelAndJoin()
        visit.close()
    }

    @Test
    fun templatePickerRetainsBothSourceBudgets() = runTest {
        val builtins = mutableListOf<Long>()
        val workspace = mutableListOf<Long>()
        val service = ComposerTemplateService({ throttled(builtins) }, { throttled(workspace) })
        val catalog = ComposerTemplateCatalog(service, this, { true }, { throw it })
        catalog.show()
        advanceTimeBy(pauseAt)
        catalog.pause()
        advanceTimeBy(resumeAt - pauseAt)
        catalog.show()
        advanceUntilIdle()
        assertEquals("built-ins", expected, builtins)
        assertEquals("workspace", expected, workspace)
        assertEquals(2, catalog.state.failureCount)
        assertTrue(catalog.state.complete)
        catalog.close()
    }

    @Test
    fun mentionQueryRetainsItsBudget() = runTest {
        val times = mutableListOf<Long>()
        val lookup = MentionLookup<String>(this, { true }, { throw it }) { throttled(times) }
        lookup.resume(emptyFlow())
        advanceTimeBy(pauseAt)
        lookup.pause()
        advanceTimeBy(resumeAt - pauseAt)
        lookup.resume(emptyFlow())
        advanceUntilIdle()
        assertEquals(expected, times)
        assertTrue(checkNotNull(lookup.value).result.isFailure)
        lookup.pause()
    }
}
