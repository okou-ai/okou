import type { SharedThreadCard } from "@okouai/api-contracts/contracts/shared-thread-visibility";
import {
  chatOptionsSpecSchema,
  type ChatOptionsSpec,
} from "@okouai/api-contracts/validators/chat-options";
import { decodeHTMLStrict } from "entities";
import { Lexer, type Token } from "marked";
import { fromMarkdown } from "mdast-util-from-markdown";

import { safeJsonParse } from "../utils";

// Match Android's read-only preview. Keep labels (including nested emphasis)
// without copying link destinations, image sources or reference definitions.
function visibleText(token: Token): string {
  if (token.type === "br") {
    return "\n";
  }
  if (token.type === "html" && token.block) {
    // Android treats HTML as literal text and still resolves Markdown links inside it.
    return Lexer.lexInline(token.raw).map(visibleText).join("");
  }
  if (token.type === "list") {
    return token.items.map(visibleText).join(" ");
  }
  if (token.type === "table") {
    return [token.header, ...token.rows]
      .flat()
      .map((cell) => {
        return cell.tokens.map(visibleText).join("");
      })
      .join(" ");
  }
  if ("tokens" in token && token.tokens) {
    const parts = token.tokens.map(visibleText);
    // List items and quotes contain blocks. Inline formatting can split a word.
    return token.type === "list_item" || token.type === "blockquote"
      ? parts.filter(Boolean).join(" ")
      : parts.join("");
  }
  const text =
    "text" in token && typeof token.text === "string" ? token.text : "";
  if (token.type !== "text" && token.type !== "html") {
    return text;
  }
  // Only soft breaks remain in prose. Hard breaks and code have their own tokens.
  const literal =
    token.type === "text"
      ? decodeHTMLStrict(text.replaceAll(/ ?\n[ \t]*/gu, " "))
      : text;
  return literal.replaceAll(/\{\{([^{}\r\n]+)\}\}/gu, (match, name: string) => {
    return name.trim().length > 0 ? name : match;
  });
}

interface OptionsFence {
  readonly startLine: number;
  readonly endLine: number;
  readonly spec: ChatOptionsSpec;
}

const opening = /^ {0,3}(`{3,}|~{3,})/u;
const closing = /^ {0,3}(`{3,}|~{3,})[ \t]*(?:\r\n?|\n)?$/u;

// Scan the original lines independently. A Markdown parser can absorb a whole
// valid card into HTML, even if it finds the expected number of other cards.
function optionsFences(lines: readonly string[]) {
  const fences = new Map<number, OptionsFence>();
  let open: { line: number; marker: string } | undefined;
  for (const [line, text] of lines.entries()) {
    const match = opening.exec(text);
    if (!match?.[1]) {
      continue;
    }
    if (open && closing.exec(text)?.[1]?.startsWith(open.marker)) {
      const json = lines.slice(open.line + 1, line).join("");
      const spec = chatOptionsSpecSchema.safeParse(safeJsonParse(json)).data;
      if (spec) {
        fences.set(open.line, { startLine: open.line, endLine: line, spec });
      }
    }
    // A physical line starting with a fence marker cannot occur in valid JSON.
    // CommonMark unescapes punctuation and entities. Java trims control
    // characters in the info string before Kotlin trims Unicode whitespace.
    const info = decodeHTMLStrict(
      text.slice(match[0].length).replaceAll(String.raw`\-`, "-"),
    );
    open = /^[\s\p{Cc}]*okou-options[\s\p{Cc}]*$/u.test(info)
      ? { line, marker: match[1] }
      : undefined;
  }
  return fences;
}

// Only top-level code can be a card. A list item can also contain a
// literal fence indented by fewer than four spaces in the original source.
function* codeBlocks(source: string) {
  // Match Android's ConversationLineBreakBlockFactory only in the parser input.
  const markdown = source.replaceAll(
    /^ {0,3}<br[ \t]*\/?>[ \t]*$/gimu,
    "break",
  );
  for (const block of fromMarkdown(markdown).children) {
    if (block.type === "code") {
      yield { code: block, topLevel: true };
    }
    if (block.type !== "list") {
      continue;
    }
    for (const item of block.children) {
      for (const child of item.children) {
        if (child.type === "code") {
          yield { code: child, topLevel: false };
        }
      }
    }
  }
}

function sourceCards(source: string, lines: readonly string[]) {
  const pending = optionsFences(lines);
  const cards: OptionsFence[] = [];
  if (!pending.size) {
    return cards;
  }
  for (const { code, topLevel } of codeBlocks(source)) {
    if (!code.position) {
      continue;
    }
    const start = code.position.start.line - 1;
    const end = code.position.end.line - 1;
    const fence = pending.get(start);
    if (fence) {
      // Android includes the final newline in the 64 KiB card limit.
      if (
        fence.endLine !== end ||
        code.value.replaceAll(/\r\n?/gu, "\n").length >= 64 * 1024
      ) {
        return null;
      }
      pending.delete(start);
      if (topLevel) {
        cards.push(fence);
      }
      continue;
    }
    // A literal example must be wholly inside a closed outer fence.
    const marker = opening.exec(lines[start] ?? "")?.[1];
    if (marker && closing.exec(lines[end] ?? "")?.[1]?.startsWith(marker)) {
      for (let line = start + 1; line < end; line++) {
        const nested = pending.get(line);
        if (nested && nested.endLine < end) {
          pending.delete(line);
        }
      }
    }
  }
  return pending.size ? null : cards;
}

function selectedText(spec: ChatOptionsSpec, optionId: string): string | null {
  const option = spec.options.find((item) => {
    return item.id === optionId;
  });
  if (!option) {
    return null;
  }
  const preview = Lexer.lex(option.preview)
    .map(visibleText)
    .filter(Boolean)
    .join("\n\n");
  return [
    spec.title,
    ...(spec.options.length > 1 ? [option.label] : []),
    preview,
    ...(spec.note ? [spec.note] : []),
  ].join("\n");
}

/** Require a matching source span for every card before publishing anything. */
export function projectSharedOptions(
  source: string,
  cards: readonly SharedThreadCard[] | undefined,
): string | null {
  if (!source.includes("options") && !source.includes("&#")) {
    return cards?.length ? null : source;
  }
  // Keep original line endings, including those inside literal examples.
  const lines = source.split(/(?<=\n)|(?<=\r)(?!\n)/u);
  const fences = sourceCards(source, lines);
  if (!fences || (cards && cards.length !== fences.length)) {
    return null;
  }
  const parts: string[] = [];
  let cursor = 0;
  for (const [index, { startLine, endLine, spec }] of fences.entries()) {
    const card = cards?.[index];
    if (cards && card?.startLine !== startLine) {
      return null;
    }
    parts.push(lines.slice(cursor, startLine).join(""));
    cursor = endLine + 1;
    // ID-only callers have no local selection. Never guess what was visible.
    if (card && card.optionId !== null) {
      const text = selectedText(spec, card.optionId);
      if (text === null) {
        return null;
      }
      parts.push(text, lines[endLine]?.match(/(?:\r\n?|\n)$/u)?.[0] ?? "");
    }
  }
  return cursor === 0 ? source : parts.join("") + lines.slice(cursor).join("");
}
