import { chatOptionsSpecSchema } from "@okouai/api-contracts/validators/chat-options";
import { decodeHTMLStrict } from "entities";
import { Lexer, Marked, type Token } from "marked";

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

function readOptionsFence(token: Token) {
  // Only complete top-level fences count. Android includes the final newline
  // in the 64 KiB limit and decodes character references in the info string.
  if (
    token.type !== "code" ||
    typeof token.lang !== "string" ||
    decodeHTMLStrict(token.lang).trim() !== "okou-options" ||
    typeof token.text !== "string" ||
    token.text.length >= 64 * 1024 ||
    !/\n {0,3}(?:`{3,}|~{3,})[ \t]*\n?$/u.test(token.raw)
  ) {
    return null;
  }
  return chatOptionsSpecSchema.safeParse(safeJsonParse(token.text)).data;
}

/** Null rejects an explicit selection that disagrees with the stored reply. */
export function projectSharedOptions(
  source: string,
  optionIds: readonly (string | null)[] | undefined,
): string | null {
  if (!source.includes("options") && !source.includes("&#")) {
    return optionIds?.length ? null : source;
  }
  // Marked normalizes line endings and accepts only spaces after closing
  // fences. CommonMark also accepts tabs. Keep offsets stable so ordinary
  // code (including examples of fences) retains its original whitespace.
  const original = source.replaceAll(/\r\n?/gu, "\n");
  const markdown = original.replaceAll(
    /^ {0,3}(?:`{3,}|~{3,})[ \t]+$/gmu,
    (line) => {
      return line.replaceAll("\t", " ");
    },
  );
  const parser = new Marked({
    tokenizer: {
      html(src) {
        // Match Android's ConversationLineBreakBlockFactory. A standalone
        // break starts a paragraph so an HTML block cannot swallow the next card.
        return /^ {0,3}<br[ \t]*\/?>[ \t]*(?:\n|$)/iu.test(src)
          ? undefined
          : false;
      },
    },
  });
  let offset = 0;
  let index = 0;
  const parts: string[] = [];
  for (const token of parser.lexer(markdown)) {
    const start = offset;
    offset += token.raw.length;
    const spec = readOptionsFence(token);
    if (!spec) {
      parts.push(original.slice(start, offset));
      continue;
    }
    const id = optionIds?.[index];
    index++;
    // Legacy shares have no choice information. Never infer what was visible.
    if (id === null || id === undefined) {
      continue;
    }
    const { title, options, note } = spec;
    const option = options.find((item) => {
      return item.id === id;
    });
    if (!option) {
      return null;
    }
    const preview = Lexer.lex(option.preview)
      .map(visibleText)
      .filter(Boolean)
      .join("\n\n");
    const lines = [
      title,
      ...(options.length > 1 ? [option.label] : []),
      preview,
    ];
    if (note) {
      lines.push(note);
    }
    parts.push(lines.join("\n") + (token.raw.endsWith("\n") ? "\n" : ""));
  }
  if (optionIds && index !== optionIds.length) {
    return null;
  }
  return index === 0 ? source : parts.join("");
}
