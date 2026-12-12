export const MAX_ARTIFACT_TEXT_BYTES = 4 * 1024 * 1024;
export const MAX_ARTIFACT_TOTAL_TEXT_BYTES = 32 * 1024 * 1024;

export function artifactTextContentType(contentType: string): boolean {
  return /^(?:text\/(?:html|css)|(?:application|text)\/(?:javascript|json))(?:;|$)/u.test(
    contentType,
  );
}

// Keep paired delimiters inside a URL (including IPv6 hosts), but leave
// surrounding Markdown, CSS url() and quoted attributes outside the match.
function absoluteUrlEnd(content: string, start: number, afterScheme: number) {
  const before = content[start - 1];
  const delimiters = /[\s<>"'`()[\]]/gu;
  delimiters.lastIndex = afterScheme;
  let parentheses = 0;
  let brackets = 0;
  let bracketStart = 0;
  for (const match of content.matchAll(delimiters)) {
    const char = match[0];
    const next = content.charAt(match.index + 1);
    if (char === "(") {
      parentheses++;
    } else if (char === "[") {
      if (brackets === 0) {
        bracketStart = match.index;
      }
      brackets++;
    } else if (char === ")" && parentheses > 0) {
      parentheses--;
    } else if (char === "]" && brackets > 0) {
      brackets--;
      // A bare URL can run directly into the next [label](destination).
      if (brackets === 0 && next === "(" && before !== "(") {
        return bracketStart;
      }
    } else if (
      (char === "'" ||
        (char === ")" && before !== "(") ||
        (char === "]" && before !== "[")) &&
      /[\p{L}\p{N}/?#&=_%+-]/u.test(next)
    ) {
      // These can also occur inside a path or query, e.g. ?name='v2'&doc=...
      continue;
    } else {
      return match.index;
    }
  }
  return content.length;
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
