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
// Mirrors Marked's GFM email autolink rule so addresses starting with `www.`
// (e.g. `www.support@example.com`) stay intact instead of splitting into
// literal `w` plus `mailto:ww....`.
const GFM_EMAIL_AUTOLINK =
  /^[A-Za-z0-9._+-]+@[a-zA-Z0-9-_]+(?:\.[a-zA-Z0-9-_]*[a-zA-Z0-9])+(?![-_])/u;
const CJK_LETTER =
  /^[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Hangul}]$/u;
const URI_STRUCTURAL_DELIMITER = /^[/?=&#+:([{_-]$/u;
const TYPOGRAPHIC_DELIMITER =
  /^[\p{Pd}\p{Pe}\p{Pf}\p{Pi}\p{Po}\p{Ps}\p{Sm}\p{So}]$/u;
const EMBEDDING_DELIMITER = /^[-./\\_*;~=&%+@#?[\]]$/u;
const COMBINING_OR_MODIFIER = /^[\p{M}\p{Sk}]$/u;
const TRAILING_EMOJI_SEQUENCE =
  /(?:[#*0-9]\uFE0F?\u20E3|\u{1F3F4}[\u{E0061}-\u{E007A}]+\u{E007F})$/u;
const EXCLUDED_BODY_DELIMITERS: ReadonlySet<string> = new Set(
  "<>\"'`\\。、…—•",
);
// Exclude non-ASCII brackets/quotes (`【】《》「」『』〈〉〔〕（）［］｛｝“”‘’«»‹›„`),
// Unicode symbols/emoji, arrows, zero-width separators, and fullwidth/halfwidth
// CJK punctuation (including `，；：！？～`).
const EXCLUDED_BODY_SYMBOL =
  /[\p{Pe}\p{Pf}\p{Pi}\p{Ps}\p{So}\u200B\u2060\u2190-\u21FF\uFEFF\uFF01-\uFF0F\uFF1A-\uFF20\uFF3B-\uFF40\uFF5B-\uFF64]/u;
const MAX_HTML_ENTITY_LENGTH = 64;
const TRAILING_HTML_ENTITY =
  /&(?:#(?:\d{1,7}|[xX][0-9a-fA-F]{1,6})|[A-Za-z0-9]{1,62});$/u;
const TRAILING_PUNCTUATION: ReadonlySet<string> = new Set("?!.,:;*_~");
const AUTHORITY_TRAILING_PUNCTUATION: ReadonlySet<string> = new Set(
  "?!.,:;*_~+-",
);
const AUTHORITY_IDN_LABEL_CHAR = /^[\p{L}\p{N}-]$/u;
const AUTHORITY_LABEL_START = /^[\p{L}\p{N}]$/u;
const MAX_BRACKET_DEPTH = 32;
const WWW_DOMAIN_LABEL = /^[A-Za-z0-9_](?:[A-Za-z0-9_-]*[A-Za-z0-9_])?$/u;
const HOSTNAME_LABEL = /^[a-z0-9_](?:[a-z0-9_-]*[a-z0-9_])?$/u;
const HOSTNAME_FINAL_LABEL = /^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$/u;
const PORT_SUFFIX = /^\d+$/u;

function hasTrailingEmojiSequence(prefix: string): boolean {
  return (
    (prefix.endsWith("\u20E3") || prefix.endsWith("\u{E007F}")) &&
    TRAILING_EMOJI_SEQUENCE.test(prefix)
  );
}

function precedingGraphemeBase(prefix: string): string {
  // Walk backwards from the end so long runs of combining marks stay linear
  // instead of triggering regex backtracking across the full prefix.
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
  if (prefix === "" || hasTrailingEmojiSequence(prefix)) {
    return true;
  }
  const previousCodePoint = precedingGraphemeBase(prefix);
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
  nextCharacter: string | undefined,
): boolean {
  return (
    codePoint <= 0x1f ||
    codePoint === 0x7f ||
    /\s/u.test(character) ||
    EXCLUDED_BODY_DELIMITERS.has(character) ||
    (codePoint > 0x7f && EXCLUDED_BODY_SYMBOL.test(character)) ||
    // Stop before Markdown footnote references like `https://example.com/doc[^1]`.
    (character === "[" && nextCharacter === "^")
  );
}

function hasContinuingAuthorityDot(source: string, offset: number): boolean {
  let index = offset;
  let sawLabelChar = false;
  while (index < source.length) {
    const codePoint = source.codePointAt(index);
    if (codePoint === undefined) {
      return false;
    }
    const character = String.fromCodePoint(codePoint);
    if (character === ".") {
      if (!sawLabelChar) {
        return false;
      }
      const nextCodePoint = source.codePointAt(index + 1);
      return (
        nextCodePoint !== undefined &&
        AUTHORITY_LABEL_START.test(String.fromCodePoint(nextCodePoint))
      );
    }
    if (!AUTHORITY_IDN_LABEL_CHAR.test(character)) {
      return false;
    }
    sawLabelChar = true;
    index += character.length;
  }
  return false;
}

interface BodyScanState {
  inAuthority: boolean;
  sawNonAscii: boolean;
  previousAuthorityLabelSawNonAscii: boolean;
  previous: string;
  end: number;
}

function shouldStopBeforeAuthorityCjkLetter(
  source: string,
  state: Readonly<BodyScanState>,
  isWww: boolean,
): boolean {
  if (isWww) {
    return true;
  }
  if (state.previous === "/" || state.previous === "@") {
    return false;
  }
  if (state.previous === ".") {
    return (
      !state.previousAuthorityLabelSawNonAscii &&
      !hasContinuingAuthorityDot(source, state.end)
    );
  }
  return !(state.sawNonAscii && AUTHORITY_IDN_LABEL_CHAR.test(state.previous));
}

function shouldStopBeforePathCjkLetter(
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

function advanceScanCharacterState(
  source: string,
  character: string,
  codePoint: number,
  isWww: boolean,
  state: BodyScanState,
): boolean {
  if (codePoint > 0x7f) {
    if (
      CJK_LETTER.test(character) &&
      (state.inAuthority
        ? shouldStopBeforeAuthorityCjkLetter(source, state, isWww)
        : shouldStopBeforePathCjkLetter(state.previous, state.sawNonAscii))
    ) {
      return false;
    }
    if (state.inAuthority && !AUTHORITY_IDN_LABEL_CHAR.test(character)) {
      state.previousAuthorityLabelSawNonAscii = false;
      state.sawNonAscii = false;
    } else {
      state.sawNonAscii = true;
    }
    return true;
  }
  if (!state.inAuthority) {
    return true;
  }
  if (character === ".") {
    state.previousAuthorityLabelSawNonAscii = state.sawNonAscii;
    state.sawNonAscii = false;
  } else if (!AUTHORITY_IDN_LABEL_CHAR.test(character)) {
    state.previousAuthorityLabelSawNonAscii = false;
    state.sawNonAscii = false;
  }
  return true;
}

interface OpenBracket {
  readonly opener: string;
  readonly offset: number;
}

const OPEN_BRACKETS: ReadonlySet<string> = new Set(["(", "[", "{"]);
const MATCHING_OPEN_BRACKET: ReadonlyMap<string, string> = new Map([
  [")", "("],
  ["]", "["],
  ["}", "{"],
]);

function isDisallowedAuthorityBracket(
  character: string,
  isWww: boolean,
  end: number,
  prefixLength: number,
  previous: string,
): boolean {
  if (character === "(" || character === "{") {
    return true;
  }
  return (
    character === "[" && (isWww || (end !== prefixLength && previous !== "@"))
  );
}

function updateOpenBrackets(
  character: string,
  offset: number,
  openBrackets: OpenBracket[],
): boolean {
  if (OPEN_BRACKETS.has(character)) {
    if (openBrackets.length >= MAX_BRACKET_DEPTH) {
      return false;
    }
    openBrackets.push({ opener: character, offset });
    return true;
  }
  const expectedOpener = MATCHING_OPEN_BRACKET.get(character);
  if (expectedOpener === undefined) {
    return true;
  }
  if (openBrackets.at(-1)?.opener !== expectedOpener) {
    return false;
  }
  openBrackets.pop();
  return true;
}

function isAuthorityTerminator(character: string): boolean {
  return character === "/" || character === "?" || character === "#";
}

function scanBareUrlBody(
  source: string,
  prefixLength: number,
  isWww: boolean,
): string {
  const openBrackets: OpenBracket[] = [];
  const state: BodyScanState = {
    inAuthority: true,
    sawNonAscii: false,
    previousAuthorityLabelSawNonAscii: false,
    previous: source[prefixLength - 1] ?? "",
    end: prefixLength,
  };

  for (const character of source.slice(prefixLength)) {
    const codePoint = character.codePointAt(0) ?? 0;
    if (isExcludedBodyCharacter(character, codePoint, source[state.end + 1])) {
      break;
    }
    if (state.inAuthority && isAuthorityTerminator(character)) {
      state.inAuthority = false;
      state.sawNonAscii = false;
      state.previousAuthorityLabelSawNonAscii = false;
      if (
        openBrackets.length > 0 ||
        !hasValidAuthority(source.slice(0, state.end), prefixLength, isWww)
      ) {
        break;
      }
    }
    if (
      state.inAuthority &&
      isDisallowedAuthorityBracket(
        character,
        isWww,
        state.end,
        prefixLength,
        state.previous,
      )
    ) {
      break;
    }
    if (
      !updateOpenBrackets(character, state.end, openBrackets) ||
      !advanceScanCharacterState(source, character, codePoint, isWww, state)
    ) {
      break;
    }

    state.previous = character;
    state.end += character.length;
  }

  return source.slice(0, openBrackets[0]?.offset ?? state.end);
}

function trimTrailingPunctuation(
  candidate: string,
  prefixLength: number,
  options?: BareUrlMatchOptions,
): string {
  const authorityOnly = !/[/?#]/u.test(candidate.slice(prefixLength));
  const trailingPunctuation = authorityOnly
    ? AUTHORITY_TRAILING_PUNCTUATION
    : TRAILING_PUNCTUATION;
  let end = candidate.length;
  while (end > 0) {
    const lastCharacter = candidate[end - 1] ?? "";
    if (lastCharacter === ";") {
      const tailStart = Math.max(0, end - MAX_HTML_ENTITY_LENGTH);
      const entityMatch = TRAILING_HTML_ENTITY.exec(
        candidate.slice(tailStart, end),
      );
      if (entityMatch) {
        end = tailStart + entityMatch.index;
        continue;
      }
    }
    if (!trailingPunctuation.has(lastCharacter)) {
      break;
    }
    if (
      lastCharacter === "_" &&
      options?.keepTrailingUnderscore?.(candidate.slice(0, end)) === true
    ) {
      break;
    }
    end -= 1;
  }
  return candidate.slice(0, end);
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

function hasValidAuthority(
  candidate: string,
  prefixLength: number,
  isWww: boolean,
): boolean {
  return isWww
    ? hasValidWwwAuthority(candidate)
    : hasValidSchemeAuthority(candidate, prefixLength);
}

/**
 * Matches a bare `http://`, `https://`, `ftp://`, or `www.` URL at the start
 * of `source`, stopping before CJK/fullwidth delimiters, symbols, backslashes,
 * backticks, quotes, unmatched brackets, trailing punctuation, and glued CJK
 * prose tails.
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
  const scanned = scanBareUrlBody(source, prefixMatch[0].length, isWww);
  const text = trimTrailingPunctuation(scanned, prefixMatch[0].length, options);
  if (
    text.length <= prefixMatch[0].length ||
    !hasValidAuthority(text, prefixMatch[0].length, isWww)
  ) {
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
