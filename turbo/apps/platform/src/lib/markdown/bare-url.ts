import type { MarkedExtension, Token, Tokens } from "marked";

interface BareUrlMatch {
  readonly raw: string;
  readonly text: string;
  readonly href: string;
}

interface BareUrlMatchOptions {
  readonly keepTrailingUnderscore?: (candidate: string) => boolean;
}

const BARE_URL_EXTENSION = "okou-bare-url";
const BARE_URL_PREFIX = /^(?:[hH][tT][tT][pP][sS]?|[fF][tT][pP]):\/\/|^www\./u;
const BARE_URL_START = /(?:[hH][tT][tT][pP][sS]?|[fF][tT][pP]):\/\/|www\./u;
const CJK_LETTER =
  /^[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Hangul}]$/u;
const URI_STRUCTURAL_DELIMITER = /^[/?=&#+:([{_-]$/u;
const TYPOGRAPHIC_DELIMITER =
  /^[\p{Pd}\p{Pe}\p{Pf}\p{Pi}\p{Po}\p{Ps}\p{Sm}\p{So}]$/u;
const EMBEDDING_DELIMITER = /^[-./\\_*;~=&%+@#?[\]]$/u;
const PRECEDING_GRAPHEME_BASE = /([\s\S])[\p{M}\p{Sk}]*$/u;
const TRAILING_EMOJI_SEQUENCE =
  /(?:[#*0-9]\uFE0F?\u20E3|\u{1F3F4}[\u{E0061}-\u{E007A}]+\u{E007F})$/u;
const EXCLUDED_BODY_DELIMITERS: ReadonlySet<string> = new Set(
  "<>\"'`（）【】《》「」『』〈〉〔〕［］｛｝“”‘’，。；：！？、…—",
);
const TRAILING_HTML_ENTITY = /&[A-Za-z0-9]+;$/u;
const TRAILING_PUNCTUATION = /[?!.,:;*_~]$/u;
const WWW_DOMAIN_LABEL = /^[A-Za-z0-9_](?:[A-Za-z0-9_-]*[A-Za-z0-9_])?$/u;
const HOSTNAME_LABEL = /^[a-z0-9_](?:[a-z0-9_-]*[a-z0-9_])?$/u;
const HOSTNAME_FINAL_LABEL = /^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$/u;
const PORT_SUFFIX = /^\d+$/u;

function hasBareUrlLeadingBoundary(prefix: string): boolean {
  if (prefix === "" || TRAILING_EMOJI_SEQUENCE.test(prefix)) {
    return true;
  }
  const previousCodePoint = PRECEDING_GRAPHEME_BASE.exec(prefix)?.[1] ?? "";
  if (
    previousCodePoint === "" ||
    /\s/u.test(previousCodePoint) ||
    CJK_LETTER.test(previousCodePoint)
  ) {
    return true;
  }
  return (
    TYPOGRAPHIC_DELIMITER.test(previousCodePoint) &&
    !EMBEDDING_DELIMITER.test(previousCodePoint)
  );
}

function plainTokenText(token: Token): string {
  if (token.type === "br") {
    return "\n";
  }
  if (token.type === "text" || token.type === "html") {
    return token.raw;
  }
  if (token.type === "escape") {
    return token.text;
  }
  if (
    (token.type === "strong" || token.type === "em" || token.type === "del") &&
    "tokens" in token &&
    Array.isArray(token.tokens)
  ) {
    return token.tokens.map(plainTokenText).join("");
  }
  return "a";
}

function precedingTokenText(tokens: readonly Token[]): string {
  const last = tokens.at(-1);
  return last ? plainTokenText(last) : "";
}

function isExcludedBodyCharacter(
  character: string,
  codePoint: number,
): boolean {
  return (
    codePoint <= 0x1f ||
    codePoint === 0x7f ||
    /\s/u.test(character) ||
    EXCLUDED_BODY_DELIMITERS.has(character)
  );
}

function shouldStopBeforeCjkLetter(
  previous: string,
  sawNonAscii: boolean,
): boolean {
  // Stop before CJK prose immediately after emphasis/strikethrough marks,
  // or glued directly onto an ASCII URL tail without a structural delimiter.
  return (
    previous === "*" ||
    previous === "~" ||
    (!sawNonAscii && !URI_STRUCTURAL_DELIMITER.test(previous))
  );
}

const MATCHING_OPEN_BRACKET: ReadonlyMap<string, string> = new Map([
  [")", "("],
  ["]", "["],
  ["}", "{"],
]);

function scanBareUrlBody(source: string, prefixLength: number): string {
  const bracketDepth = new Map<string, number>([
    ["(", 0],
    ["[", 0],
    ["{", 0],
  ]);
  let sawNonAscii = false;
  let previous = source[prefixLength - 1] ?? "";
  let end = prefixLength;

  for (const character of source.slice(prefixLength)) {
    const codePoint = character.codePointAt(0) ?? 0;
    if (isExcludedBodyCharacter(character, codePoint)) {
      break;
    }
    const openDepth = bracketDepth.get(character);
    if (openDepth !== undefined) {
      bracketDepth.set(character, openDepth + 1);
    } else {
      const opener = MATCHING_OPEN_BRACKET.get(character);
      if (opener !== undefined) {
        const depth = bracketDepth.get(opener) ?? 0;
        if (depth === 0) {
          break;
        }
        bracketDepth.set(opener, depth - 1);
      } else if (codePoint > 0x7f) {
        if (
          CJK_LETTER.test(character) &&
          shouldStopBeforeCjkLetter(previous, sawNonAscii)
        ) {
          break;
        }
        sawNonAscii = true;
      }
    }

    previous = character;
    end += character.length;
  }

  return source.slice(0, end);
}

function trimTrailingPunctuation(
  candidate: string,
  options?: BareUrlMatchOptions,
): string {
  let trimmed = candidate;
  let previous = "";
  while (trimmed !== previous) {
    previous = trimmed;
    const entity = TRAILING_HTML_ENTITY.exec(trimmed);
    if (entity) {
      trimmed = trimmed.slice(0, trimmed.length - entity[0].length);
      continue;
    }
    if (TRAILING_PUNCTUATION.test(trimmed)) {
      if (
        trimmed.endsWith("_") &&
        options?.keepTrailingUnderscore?.(trimmed) === true
      ) {
        break;
      }
      trimmed = trimmed.slice(0, -1);
    }
  }
  return trimmed;
}

function isValidUrlHostname(hostname: string): boolean {
  if (hostname.startsWith("[") && hostname.endsWith("]")) {
    return true;
  }
  const normalized = hostname.endsWith(".") ? hostname.slice(0, -1) : hostname;
  if (normalized === "") {
    return false;
  }
  const labels = normalized.split(".");
  const lastLabel = labels.at(-1);
  return (
    lastLabel !== undefined &&
    HOSTNAME_FINAL_LABEL.test(lastLabel) &&
    labels.every((label) => {
      return HOSTNAME_LABEL.test(label);
    })
  );
}

function hasValidWwwAuthority(candidate: string): boolean {
  const authorityEnd = candidate.search(/[/?#]/u);
  const authority =
    authorityEnd === -1 ? candidate : candidate.slice(0, authorityEnd);
  if (authority.includes("@")) {
    return false;
  }
  const colonIndex = authority.indexOf(":");
  if (colonIndex !== -1 && !PORT_SUFFIX.test(authority.slice(colonIndex + 1))) {
    return false;
  }
  const host = colonIndex === -1 ? authority : authority.slice(0, colonIndex);
  const labels = host.split(".");
  if (
    labels.length < 3 ||
    labels.slice(-2).some((label) => {
      return label.includes("_");
    }) ||
    !labels.every((label) => {
      return WWW_DOMAIN_LABEL.test(label);
    })
  ) {
    return false;
  }
  return URL.canParse(`http://${candidate}`);
}

function hasValidSchemeAuthority(
  candidate: string,
  prefixLength: number,
): boolean {
  const remainder = candidate.slice(prefixLength);
  const authorityEnd = remainder.search(/[/?#]/u);
  const authority =
    authorityEnd === -1 ? remainder : remainder.slice(0, authorityEnd);
  if (authority === "" || !URL.canParse(candidate)) {
    return false;
  }
  return isValidUrlHostname(new URL(candidate).hostname);
}

/**
 * Matches a bare `http://`, `https://`, `ftp://`, or `www.` URL at the start
 * of `source`, stopping before CJK/fullwidth delimiters, backticks, quotes,
 * unmatched brackets, trailing punctuation, and glued CJK prose tails.
 */
export function matchBareUrl(
  source: string,
  prefix: string,
  options?: BareUrlMatchOptions,
): BareUrlMatch | undefined {
  const prefixMatch = BARE_URL_PREFIX.exec(source);
  if (!prefixMatch || !hasBareUrlLeadingBoundary(prefix)) {
    return undefined;
  }
  const scanned = scanBareUrlBody(source, prefixMatch[0].length);
  const text = trimTrailingPunctuation(scanned, options);
  if (text.length <= prefixMatch[0].length) {
    return undefined;
  }
  const isWww = prefixMatch[0] === "www.";
  const valid = isWww
    ? hasValidWwwAuthority(text)
    : hasValidSchemeAuthority(text, prefixMatch[0].length);
  if (!valid) {
    return undefined;
  }
  return {
    raw: text,
    text,
    href: isWww ? `http://${text}` : text,
  };
}

/**
 * Replaces Marked's greedy GFM bare-URL autolink rule with boundary-aware
 * matching while keeping email autolinks delegated to Marked's default rule.
 */
export function createBareUrlExtension(
  options?: BareUrlMatchOptions,
): MarkedExtension {
  return {
    tokenizer: {
      url(source) {
        if (BARE_URL_PREFIX.test(source)) {
          return undefined;
        }
        return false;
      },
    },
    extensions: [
      {
        name: BARE_URL_EXTENSION,
        level: "inline",
        start(source) {
          return source.search(BARE_URL_START);
        },
        tokenizer(source, tokens): Tokens.Link | undefined {
          if (
            !this.lexer.options.gfm ||
            this.lexer.state.inLink ||
            this.lexer.state.inRawBlock
          ) {
            return undefined;
          }
          const matched = matchBareUrl(
            source,
            precedingTokenText(tokens),
            options,
          );
          if (!matched) {
            return undefined;
          }
          return {
            type: "link",
            raw: matched.raw,
            text: matched.text,
            href: matched.href,
            tokens: [
              {
                type: "text",
                raw: matched.text,
                text: matched.text,
              },
            ],
          };
        },
      },
    ],
  };
}
