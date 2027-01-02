package ai.okou.android.chat

import android.os.Debug
import android.os.Trace
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.CountDownLatch

object SlashCapture {
    var catalog by mutableStateOf<ComposerWorkflowCatalog?>(null)
    var skills by mutableStateOf<SkillSuggestions?>(null)
    @Volatile var sample: Sample? = null

    class Sample(val label: String, val query: String) {
        val edit = CountDownLatch(1)
        val result = CountDownLatch(1)
        val late = CountDownLatch(1)
        val highlighted = CountDownLatch(1)
        val insertion = CountDownLatch(1)
        @Volatile var first: String? = null
        var composing: (() -> Boolean)? = null

        fun mark(what: String) {
            Trace.beginSection("S:$label:$what")
            Trace.endSection()
        }

        private fun once(gate: CountDownLatch, what: String) {
            if (gate.count != 0L) {
                mark(what)
                gate.countDown()
            }
        }

        fun text(value: String) {
            if (value == "go /$query") once(edit, "edit")
            if (value == "go /$first " && first != null) once(insertion, "insert")
        }

        fun rows(token: String?, candidates: WorkflowCandidates, selected: String?) {
            if (query != token) return
            if (candidates.rows.isEmpty() && query != "revz") return
            first = candidates.rows.firstOrNull()?.name
            once(result, "rows")
            if (candidates.skills is ComposerSkills.Loaded) once(late, "mixed")
            if (selected != null) once(highlighted, "selected")
        }
    }

    fun <T> measure(name: String, run: () -> T): T {
        val target = sample ?: return run()
        val bytes = Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() ?: 0L
        Trace.beginSection("S:${target.label}:$name")
        val cpu = Debug.threadCpuTimeNanos()
        try {
            return run()
        } finally {
            val ns = Debug.threadCpuTimeNanos() - cpu
            Trace.endSection()
            val after = Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() ?: 0L
            target.mark("$name-data:$ns:${after-bytes}")
        }
    }
}
