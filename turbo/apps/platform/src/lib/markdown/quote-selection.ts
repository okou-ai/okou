import type { MarkdownMath } from "./math.ts";

const MATH_SELECTOR = "[data-math-status]";
const MATH_SOURCE = Symbol("quoted math source");

type QuotedMathElement = Element & { [MATH_SOURCE]?: MarkdownMath };

export function registerQuotedMath(
  element: QuotedMathElement | null,
  formula: MarkdownMath,
): void {
  if (element) {
    element[MATH_SOURCE] = formula;
  }
}

function mathSource(element: QuotedMathElement): MarkdownMath | undefined {
  return element[MATH_SOURCE];
}

function closestMath(node: Node): Element | null {
  const element = node instanceof Element ? node : node.parentElement;
  const candidate = element?.closest(MATH_SELECTOR);
  return candidate && mathSource(candidate) ? candidate : null;
}

function quotedNodeText(node: Node, range: Range): string {
  if (!range.intersectsNode(node)) {
    return "";
  }
  if (node instanceof Text) {
    const start = node === range.startContainer ? range.startOffset : 0;
    const end = node === range.endContainer ? range.endOffset : node.length;
    return node.data.slice(start, end);
  }
  if (node instanceof Element) {
    const formula = mathSource(node);
    if (formula) {
      return formula.displayMode ? `\n${formula.raw}\n` : formula.raw;
    }
    if (node.tagName === "BR") {
      return "\n";
    }
  }
  const text = Array.from(node.childNodes, (child) => {
    return quotedNodeText(child, range);
  }).join("");
  return node instanceof Element &&
    node.matches(
      "address, article, blockquote, div, h1, h2, h3, h4, h5, h6, li, p, pre, tr",
    )
    ? `\n${text}\n`
    : text;
}

export function readQuoteText(range: Range, text: string): string {
  const startMath = closestMath(range.startContainer);
  const endMath = closestMath(range.endContainer);
  const ancestor = range.commonAncestorContainer;
  if (!startMath && !endMath) {
    const containsMath =
      ancestor instanceof Element &&
      Array.from(ancestor.querySelectorAll(MATH_SELECTOR)).some((element) => {
        return (
          mathSource(element) !== undefined && range.intersectsNode(element)
        );
      });
    if (!containsMath) {
      return text;
    }
  }

  // A selection inside a fraction or subscript quotes the whole formula.
  const expanded = range.cloneRange();
  if (startMath) {
    expanded.setStartBefore(startMath);
  }
  if (endMath) {
    expanded.setEndAfter(endMath);
  }
  return quotedNodeText(expanded.commonAncestorContainer, expanded).trim();
}
