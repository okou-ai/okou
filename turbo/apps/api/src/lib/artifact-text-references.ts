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
  return /^[\p{L}\p{N}._~%+-]*(?:\/(?!>)|[?#&])/u.test(content.slice(index));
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
      before === "'" &&
      parentheses === 0 &&
      content[index - 1] !== "=" &&
      !urlContinues(content, index + 1)
    );
  }
  if ((char === ")" && before !== "(") || (char === "]" && before !== "[")) {
    return !/[\p{L}\p{N}/?#&=_%+-]/u.test(content.charAt(index + 1));
  }
  return true;
}

// Following a bare URL, [label](/path) starts a new link even if followed by
// a question mark. A relative destination can also be a URL segment.
function adjacentDestination(content: string, index: number, before: string) {
  if (before === "(" || content[index + 1] !== "(") {
    return undefined;
  }
  return /^(?:\/|https?:\/\/)/iu.test(content.slice(index + 2))
    ? "explicit"
    : "relative";
}

// Keep paired delimiters inside a URL (including IPv6 hosts), but leave
// surrounding Markdown, CSS url() and quoted attributes outside the match.
function absoluteUrlEnd(content: string, start: number, afterScheme: number) {
  const before = content.charAt(start - 1);
  const delimiters = /\\[\\()[\]']|[\s<>"'`()[\]]/gu;
  delimiters.lastIndex = afterScheme;
  let parentheses = 0;
  let brackets = 0;
  let bracketStart = 0;
  let labelStart: number | undefined;
  for (const match of content.matchAll(delimiters)) {
    const char = match[0];
    if (char === "(") {
      parentheses++;
    } else if (char === "[") {
      if (brackets === 0) {
        bracketStart = match.index;
      }
      brackets++;
    } else if (char === ")" && parentheses > 0) {
      parentheses--;
      if (parentheses === 0 && labelStart !== undefined) {
        // A segment such as files[1](v2)-draft/... belongs to the same URL.
        if (!urlContinues(content, match.index + 1)) {
          return labelStart;
        }
        labelStart = undefined;
      }
    } else if (char === "]" && brackets > 0) {
      brackets--;
      const destination = adjacentDestination(content, match.index, before);
      if (brackets !== 0 || !destination) {
        continue;
      }
      // Look ahead at most one destination so nested links cannot rescan
      // the entire suffix.
      if (labelStart !== undefined) {
        return labelStart;
      }
      if (parentheses === 0) {
        if (destination === "explicit") {
          return bracketStart;
        }
        labelStart = bracketStart;
      }
    } else if (endsUrl(content, match.index, before, parentheses)) {
      return labelStart ?? match.index;
    }
  }
  return labelStart ?? content.length;
}

function* referenceMatches(content: string) {
  const pattern =
    /[Hh][Tt][Tt][Pp][Ss]?:\/\/|\/(?:artifacts|api)\/[^\s<>"'`)\]]+/gu;
  for (let hit = pattern.exec(content); hit; hit = pattern.exec(content)) {
    if (!hit[0].startsWith("/")) {
      const end = absoluteUrlEnd(content, hit.index, pattern.lastIndex);
      if (end === pattern.lastIndex) {
        continue;
      }
      pattern.lastIndex = end;
    }
    let end = pattern.lastIndex;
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
