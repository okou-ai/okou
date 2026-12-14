export const MAX_ARTIFACT_TEXT_BYTES = 4 * 1024 * 1024;
export const MAX_ARTIFACT_TOTAL_TEXT_BYTES = 32 * 1024 * 1024;

export function artifactTextContentType(contentType: string): boolean {
  return /^(?:text\/(?:html|css)|(?:application|text)\/(?:javascript|json))(?:;|$)/u.test(
    contentType,
  );
}

// A following path, query or fragment disambiguates punctuation in a URL
// segment. The slash in a self-closing HTML tag is outside the attribute.
function urlContinues(content: string, index: number) {
  return /^[\p{L}\p{N}._~%+-]*'?(?:\/(?!>)|[?#&])/u.test(content.slice(index));
}

// A quote or unmatched closer can be part of a URL. Check the surrounding
// text before treating it as the end of a quoted attribute or link.
function endsUrl(
  content: string,
  index: number,
  before: string,
  parentheses: number,
) {
  const char = content[index];
  if (char === "\\") {
    // An escaped delimiter is literal in a Markdown destination.
    return false;
  }
  if (char === "'") {
    // Allow files('name',2), apostrophes and queries such as ?name='v2'&doc=...
    return (
      before === "'" && parentheses === 0 && !urlContinues(content, index + 1)
    );
  }
  if ((char === ")" && before !== "(") || (char === "]" && before !== "[")) {
    // The next Unicode code point can span two UTF-16 code units.
    const next = content.slice(index + 1, index + 3);
    return !/^[\p{L}\p{N}/?#&=_%+-]/u.test(next);
  }
  return true;
}

// Check the destination after a balanced [label]. A question mark following
// a link with an explicit target belongs to the surrounding sentence.
function hasLinkDestination(content: string, index: number) {
  if (content[index] !== "(") {
    return false;
  }
  const target = index + 1;
  if (/^(?:\/|<|https?:\/\/)/iu.test(content.slice(target))) {
    return true;
  }

  // A relative destination can be a URL segment such as files[1](v2)-draft/.
  // Inspect at most one destination. Stop at the next '[' so lookaheads
  // cannot repeatedly scan the same suffix.
  const delimiters = /[\s[()]/gu;
  delimiters.lastIndex = target;
  let depth = 1;
  for (const match of content.matchAll(delimiters)) {
    if (match[0] === "(") {
      depth++;
    } else if (match[0] === ")") {
      depth--;
      if (depth === 0) {
        return !urlContinues(content, match.index + 1);
      }
    } else {
      break;
    }
  }
  return true;
}

// Keep paired delimiters inside a URL (including IPv6 hosts), but leave
// surrounding Markdown, CSS url() and quoted attributes outside the match.
function referenceEnd(
  content: string,
  start: number,
  afterPrefix: number,
  scan: { labelEnd: number },
) {
  const before = content.charAt(start - 1);
  const bare = start >= scan.labelEnd && !/[('"`<]/u.test(before);
  const local = content[start] === "/";
  const delimiters = local
    ? /[\s<>"'`)[\]]/gu
    : /\\[\\()[\]']|[\s<>"'`()[\]]/gu;
  delimiters.lastIndex = afterPrefix;
  let parentheses = 0;
  let brackets = 0;
  let labelStart: number | undefined;
  for (const match of content.matchAll(delimiters)) {
    const char = match[0];
    if (char === "[") {
      if (bare && brackets === 0 && parentheses === 0) {
        labelStart = match.index;
      }
      brackets++;
    } else if (char === "]" && brackets > 0) {
      brackets--;
      if (brackets === 0 && labelStart !== undefined) {
        if (hasLinkDestination(content, match.index + 1)) {
          // Links cannot nest. Still discover URLs in this label (e.g. an
          // image source), but don't parse the same span as more link labels.
          scan.labelEnd = match.index + 1;
          return labelStart;
        }
        labelStart = undefined;
      }
    } else if (char === "(") {
      parentheses++;
    } else if (char === ")" && parentheses > 0) {
      parentheses--;
    } else if (local || endsUrl(content, match.index, before, parentheses)) {
      // Whitespace can end a URL halfway through an adjacent [multiword label].
      if (
        labelStart !== undefined &&
        /^[^[\]\r\n]*\]\(/u.test(content.slice(match.index))
      ) {
        scan.labelEnd = match.index;
        return labelStart;
      }
      return match.index;
    }
  }
  return content.length;
}

function* referenceMatches(content: string) {
  const scan = { labelEnd: 0 };
  const pattern = /[Hh][Tt][Tt][Pp][Ss]?:\/\/|\/(?:artifacts|api)\//gu;
  for (let hit = pattern.exec(content); hit; hit = pattern.exec(content)) {
    let end = referenceEnd(content, hit.index, pattern.lastIndex, scan);
    if (end === pattern.lastIndex) {
      continue;
    }
    pattern.lastIndex = end;
    while (/[.,;!]/u.test(content.charAt(end - 1))) {
      end--;
    }
    yield { index: hit.index, value: content.slice(hit.index, end) };
  }
}

export function artifactTextReferences(content: string): string[] {
  const references = new Set<string>();
  for (const { value } of referenceMatches(content)) {
    references.add(value);
  }
  return [...references];
}

export function replaceArtifactTextReferences(
  content: string,
  replacements: ReadonlyMap<string, string>,
): string {
  let result = "";
  let offset = 0;
  for (const { index, value } of referenceMatches(content)) {
    result += content.slice(offset, index) + (replacements.get(value) ?? value);
    offset = index + value.length;
  }
  return result + content.slice(offset);
}
