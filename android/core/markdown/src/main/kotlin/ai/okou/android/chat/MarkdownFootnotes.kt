package ai.okou.android.chat

import org.commonmark.ext.footnotes.FootnoteDefinition
import org.commonmark.ext.footnotes.FootnoteReference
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

internal const val MarkdownFootnoteAnnotation = "markdown-footnote"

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

// Remove only wrappers emptied by this definition. Leave authored empty items alone.
private fun FootnoteDefinition.detachFromBody() {
    var root: Node = this
    while (root.previous == null && root.next == null) {
        val parent = root.parent
        if (parent !is BlockQuote && parent !is ListItem && parent !is ListBlock) break
        root = parent
    }
    root.unlink()
}

/** Use the same block tree for rendering, Copy, Find and source-based table/code lookup. */
internal fun Node.resolveFootnotes() {
    val definitions = DefinitionMap(FootnoteDefinition::class.java)
    accept(
        object : AbstractVisitor() {
            override fun visit(node: CustomBlock) {
                visitChildren(node)
                if (node is FootnoteDefinition) {
                    val blocks = generateSequence(node.firstChild) { it.next }
                    if (blocks.any { it !is LinkReferenceDefinition }) {
                        definitions.putIfAbsent(node.label, node)
                    }
                    node.detachFromBody()
                }
            }
        },
    )

    val notes = MarkdownFootnoteList()
    val items = mutableMapOf<FootnoteDefinition, MarkdownFootnoteItem>()
    val references =
        object : AbstractVisitor() {
            override fun visit(node: CustomNode) {
                if (node !is FootnoteReference) return visitChildren(node)
                val definition = definitions[node.label]
                val replacement =
                    if (
                        definition == null ||
                            generateSequence(node.parent) { it.parent }
                                .any { it is Link || it is Image }
                    ) {
                        // Do not place another interactive target inside a link or an image label.
                        Text("[^${node.label}]")
                    } else {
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
                        MarkdownFootnoteReference(item.label, item.number, ++item.references)
                    }
                replacement.sourceSpans = node.sourceSpans
                node.insertBefore(replacement)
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
