package ai.okou.android.artifacts

import java.util.Optional
import kotlinx.serialization.json.JsonPrimitive
import org.snakeyaml.engine.v2.api.DumpSettings
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.api.lowlevel.Parse
import org.snakeyaml.engine.v2.api.lowlevel.Present
import org.snakeyaml.engine.v2.common.Anchor
import org.snakeyaml.engine.v2.events.AliasEvent
import org.snakeyaml.engine.v2.events.CollectionEndEvent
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
import org.tomlj.MutableTomlArray
import org.tomlj.MutableTomlEntry
import org.tomlj.MutableTomlTable
import org.tomlj.Toml
import org.tomlj.TomlComment
import org.tomlj.TomlParseOptions
import org.tomlj.TomlWriteOptions

// Read syntax events only. Never construct tagged objects or resolve aliases.
internal fun StructureBuilder.yaml() {
    val settings = LoadSettings.builder().setCodePointLimit(source.length).build()
    val parser = Parse(settings).parseString(source).iterator()
    require(parser.next() is StreamStartEvent && parser.next() is DocumentStartEvent)
    val anchors = mutableSetOf<Anchor>()
    val events = mutableListOf<Event>()
    fun next(): Event {
        val event = parser.next()
        if (event is AliasEvent) require(event.alias in anchors)
        else if (event is NodeEvent) event.anchor.ifPresent { anchors.add(it) }
        events += event.forCopy()
        return event
    }

    // Marks count Unicode code points. Advance once in event order to map to UTF-16.
    var codePoint = 0
    var position = 0
    fun mark(index: Int): Int {
        position = source.offsetByCodePoints(position, index - codePoint)
        codePoint = index
        return position
    }

    fun children(parent: DocumentNode?, container: Event) {
        require(container is CollectionStartEvent)
        val array = container is SequenceStartEvent
        var index = 0
        while (true) {
            val first = next()
            if (first is CollectionEndEvent) return
            require(array || first is ScalarEvent)
            val key = if (array) "[${index++}]" else (first as ScalarEvent).value
            val start = mark(first.startMark.get().index)
            val event = if (array) first else next()
            val segment = if (array) key else keySegment(key)
            val from = mark(event.startMark.get().index)
            val until = mark(event.endMark.get().index)
            val scalar =
                when (event) {
                    is ScalarEvent ->
                        event.value.ifEmpty { source.substring(from, until).ifEmpty { "null" } }
                    is AliasEvent -> "*${event.alias}"
                    else -> null
                }
            // Empty block items have a zero-width mark just after the dash, even at EOF.
            val location = if (array && event is ScalarEvent && from == until) start - 1 else start
            val begin = events.lastIndex
            var end = events.size
            val node =
                add(
                    parent,
                    key.ifEmpty { "\"\"" },
                    (if (parent == null) "$" else "") + segment,
                    location,
                    scalar,
                ) {
                    events.subList(begin, end).emitYaml()
                }
            if (event is CollectionStartEvent) {
                children(node, event)
                end = events.size
                if (!node.isBranch) node.value = if (event is SequenceStartEvent) "[]" else "{}"
            }
        }
    }
    children(null, next())
    require(parser.next() is DocumentEndEvent && parser.next() is StreamEndEvent)
}

// All nodes share one event list. Drop source marks, which retain the reader's input buffers.
private fun Event.forCopy(): Event =
    when (this) {
        is ScalarEvent -> {
            // In flow mappings the emitter otherwise writes omitted values as ! '' (a string).
            val text = if (value.isEmpty() && implicit.canOmitTagInPlainScalar()) "null" else value
            ScalarEvent(anchor, tag, implicit, text, scalarStyle)
        }
        is AliasEvent -> AliasEvent(anchor)
        is MappingStartEvent -> MappingStartEvent(anchor, tag, isImplicit, flowStyle)
        is SequenceStartEvent -> SequenceStartEvent(anchor, tag, isImplicit, flowStyle)
        is MappingEndEvent -> MappingEndEvent()
        is SequenceEndEvent -> SequenceEndEvent()
        else -> error("Expected a YAML node")
    }

private fun List<Event>.emitYaml(): String {
    // An empty string emitted as a document gets a leading "---" that would become
    // part of the value when pasted after a key. Keep tags and anchors on named values.
    val root = first()
    if (
        root is ScalarEvent && root.value.isEmpty() && !root.tag.isPresent && !root.anchor.isPresent
    ) {
        return "\"\""
    }
    val document =
        sequenceOf(StreamStartEvent(), DocumentStartEvent(false, Optional.empty(), emptyMap())) +
            this +
            sequenceOf(DocumentEndEvent(false), StreamEndEvent())
    val yaml =
        Present(DumpSettings.builder().setSplitLines(false).build())
            .emitToString(document.iterator())
    // A block scalar can own the final line break normally added by the emitter.
    val last = last { it is NodeEvent }
    val keepBreak =
        last is ScalarEvent && (last.isLiteral || last.isFolded) && last.value.endsWith('\n')
    return if (keepBreak) yaml else yaml.removeSuffix("\n")
}

// Wrapping a long inline table introduces TOML 1.1 syntax into a TOML 1.0 document.
private val tomlCopyOptions = TomlWriteOptions.defaults().withMaxLineWidth(Int.MAX_VALUE)

internal fun StructureBuilder.toml() {
    val table =
        Toml.parse(source, TomlParseOptions.defaults().withMaxNestingDepth(MaxStructureDepth))
    require(!table.hasErrors())

    fun entry(
        parent: DocumentNode?,
        key: String,
        item: MutableTomlEntry,
        element: Boolean = false,
    ) {
        // Even a comment inside a nested array forces Tomlj to wrap the enclosing inline
        // table. Drop comments from the copy model only. Source keeps the original text.
        item.comments().forEach { item.removeComment(it.placement()) }
        val position = requireNotNull(item.position())
        val start = offset(position.line() - 1, position.column() - 1)
        val segment =
            if (element) key else (if (parent == null) "" else ".") + Toml.joinKeyPath(listOf(key))
        val value = item.value().get()
        val scalar =
            when (value) {
                is MutableTomlTable -> if (value.isEmpty) "{}" else null
                is MutableTomlArray -> if (value.isEmpty) "[]" else null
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
                        is MutableTomlTable -> value.toToml(tomlCopyOptions)
                        else -> (value as MutableTomlArray).toToml(tomlCopyOptions)
                    }
            }
        when (value) {
            is MutableTomlTable -> {
                value.elements().filterIsInstance<TomlComment>().forEach(value::removeComment)
                for (name in value.keySet()) {
                    entry(node, name, checkNotNull(value.entry(listOf(name))))
                }
            }
            is MutableTomlArray -> {
                value.elements().filterIsInstance<TomlComment>().forEach(value::removeComment)
                for (i in 0 until value.size()) {
                    entry(node, "[$i]", value.entry(i), element = true)
                }
            }
        }
    }
    for (key in table.keySet()) {
        entry(null, key, checkNotNull(table.entry(listOf(key))))
    }
}
