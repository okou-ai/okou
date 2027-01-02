"""Only instrument this ephemeral Debug capture. baseline.txt uses the ff0d9501 layout and Options functions."""
from pathlib import Path
import os
import shutil
import subprocess
import sys

here = Path(__file__).parent
base = Path("android/feature/conversation/src/main/kotlin/ai/okou/android/chat")
history = base / "HistoryMarkdown.kt"
row = base / "ConversationMessageRow.kt"
sources = {p: p.read_text() for p in [history, row]}

def replace(s, before, after):
    assert s.count(before) == 1, before
    return s.replace(before, after)

def instrument(s):
    s = replace(s, 'import androidx.compose.runtime.key', '''import androidx.compose.runtime.key
import androidx.compose.runtime.snapshotFlow''')
    s = replace(s, 'internal data class ReplyRendering', 'data class ReplyRendering')
    for name in ['preparingOpeningReply', 'rememberHasOptions']:
        s = replace(s, 'internal fun '+name, 'fun '+name)
    s = replace(s, '    private var totalSourceChars = 0L', '''    private var totalSourceChars = 0L
    fun counts() = "${entries.size}/$totalSourceChars"''')
    s = replace(s, '    val parsed = blocks.mapIndexed', '''    private val initial = sampleStart("Body")
    val parsed = blocks.mapIndexed''')
    s = replace(s, '    fun hasOptionsCard(): Boolean', '''    init { sampleStop(initial) }
    fun hasOptionsCard(): Boolean''')
    s = replace(s, '    val hooks = baseParseHooks(parser)', '''    val mark = sampleStart("Earlier")
    val hooks = baseParseHooks(parser)''')
    s = replace(s, '        .distinctBy { it.identity }\n        .toList()', '''        .distinctBy { it.identity }
        .toList().also { sampleStop(mark) }''')
    s = replace(s, '    val cacheThreadId =', '''    if (oldPath) return oldReplyMarkdown(messageId, blocks, earlier, artifacts,
        interactiveLinks, showCode, requireUrlTerminator, actionContext, beforeParsedLayout,
        readOnlyImageLabel, readOnlyOptions, readOnlyHtmlPreview, externalActions, artifactParser)
    val cacheThreadId =''')
    return s + '''
var oldPath = false
var capturedBlocks by mutableStateOf<List<HistoryBlock>?>(null)
private fun sampleStart(label: String): Long {
    android.os.Trace.beginSection("Parse/$label")
    return android.os.Debug.threadCpuTimeNanos()
}
private fun sampleStop(ns: Long) {
    val d = android.os.Debug.threadCpuTimeNanos() - ns
    android.os.Trace.endSection()
    android.os.Trace.beginSection("ParseCPU/$d")
    android.os.Trace.endSection()
}
''' + (here / "baseline.txt").read_text()

measured = {
    history: instrument(sources[history]),
    row: replace(sources[row], '    if (followsCard) {', '''    if (markdown != null) androidx.compose.runtime.SideEffect {
        capturedBlocks = markdown.blocks
    }
    if (followsCard) {''')
}

if sys.argv[1:] == ["--check"]:
    print([len(s) for s in measured.values()])
else:
    try:
        for p, s in measured.items():
            p.write_text(s)
        subprocess.run(["bash", "android/scripts/run-capture-scenario.sh", *sys.argv[1:]], check=True)
    finally:
        for p, s in sources.items():
            p.write_text(s)
        raw = Path("android/app/build/outputs/managed_device_android_test_additional_output")
        for p in raw.rglob("reply.perfetto-trace"):
            shutil.copyfile(p, Path(os.environ["OKOU_CAPTURE_OUTPUT_DIR"]) / p.name)
