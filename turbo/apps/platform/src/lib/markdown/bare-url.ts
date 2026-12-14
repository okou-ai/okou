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
// Mirrors Marked's GFM email autolink rule so `www.` email addresses
// (e.g. `www.support@example.org`) stay intact as a single `mailto:` link.
const GFM_EMAIL_AUTOLINK =
  /^[A-Za-z0-9._+-]+@[a-zA-Z0-9-_]+(?:\.[a-zA-Z0-9-_]*[a-zA-Z0-9])+(?![-_])/u;

// Leading-boundary rules shared with `parse-body-blocks.ts`.
const CJK_LETTER_PATTERN = String.raw`[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Hangul}]`;
const CJK_LETTER =
  /^[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Hangul}]$/u;
const TYPOGRAPHIC_DELIMITER =
  /^[\p{Pd}\p{Pe}\p{Pf}\p{Pi}\p{Po}\p{Ps}\p{Sm}\p{So}]$/u;
const EMBEDDING_DELIMITER = /^[-./\\_*;~=&%+@#?[\]]$/u;
const COMBINING_OR_MODIFIER = /^[\p{M}\p{Sk}]$/u;
const TRAILING_EMOJI_SEQUENCE =
  /(?:[#*0-9]\uFE0F?\u20E3|\u{1F3F4}[\u{E0061}-\u{E007A}]+\u{E007F})$/u;

// Structured authority grammar (`[userinfo@] (IPv6 | domain) [:port]`).
const ASCII_ALPHANUMERIC = /^[A-Za-z0-9]$/u;
const NON_CJK_LABEL_CHAR = String.raw`(?:(?!${CJK_LETTER_PATTERN})[\p{L}\p{N}])`;
const NON_CJK_LABEL_PATTERN = String.raw`${NON_CJK_LABEL_CHAR}+(?:[_-]+${NON_CJK_LABEL_CHAR}+)*`;
const DOMAIN_LABEL_PATTERN = String.raw`(?:${NON_CJK_LABEL_PATTERN}|${CJK_LETTER_PATTERN}(?:[\p{L}\p{N}-]*[\p{L}\p{N}])?)`;
const SCHEME_AUTHORITY_PATTERN = String.raw`(?:[A-Za-z0-9._~!$&'*+,;=:%-]+@)?(\[[0-9a-fA-F:.]+\]|${DOMAIN_LABEL_PATTERN}(?:\.${DOMAIN_LABEL_PATTERN})*)(?::(\d+))?`;
const WWW_AUTHORITY_PATTERN = String.raw`www(?:\.${NON_CJK_LABEL_PATTERN}){2,}(?::(\d+))?`;

// Positive character whitelist for path, query, and fragment: RFC 3986 ASCII
// characters (plus `{}` for balanced braces) and Unicode letters/numbers/marks
// plus common wiki punctuation (`·`, `・`, `–`). Everything else (CJK/fullwidth
// punctuation, quotes, emojis, symbols, backticks, backslashes, whitespace)
// stops the URL automatically.
const PATH_ASCII_CHAR = /^[A-Za-z0-9\-._~:/?#[\]@!$&()*+,;=%{}]$/u;
const PATH_UNICODE_CHAR = /^[\p{L}\p{N}\p{M}·・–]$/u;
const URI_STRUCTURAL_DELIMITER = /^[/?=&#+:([{_-]$/u;
const OPEN_BRACKETS: ReadonlySet<string> = new Set(["(", "[", "{"]);
const MATCHING_OPEN_BRACKET: ReadonlyMap<string, string> = new Map([
  [")", "("],
  ["]", "["],
  ["}", "{"],
]);
const MAX_BRACKET_DEPTH = 32;

// Trailing sentence punctuation and HTML entity trimming.
const TRAILING_PUNCTUATION: ReadonlySet<string> = new Set("?!.,:;*_~");
const MAX_HTML_ENTITY_LENGTH = 64;
const TRAILING_HTML_ENTITY =
  /&(?:#(?:\d{1,7}|[xX][0-9a-fA-F]{1,6})|[A-Za-z0-9]{1,62});$/u;

function precedingGraphemeBase(prefix: string): string {
  let index = prefix.length;
  while (index > 0) {
    const low = prefix.charCodeAt(index - 1);
    const start =
      low >= 0xdc_00 &&
      low <= 0xdf_ff &&
      index >= 2 &&
      prefix.charCodeAt(index - 2) >= 0xd8_00 &&
      prefix.charCodeAt(index - 2) <= 0xdb_ff
        ? index - 2
        : index - 1;
    const character = prefix.slice(start, index);
    if (!COMBINING_OR_MODIFIER.test(character)) {
      return character;
    }
    index = start;
  }
  return prefix === ""
    ? ""
    : prefix.slice(0, (prefix.codePointAt(0) ?? 0) > 0xff_ff ? 2 : 1);
}

/**
 * Checks whether the text immediately before a bare URL forms a valid leading
 * boundary (span start, whitespace, CJK letter, emoji sequence, or non-embedding
 * typographic delimiter).
 */
export function hasBareUrlLeadingBoundary(prefix: string): boolean {
  if (
    prefix === "" ||
    ((prefix.endsWith("\u20E3") || prefix.endsWith("\u{E007F}")) &&
      TRAILING_EMOJI_SEQUENCE.test(prefix))
  ) {
    return true;
  }
  const previous = precedingGraphemeBase(prefix);
  if (previous === "" || /\s/u.test(previous) || CJK_LETTER.test(previous)) {
    return true;
  }
  return (
    TYPOGRAPHIC_DELIMITER.test(previous) && !EMBEDDING_DELIMITER.test(previous)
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

function validateHostEnd(
  host: string,
  end: number,
  port: string | undefined,
  isWww: boolean,
): number | undefined {
  if (isWww) {
    return host
      .split(".")
      .slice(-2)
      .some((label) => {
        return label.includes("_");
      })
      ? undefined
      : end;
  }
  if (host.startsWith("[")) {
    return end;
  }
  const labels = host.split(".");
  const last = labels.at(-1)!;
  const previous = labels.at(-2);
  let resolvedEnd = end;
  // Stop before a `.CJK` prose tail attached to a multi-label non-CJK host
  // (e.g. `example.com.说明`, `münchen.de.说明`) without trimming `.中国` IDNs.
  if (
    port === undefined &&
    labels.length >= 3 &&
    previous !== undefined &&
    !CJK_LETTER.test(String.fromCodePoint(previous.codePointAt(0) ?? 0)) &&
    CJK_LETTER.test(String.fromCodePoint(last.codePointAt(0) ?? 0))
  ) {
    labels.pop();
    resolvedEnd -= last.length + 1;
  }
  return labels.at(-1)!.includes("_") ? undefined : resolvedEnd;
}

function parseAuthorityEnd(
  source: string,
  prefixLength: number,
  isWww: boolean,
): number | undefined {
  const regex = new RegExp(
    isWww ? WWW_AUTHORITY_PATTERN : SCHEME_AUTHORITY_PATTERN,
    "yu",
  );
  regex.lastIndex = isWww ? 0 : prefixLength;
  const match = regex.exec(source);
  if (!match) {
    return undefined;
  }

  const port = isWww ? match[1] : match[2];
  const host = isWww
    ? match[0].slice(0, port ? -(port.length + 1) : undefined)
    : match[1]!;
  const end = validateHostEnd(host, regex.lastIndex, port, isWww);
  if (end === undefined) {
    return undefined;
  }

  const next = source[end] ?? "";
  if (
    (port !== undefined && ASCII_ALPHANUMERIC.test(next)) ||
    (port === undefined &&
      next === ":" &&
      ASCII_ALPHANUMERIC.test(source[end + 1] ?? ""))
  ) {
    return undefined;
  }

  const authority = source.slice(0, end);
  return URL.canParse(isWww ? `http://${authority}` : authority)
    ? end
    : undefined;
}

function isAllowedPathCharacter(
  character: string,
  isAscii: boolean,
  nextCharacter: string | undefined,
): boolean {
  return (
    (isAscii
      ? PATH_ASCII_CHAR.test(character)
      : PATH_UNICODE_CHAR.test(character)) &&
    !(character === "[" && nextCharacter === "^")
  );
}

function updateBrackets(
  character: string,
  offset: number,
  openBrackets: { readonly opener: string; readonly offset: number }[],
): boolean {
  if (OPEN_BRACKETS.has(character)) {
    if (openBrackets.length >= MAX_BRACKET_DEPTH) {
      return false;
    }
    openBrackets.push({ opener: character, offset });
    return true;
  }
  const expected = MATCHING_OPEN_BRACKET.get(character);
  if (expected === undefined) {
    return true;
  }
  if (openBrackets.at(-1)?.opener !== expected) {
    return false;
  }
  openBrackets.pop();
  return true;
}

function scanPathEnd(source: string, start: number): number {
  const first = source[start];
  if (first !== "/" && first !== "?" && first !== "#") {
    return start;
  }
  const openBrackets: { readonly opener: string; readonly offset: number }[] =
    [];
  let sawNonAscii = false;
  let previous = source[start - 1] ?? "";
  let end = start;

  while (end < source.length) {
    const codePoint = source.codePointAt(end)!;
    const character = String.fromCodePoint(codePoint);
    const isAscii = codePoint <= 0x7f;
    if (!isAllowedPathCharacter(character, isAscii, source[end + 1])) {
      break;
    }
    if (
      !isAscii &&
      CJK_LETTER.test(character) &&
      (previous === "*" ||
        previous === "~" ||
        (!sawNonAscii && !URI_STRUCTURAL_DELIMITER.test(previous)))
    ) {
      break;
    }
    if (!updateBrackets(character, end, openBrackets)) {
      break;
    }
    if (!isAscii) {
      sawNonAscii = true;
    }
    previous = character;
    end += character.length;
  }

  return openBrackets[0]?.offset ?? end;
}

function trimTrailing(
  candidate: string,
  minEnd: number,
  options?: BareUrlMatchOptions,
): string {
  let end = candidate.length;
  while (end > minEnd) {
    const last = candidate[end - 1] ?? "";
    if (last === ";") {
      const tailStart = Math.max(minEnd, end - MAX_HTML_ENTITY_LENGTH);
      const entity = TRAILING_HTML_ENTITY.exec(candidate.slice(tailStart, end));
      if (entity) {
        end = tailStart + entity.index;
        continue;
      }
    }
    if (!TRAILING_PUNCTUATION.has(last)) {
      break;
    }
    if (
      last === "_" &&
      options?.keepTrailingUnderscore?.(candidate.slice(0, end)) === true
    ) {
      break;
    }
    end -= 1;
  }
  return candidate.slice(0, end);
}

/**
 * Matches a bare `http://`, `https://`, `ftp://`, or `www.` URL at the start
 * of `source` using a phased whitelist grammar (leading boundary -> authority
 * -> path/query/fragment -> trailing punctuation trim).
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
  const isWww = prefixMatch[0] === "www.";
  if (isWww && GFM_EMAIL_AUTOLINK.test(source)) {
    return undefined;
  }
  const authorityEnd = parseAuthorityEnd(source, prefixMatch[0].length, isWww);
  if (authorityEnd === undefined) {
    return undefined;
  }
  const end = scanPathEnd(source, authorityEnd);
  const text = trimTrailing(source.slice(0, end), authorityEnd, options);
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
        if (!BARE_URL_PREFIX.test(source)) {
          return false;
        }
        if (
          this.lexer.options.gfm &&
          !this.lexer.options.pedantic &&
          !this.lexer.state.inLink &&
          !this.lexer.state.inRawBlock &&
          source.startsWith("www.")
        ) {
          const emailMatch = GFM_EMAIL_AUTOLINK.exec(source);
          if (emailMatch) {
            return {
              type: "link",
              raw: emailMatch[0],
              text: emailMatch[0],
              href: `mailto:${emailMatch[0]}`,
              tokens: [
                {
                  type: "text",
                  raw: emailMatch[0],
                  text: emailMatch[0],
                },
              ],
            };
          }
        }
        return undefined;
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
            this.lexer.options.pedantic ||
            this.lexer.state.inLink ||
            this.lexer.state.inRawBlock
          ) {
            return undefined;
          }
          const lastToken = tokens.at(-1);
          const matched = matchBareUrl(
            source,
            lastToken ? plainTokenText(lastToken) : "",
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
