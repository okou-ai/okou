package ai.okou.android.artifacts

import kotlinx.serialization.json.JsonPrimitive
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.api.lowlevel.Parse
import org.snakeyaml.engine.v2.common.Anchor
import org.snakeyaml.engine.v2.events.AliasEvent
import org.snakeyaml.engine.v2.events.CollectionStartEvent
import org.snakeyaml.engine.v2.events.DocumentEndEvent
import org.snakeyaml.engine.v2.events.DocumentStartEvent
import org.snakeyaml.engine.v2.events.Event
import org.snakeyaml.engine.v2.events.MappingEndEvent
import org.snakeyaml.engine.v2.events.MappingStartEvent
import org.snakeyaml.engine.v2.events.NodeEvent
import org.snakeyaml.engine.v2.events.ScalarEvent
import org.snakeyaml.engine.v2.events.SequenceEndEvent
import org.snakeyaml.engine.v2.events.SequenceStartEvent
import org.snakeyaml.engine.v2.events.StreamEndEvent
import org.snakeyaml.engine.v2.events.StreamStartEvent
import org.tomlj.Toml
import org.tomlj.TomlArray
import org.tomlj.TomlEntry
import org.tomlj.TomlParseOptions
import org.tomlj.TomlTable

// Read syntax events only. Never construct tagged objects or resolve aliases.
internal fun StructureBuilder.yaml() {
    val settings = LoadSettings.builder().setCodePointLimit(source.length).build()
    val events = Parse(settings).parseString(source).iterator()
    val anchors = mutableSetOf<Anchor>()
    fun next(): Event {
        val event = events.next()
        if (event is AliasEvent) require(event.alias in anchors)
        else if (event is NodeEvent) event.anchor.ifPresent { anchors.add(it) }
        return event
    }
    require(events.next() is StreamStartEvent && events.next() is DocumentStartEvent)

    // Marks count Unicode code points. Advance once in event order to map to UTF-16.
    var codePoint = 0
    var position = 0
    fun mark(index: Int): Int {
        position = source.offsetByCodePoints(position, index - codePoint)
        codePoint = index
        return position
    }

    fun CollectionStartEvent.blockIndent(): Int {
        val end = endMark.get()
        // For a sequence aligned with its key, the mark is just after the first dash.
        if (
            this is SequenceStartEvent &&
                end.column > 0 &&
                source[offset(end.line, end.column) - 1] == '-'
        ) {
            return end.column - 1
        }
        return end.column
    }

    fun children(parent: DocumentNode?, container: Event, implicitPair: Boolean = false) {
        val array = container is SequenceStartEvent
        require(container is CollectionStartEvent)
        var index = 0
        while (true) {
            val first = next()
            if (first is MappingEndEvent || first is SequenceEndEvent) {
                // Block end marks point past the following indentation. Keep the last
                // token's end so block scalars retain their significant final newlines.
                if (container.isFlow && !implicitPair) mark(first.endMark.get().index)
                return
            }
            require(array || first is ScalarEvent)
            val key = if (array) "[${index++}]" else (first as ScalarEvent).value
            val start = mark(first.startMark.get().index)
            val event = if (array) first else next()
            val from = mark(event.startMark.get().index)
            val segment = if (array) key else keySegment(key)
            var until = mark(event.endMark.get().index)
            // In [x: 1, y: 2], the implicit mapping ends at the sequence's comma or bracket.
            // Copy just the pair and supply its own braces so even ["x":1] stays a mapping.
            val pair =
                event is MappingStartEvent && event.isFlow && source.getOrNull(until - 1) != '{'
            val scalar =
                when (event) {
                    is ScalarEvent ->
                        event.value.ifEmpty { source.substring(from, until).ifEmpty { "null" } }
                    is AliasEvent -> source.substring(from, until)
                    else -> null
                }
            // Empty block items have a zero-width mark just after the dash, even at EOF.
            val location = if (array && event is ScalarEvent && from == until) start - 1 else start
            // Block collections start at their indentation after any anchor or tag. A literal
            // or folded scalar's explicit indentation is relative to its enclosing block.
            val indent =
                when {
                    event is CollectionStartEvent && !event.isFlow -> event.blockIndent()
                    event is ScalarEvent && (event.isLiteral || event.isFolded) ->
                        container.blockIndent()
                    else -> 0
                }
            val node =
                add(
                    parent,
                    key.ifEmpty { "\"\"" },
                    (if (parent == null) "$" else "") + segment,
                    location,
                    scalar,
                ) {
                    val raw = source.substring(from, until)
                    when {
                        raw.isEmpty() -> "null"
                        pair -> "{$raw}"
                        indent == 0 -> raw
                        else -> raw.replace("\n" + " ".repeat(indent), "\n")
                    }
                }
            if (scalar == null) {
                children(node, event, pair)
                until = position
                if (!node.isBranch) node.value = if (event is SequenceStartEvent) "[]" else "{}"
            }
        }
    }
    children(null, next())
    require(events.next() is DocumentEndEvent && events.next() is StreamEndEvent)
}

internal fun StructureBuilder.toml() {
    val table =
        Toml.parse(source, TomlParseOptions.defaults().withMaxNestingDepth(MaxStructureDepth))
    require(!table.hasErrors())

    fun entry(parent: DocumentNode?, key: String, item: TomlEntry, element: Boolean = false) {
        val position = requireNotNull(item.position())
        val start = offset(position.line() - 1, position.column() - 1)
        val segment =
            if (element) key else (if (parent == null) "" else ".") + Toml.joinKeyPath(listOf(key))
        val value = item.value().get()
        val scalar =
            when (value) {
                is TomlTable -> if (value.isEmpty) "{}" else null
                is TomlArray -> if (value.isEmpty) "[]" else null
                is String -> JsonPrimitive(value).toString().replace("\u007f", "\\u007f")
                else -> {
                    // Keep the parsed number, boolean or date token. JVM toString() loses
                    // TOML spelling for infinities, grouped integers and zero seconds.
                    val token = requireNotNull(item.value().position())
                    val from = offset(token.line() - 1, token.column() - 1)
                    val end = source.indexOfAny(charArrayOf(',', '#', ']', '}', '\n'), from)
                    source.substring(from, if (end < 0) source.length else end).trimEnd()
                }
            }
        val node =
            add(parent, key.ifEmpty { "\"\"" }, segment, start, scalar) {
                scalar
                    ?: when (value) {
                        is TomlTable -> value.toToml()
                        else -> (value as TomlArray).toToml()
                    }
            }
        when (value) {
            is TomlTable ->
                for (name in value.keySet()) {
                    entry(node, name, checkNotNull(value.entry(listOf(name))))
                }
            is TomlArray ->
                for (i in 0 until value.size()) {
                    entry(node, "[$i]", value.entry(i), element = true)
                }
        }
    }
    for (key in table.keySet()) {
        entry(null, key, checkNotNull(table.entry(listOf(key))))
    }
}
