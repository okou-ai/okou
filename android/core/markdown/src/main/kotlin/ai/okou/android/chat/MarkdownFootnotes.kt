package ai.okou.android.chat

import org.commonmark.ext.footnotes.FootnoteDefinition
import org.commonmark.ext.footnotes.FootnoteReference
import org.commonmark.ext.footnotes.internal.FootnoteBlockParser
import org.commonmark.internal.BlockStartImpl
import org.commonmark.internal.InlineParserImpl
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Block
import org.commonmark.node.BlockQuote
import org.commonmark.node.CustomBlock
import org.commonmark.node.CustomNode
import org.commonmark.node.DefinitionMap
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.ListBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.InlineParser
import org.commonmark.parser.InlineParserContext
import org.commonmark.parser.SourceLine
import org.commonmark.parser.SourceLines
import org.commonmark.parser.beta.LinkInfo
import org.commonmark.parser.beta.LinkProcessor
import org.commonmark.parser.beta.LinkResult
import org.commonmark.parser.beta.Position
import org.commonmark.parser.beta.Scanner
import org.commonmark.parser.block.BlockContinue
import org.commonmark.parser.block.BlockParser
import org.commonmark.parser.block.BlockParserFactory
import org.commonmark.parser.block.BlockStart
import org.commonmark.parser.block.MatchedBlockParser
import org.commonmark.parser.block.ParserState

internal const val MarkdownFootnoteAnnotation = "markdown-footnote"
internal const val FootnoteIndent = 4

// CommonMark 0.33.0 continues a note at absolute column 4, even when a quote or
// list has already consumed that prefix. Keep its grammar and definition map,
// but measure continuation indentation from the enclosing container.
internal object NestedFootnoteFactory : BlockParserFactory {
    private val definitions = FootnoteBlockParser.Factory()

    override fun tryStart(state: ParserState, matched: MatchedBlockParser): BlockStart? {
        if (state.column == 0) return BlockStart.none()
        val start =
            definitions.tryStart(state, matched) as? BlockStartImpl ?: return BlockStart.none()
        val note = start.blockParsers.single()
        val nested =
            object : BlockParser by note {
                override fun tryContinue(state: ParserState): BlockContinue? =
                    if (state.indent >= FootnoteIndent)
                        BlockContinue.atColumn(state.column + FootnoteIndent)
                    else note.tryContinue(state)
            }
        return BlockStart.of(nested).atIndex(start.newIndex)
    }
}

internal fun footnoteKey(label: String, occurrence: Int) = "$label/$occurrence"

internal class MarkdownFootnoteReference(val label: String, val number: Int, val occurrence: Int) :
    CustomNode() {
    val marker: String
        get() = "[$number]"
}

internal fun Node.footnoteReferences(): Sequence<MarkdownFootnoteReference> =
    if (this is MarkdownFootnoteReference) sequenceOf(this)
    else generateSequence(firstChild) { it.next }.flatMap { it.footnoteReferences() }

internal class MarkdownFootnoteItem(val label: String, val number: Int) : ListItem() {
    var references = 0
}

internal class MarkdownFootnoteList : OrderedList() {
    init {
        markerStartNumber = 1
        markerDelimiter = "."
    }
}

// A link label needs a second opening bracket and a destination after the note.
// Keep the normal parser for the common [link](url)[^a] and [^a][^b] forms.
internal fun String.mayHaveFootnoteInLabel(): Boolean {
    val note = indexOf("[^", indexOf('[') + 1)
    if (note < 0) return false
    val close = indexOf(']', note + 2)
    return close >= 0 && (indexOf("](", close + 1) >= 0 || indexOf("][", close + 1) >= 0)
}

// CommonMark treats a resolved footnote as a link, disabling any enclosing link.
// Let the extension match notes without consuming them, so CommonMark still parses
// complete destinations and skips code and escapes. Only redo the affected inlines.
internal class FootnoteInlineParser(private val context: InlineParserContext) : InlineParser {
    private val references = mutableMapOf<Position, String>()
    private val normal = InlineParserImpl(context)
    private val scan =
        parser(
            LinkProcessor { info, scanner, _ ->
                if (
                    context.customLinkProcessors.any { it.process(info, scanner, context) != null }
                ) {
                    references[info.afterTextBracket()] = info.text(scanner).removePrefix("^")
                }
                LinkResult.none()
            },
        )

    private val marked by
        lazy(LazyThreadSafetyMode.NONE) {
            parser(
                LinkProcessor { info, _, _ -> markedReference(info) },
                context.customLinkMarkers + '<',
            )
        }

    private fun parser(processor: LinkProcessor, markers: Set<Char> = context.customLinkMarkers) =
        InlineParserImpl(
            object : InlineParserContext by context {
                override fun getCustomLinkMarkers() = markers

                override fun getCustomLinkProcessors() = listOf(processor)
            },
        )

    private fun markedReference(info: LinkInfo): LinkResult? {
        val label = references[info.afterTextBracket()] ?: return LinkResult.none()
        return LinkResult.replaceWith(FootnoteReference(label), info.afterTextBracket())
            .includeMarker()
    }

    override fun parse(lines: SourceLines, block: Node) {
        if (lines.lines.none { "[^" in it.content }) return normal.parse(lines, block)
        val source = lines.content
        if (!source.mayHaveFootnoteInLabel()) return normal.parse(lines, block)
        references.clear()
        scan.parse(lines, block)
        if (references.isEmpty()) return
        while (block.firstChild != null) block.firstChild.unlink()
        marked.parse(markReferences(lines, source), block)
    }

    // CommonMark allows marked links to nest. "<[a]" has the same width as "[^a]"
    // and stops a bare URL. Scanner positions are local to these inlines, so callers
    // don't need to collect source spans for the whole document.
    private fun markReferences(lines: SourceLines, source: String): SourceLines {
        val scanner = Scanner.of(lines)
        val text = StringBuilder(source)
        for (i in source.indices) {
            scanner.next()
            if (source[i] != ']') continue
            val label = references[scanner.position()] ?: continue
            val start = i - label.length - 2
            text[start] = '<'
            text[start + 1] = '['
        }
        val markedLines = text.lineSequence().iterator()
        return SourceLines.of(lines.lines.map { SourceLine.of(markedLines.next(), it.sourceSpan) })
    }
}

// A link definition supplies a destination but contributes no visible content.
private fun Node.hasReadableBlocks(): Boolean =
    generateSequence(firstChild) { it.next }
        .any {
            when (it) {
                is LinkReferenceDefinition -> false
                is BlockQuote,
                is ListBlock,
                is ListItem -> it.hasReadableBlocks()
                else -> true
            }
        }

private fun Node.detachDefinition() {
    var root: Node = this
    while (true) {
        val parent = root.parent
        root.unlink()
        when (parent) {
            // Other list items, including deliberately empty ones, keep their markers.
            is ListBlock -> if (parent.firstChild != null) return
            is BlockQuote,
            is ListItem -> if (parent.hasReadableBlocks()) return
            else -> return
        }
        root = parent
    }
}

/** Use the same block tree for rendering, Copy, Find and source-based table/code lookup. */
internal fun Node.resolveFootnotes() {
    val definitions = DefinitionMap(FootnoteDefinition::class.java)
    accept(
        object : AbstractVisitor() {
            override fun visit(node: LinkReferenceDefinition) {
                // Links already have their destinations. Don't move invisible definitions
                // or the wrappers they empty into the note's rendered block list.
                if (generateSequence(node.parent) { it.parent }.any { it is FootnoteDefinition }) {
                    node.detachDefinition()
                }
            }

            override fun visit(node: CustomBlock) {
                visitChildren(node)
                if (node is FootnoteDefinition) {
                    if (node.hasReadableBlocks()) {
                        definitions.putIfAbsent(node.label, node)
                    }
                    node.detachDefinition()
                }
            }
        },
    )

    val notes = MarkdownFootnoteList()
    val items = mutableMapOf<FootnoteDefinition, MarkdownFootnoteItem>()
    val references =
        object : AbstractVisitor() {
            private var afterLabel: Node? = null

            private fun visitLabel(node: Node) {
                // A linked image belongs to the outer link's click target.
                if (afterLabel != null) return visitChildren(node)
                afterLabel = node
                visitChildren(node)
                afterLabel = null
            }

            override fun visit(node: Link) = visitLabel(node)

            override fun visit(node: Image) = visitLabel(node)

            override fun visit(node: CustomNode) {
                if (node !is FootnoteReference) return visitChildren(node)
                val definition = definitions[node.label]
                if (definition == null) {
                    node.insertBefore(
                        Text("[^${node.label}]").apply { sourceSpans = node.sourceSpans },
                    )
                    node.unlink()
                    return
                }
                val item =
                    items.getOrPut(definition) {
                        MarkdownFootnoteItem(definition.label, items.size + 1).apply {
                            sourceSpans = definition.sourceSpans
                            while (definition.firstChild != null) {
                                appendChild(definition.firstChild as Block)
                            }
                            notes.appendChild(this)
                        }
                    }
                val reference =
                    MarkdownFootnoteReference(item.label, item.number, ++item.references)
                reference.sourceSpans = node.sourceSpans
                val anchor = afterLabel
                if (anchor == null) node.insertBefore(reference)
                else {
                    anchor.insertAfter(reference)
                    afterLabel = reference
                }
                node.unlink()
            }
        }
    accept(references)
    if (items.isEmpty()) return

    // Follow references in the notes after the body. Each definition joins the list only once,
    // even if two notes refer to one another.
    var item = notes.firstChild
    while (item != null) {
        item.accept(references)
        item = item.next
    }
    appendChild(ThematicBreak())
    appendChild(notes)
}
