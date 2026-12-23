package ai.okou.android.chat

import java.io.StringReader
import org.htmlunit.cssparser.dom.CSSStyleDeclarationImpl
import org.htmlunit.cssparser.dom.CSSStyleRuleImpl
import org.htmlunit.cssparser.dom.Property
import org.htmlunit.cssparser.parser.AbstractCSSParser
import org.htmlunit.cssparser.parser.CSSErrorHandler
import org.htmlunit.cssparser.parser.CSSOMParser
import org.htmlunit.cssparser.parser.CSSParseException
import org.htmlunit.cssparser.parser.InputSource
import org.htmlunit.cssparser.parser.condition.ClassCondition
import org.htmlunit.cssparser.parser.condition.IdCondition
import org.htmlunit.cssparser.parser.selector.ChildSelector
import org.htmlunit.cssparser.parser.selector.DescendantSelector
import org.htmlunit.cssparser.parser.selector.ElementSelector
import org.htmlunit.cssparser.parser.selector.Selector
import org.htmlunit.cssparser.parser.selector.SelectorSpecificity
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import org.jsoup.parser.Tag

// The default handler logs malformed CSS, which can contain private reply text.
private object IgnoreCssErrors : CSSErrorHandler {
    override fun warning(exception: CSSParseException) = Unit

    override fun error(exception: CSSParseException) = Unit

    override fun fatalError(exception: CSSParseException) = Unit
}

// Match only static selectors. Never send author CSS to jsoup's extended query language.
private fun ElementSelector.matches(element: Element): Boolean {
    if (localName != null && localNameLowerCase != element.normalName()) return false
    return conditions.orEmpty().all {
        when (it) {
            is ClassCondition -> it.value in element.classNames()
            is IdCondition -> it.value == element.id()
            else -> false
        }
    }
}

private fun Selector.matching(elements: List<Element>, depth: Int = 0): Set<Element> {
    if (depth >= AbstractCSSParser.MAX_NESTING_DEPTH) return emptySet()
    val simple = simpleSelector as? ElementSelector ?: return emptySet()
    val parents =
        when (this) {
            is ElementSelector -> return elements.filterTo(mutableSetOf(), simple::matches)
            is ChildSelector -> ancestorSelector.matching(elements, depth + 1)
            is DescendantSelector -> ancestorSelector.matching(elements, depth + 1)
            else -> return emptySet()
        }
    if (parents.isEmpty()) return emptySet()
    return elements.filterTo(mutableSetOf()) { element ->
        simple.matches(element) &&
            when (this) {
                is ChildSelector -> element.parent() in parents
                else -> element.parents().any { it in parents }
            }
    }
}

private val itemLayouts = setOf("flex", "inline-flex", "grid", "inline-grid")
private val blockLayouts =
    itemLayouts + setOf("block", "flow-root", "list-item", "table", "table-row", "table-cell")
private val inlineLayouts = setOf("inline", "inline-block", "inline-table", "initial", "unset")
private val displayValues = blockLayouts + inlineLayouts + setOf("contents", "none", "revert")
private val visibilityValues =
    setOf("hidden", "collapse", "visible", "initial", "inherit", "unset", "revert")

// CSSParser checks syntax but leaves value validation to the consumer.
private fun CSSStyleDeclarationImpl.textProperties() = properties.filter {
    when (it.name.lowercase()) {
        "display" -> it.value.cssText.lowercase() in displayValues
        "visibility" -> it.value.cssText.lowercase() in visibilityValues
        else -> false
    }
}

private class Declaration(property: Property, val specificity: SelectorSpecificity) {
    val value = property.value.cssText.lowercase()
    private val important = property.isImportant

    // Process declarations in source order, so a tie goes to the later one.
    fun overrides(other: Declaration?): Boolean =
        when {
            other == null -> true
            important != other.important -> important
            else -> specificity >= other.specificity
        }
}

private fun Document.previewStyles(
    elements: List<Element>,
): Map<Element, Map<String, Declaration>> {
    val styles = mutableMapOf<Element, MutableMap<String, Declaration>>()
    val parser = CSSOMParser().apply { setErrorHandler(IgnoreCssErrors) }

    fun apply(property: Property, specificity: SelectorSpecificity, matches: Collection<Element>) {
        val name = property.name.lowercase()
        val declaration = Declaration(property, specificity)
        for (element in matches) {
            val style = styles.getOrPut(element) { mutableMapOf() }
            if (declaration.overrides(style[name])) style[name] = declaration
        }
    }

    // Read in-memory text only. Imports and conditional groups never contribute top-level rules.
    for (style in select("style")) {
        val media = style.attr("media").trim()
        if (media.isNotEmpty() && !media.equals("all", ignoreCase = true)) continue
        val type = style.attr("type").trim()
        if (type.isNotEmpty() && !type.equals("text/css", ignoreCase = true)) continue
        // jsoup stores HTML style as data, SVG style as text.
        val css =
            if (style.tag().namespace() == Parser.NamespaceSvg) style.wholeText() else style.data()
        val sheet = parser.parseStyleSheet(InputSource(StringReader(css)), null) ?: continue
        for (rule in sheet.cssRules.rules) {
            if (rule !is CSSStyleRuleImpl) continue
            val properties = rule.style.textProperties()
            if (properties.isEmpty()) continue
            for (selector in rule.selectors) {
                val matches = selector.matching(elements)
                if (matches.isEmpty()) continue
                for (property in properties) apply(property, selector.selectorSpecificity, matches)
            }
        }
    }

    for (element in elements) {
        if (!element.hasAttr("style")) continue
        for (property in parser.parseStyleDeclaration(element.attr("style")).textProperties()) {
            apply(property, SelectorSpecificity.FROM_STYLE_ATTRIBUTE, listOf(element))
        }
    }
    return styles
}

// Jsoup separates blocks in text(). Change only this element, since siblings can share a Tag.
private fun Element.setBlockBoundary(block: Boolean) {
    if (isBlock == block) return
    val local = Tag(tagName(), tag().namespace())
    if (block) local.set(Tag.Block)
    if (tag().preserveWhitespace()) local.set(Tag.PreserveWhitespace)
    tag(local)
}

// SVG descendants inherit visibility from each use, so keep their overrides until traversal.
internal fun Document.applyPreviewStyles(): Map<Element, Boolean> {
    if (selectFirst("style, [style], svg") == null) return emptyMap()
    val body = body()
    val html = checkNotNull(body.parent())
    // staticChatDocument embeds only the body contents inside its own main element.
    html.clearAttributes()
    body.clearAttributes()
    val main = Element("main").appendChildren(body.childNodes())
    body.appendChild(main)
    val elements = html.allElements
    val styles = previewStyles(elements)
    val invisible = mutableSetOf<Element>()
    val svgVisibility = mutableMapOf<Element, Boolean>()
    val itemContainers = mutableSetOf<Element>()
    for (element in elements) {
        fun value(name: String) =
            styles[element]?.get(name)?.value
                ?: if (element.tag().namespace() == Parser.NamespaceSvg)
                    element.attr(name).lowercase()
                else ""

        val display = value("display")
        if (display == "none" && (element == html || element == body)) {
            body.empty()
            return emptyMap()
        }
        // Author display overrides the HTML hidden default. Keep the tree intact until
        // the original summary of each disclosure has been identified.
        if (display.isNotEmpty() && display != "revert") {
            element.attr("hidden", display == "none")
        }
        // A contents wrapper has no box. Its children participate in the enclosing layout.
        val item = element.parent() in itemContainers
        if (display in itemLayouts || (item && display == "contents")) itemContainers.add(element)
        when {
            display == "contents" -> element.setBlockBoundary(false)
            item || display in blockLayouts -> element.setBlockBoundary(true)
            display in inlineLayouts -> element.setBlockBoundary(false)
        }
        // Visibility is inherited, but a descendant can opt back in.
        val visible =
            when (value("visibility")) {
                "hidden",
                "collapse" -> false
                "visible",
                "initial" -> true
                else -> if (element.parent() in invisible) false else continue
            }
        if (element.tag().namespace() == Parser.NamespaceSvg) svgVisibility[element] = visible
        else if (!visible) {
            invisible.add(element)
            element.textNodes().forEach { it.remove() }
        }
    }
    return svgVisibility
}
