"""Instrument only this disposable Debug capture, restoring both renderer sources on exit."""
from hashlib import sha256
from pathlib import Path
import subprocess
import sys

base = Path("android/core/markdown/src/main/kotlin/ai/okou/android/chat")
blocks = base / "MarkdownBlocks.kt"
layout = base / "MarkdownLayout.kt"
sources = {p: p.read_text() for p in [blocks, layout]}

def part(s, start, stop):
    return s[s.index(start):s.index(stop, s.index(start))]

def before(src):
    # Undo the two changes and verify the entire baseline file from 0db9b1f1.
    src = src.replace('private val UnannotatedText = AnnotatedString("")\n\n', '')
    src = src.replace(part(src, '    val spans = embeds.media[path].orEmpty()\n    // Plain cells', '    val showImages = embeds.renderImage'), '')
    src = src.replace('    val inserts =\n        remember(content', '    val spans = embeds.media[path].orEmpty()\n    val inserts =\n        remember(content')
    src = src.replace(part(src, '                val body = MaterialTheme.typography.bodyLarge.copy(fontWeight = null)', '                for ((index, row) in rows.withIndex())'), '')
    src = src.replace('                    val cellStyle = if (index == 0) header else body\n', '')
    src = src.replace('                            val cellModifier =\n', '''                            val cellStyle =
                                MaterialTheme.typography.bodyLarge.copy(
                                    fontWeight = if (index == 0) FontWeight.SemiBold else null,
                                )
                            val cellModifier =
''')
    assert sha256(src.encode()).hexdigest() == 'fcd2e2e72850aadc812448b1446680cf5150cde4a622e1c8cbf4b8feec4c7240'
    return src

def mark(src, statement, name):
    assert src.count(statement) == 1
    return src.replace(statement, f'android.os.Trace.beginSection("Reply.{name}")\n{statement}\nandroid.os.Trace.endSection()')

def instrument(src):
    original = before(src)
    column = part(original,'@Composable\nprivate fun MarkdownBlockColumn(', '@Composable\nprivate fun tableColumnWidths(')
    table = part(original,'@Composable\nprivate fun MarkdownTable(', 'private fun MarkdownBlock.isHeading()')
    widths = 'val widths = tableColumnWidths(rows, maxWidth, showCards = showCards, links = links)'
    call = part(src,'        MarkdownBlockColumn(\n            blocks,','\n    }\n}')
    assert src.count(call) == 1
    def old(s):
        for key in ['MarkdownBlockColumn','MarkdownContentView','MarkdownTable']:
            s = s.replace(key+'(',key+'Before(')
        return s
    def cpu(fragment, name):
        return ('val start' + name + ' = android.os.Debug.threadCpuTimeNanos()\n' + fragment +
                '\nval elapsed' + name + ' = android.os.Debug.threadCpuTimeNanos() - start' + name +
                '\nandroid.os.Trace.beginSection("Reply.Cpu' + name + '/$elapsed' + name +
                '")\nandroid.os.Trace.endSection()')
    def with_table_timing(s):
        body = part(s, widths, '\n    }\n}')
        measured = body.replace(widths, cpu(mark(widths, widths, 'Widths'), 'Widths'))
        return s.replace(body, cpu(measured, 'Table'))
    compare = 'if (probeCandidate) {\n' + call + '\n} else {\n' + old(call) + '\n}'
    return (with_table_timing(src).replace(call, cpu(compare, 'Blocks'))
            + '\nvar probeCandidate = false\n' + old(column + with_table_timing(table)))

def timing(src):
    src = mark(src, 'val cached = lookup?.invoke(input)', 'Lookup')
    src = mark(src, 'val parsed = render(input)', 'Parse')
    return src.replace('        val initial =', '''        android.os.Trace.beginSection(if (cached != null) "Reply.Hit" else "Reply.Miss")
        android.os.Trace.endSection()
        val initial =''')

measured = {blocks: instrument(sources[blocks]), layout: timing(sources[layout])}
if __name__ == "__main__" and sys.argv[1:] != ["--check"]:
    try:
        for p, s in measured.items():
            p.write_text(s)
        subprocess.run(["bash", "android/scripts/run-capture-scenario.sh", *sys.argv[1:]], check=True)
    finally:
        for p, s in sources.items():
            p.write_text(s)
