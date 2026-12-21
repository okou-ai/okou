package ai.okou.android.artifacts

import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.api.lowlevel.Parse
import org.snakeyaml.engine.v2.common.Anchor
import org.snakeyaml.engine.v2.events.AliasEvent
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
import org.tomlj.TomlParseOptions
import org.tomlj.TomlPosition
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

    fun children(parent: DocumentNode?, container: Event) {
        val array = container is SequenceStartEvent
        require(array || container is MappingStartEvent)
        var index = 0
        while (true) {
            val first = next()
            if (first is MappingEndEvent || first is SequenceEndEvent) {
                mark(first.endMark.get().index)
                return
            }
            require(array || first is ScalarEvent)
            val key = if (array) "[${index++}]" else (first as ScalarEvent).value
            val start = mark(first.startMark.get().index)
            val event = if (array) first else next()
            val from = mark(event.startMark.get().index)
            val segment = if (array) key else keySegment(key)
            var until = mark(event.endMark.get().index)
            val scalar =
                when (event) {
                    is ScalarEvent -> event.value
                    is AliasEvent -> source.substring(from, until)
                    else -> null
                }
            val indent = event.startMark.get().column
            val node =
                add(
                    parent,
                    key.ifEmpty { "\"\"" },
                    (if (parent == null) "$" else "") + segment,
                    start,
                    scalar,
                ) {
                    val raw = source.substring(from, until)
                    if (scalar != null) raw
                    else raw.trimEnd().replace("\n" + " ".repeat(indent), "\n")
                }
            if (scalar == null) {
                children(node, event)
                until = position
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

    fun entry(
        parent: DocumentNode?,
        key: String,
        value: Any,
        position: TomlPosition?,
        element: Boolean = false,
    ) {
        requireNotNull(position)
        val start = offset(position.line() - 1, position.column() - 1)
        val segment =
            if (element) key else (if (parent == null) "" else ".") + Toml.joinKeyPath(listOf(key))
        val scalar =
            when (value) {
                is TomlTable,
                is TomlArray -> null
                is String -> "\"${Toml.tomlEscape(value)}\""
                else -> value.toString()
            }
        val node =
            add(parent, key.ifEmpty { "\"\"" }, segment, start, scalar) {
                when (value) {
                    is TomlTable -> value.toToml()
                    is TomlArray -> value.toToml()
                    else -> checkNotNull(scalar)
                }
            }
        when (value) {
            is TomlTable ->
                for ((name, child) in value.entrySet()) {
                    entry(node, name, child, value.inputPositionOf(listOf(name)))
                }
            is TomlArray -> {
                for (i in 0 until value.size()) entry(
                    node,
                    "[$i]",
                    value.get(i),
                    value.inputPositionOf(i),
                    element = true,
                )
            }
        }
    }
    for ((key, value) in table.entrySet()) {
        entry(null, key, value, table.inputPositionOf(listOf(key)))
    }
}
