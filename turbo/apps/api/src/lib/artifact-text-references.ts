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
  const delimiter = /[\s<>"'`()[\]]/gu;
  delimiter.lastIndex = afterScheme;
  let parentheses = 0;
  let brackets = 0;
  for (
    let match = delimiter.exec(content);
    match;
    match = delimiter.exec(content)
  ) {
    const char = match[0];
    if (char === "(") {
      parentheses++;
    } else if (char === "[") {
      brackets++;
    } else if (char === ")" && parentheses > 0) {
      parentheses--;
    } else if (char === "]" && brackets > 0) {
      brackets--;
    } else if (
      (char === "'" || (char === ")" && content[start - 1] !== "(")) &&
      /[\p{L}\p{N}/]/u.test(content.charAt(delimiter.lastIndex))
    ) {
      // Apostrophes and even an unmatched ')' can be part of a path segment.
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
  for (
    let match = pattern.exec(content);
    match;
    match = pattern.exec(content)
  ) {
    if (!match[0].startsWith("/")) {
      const end = absoluteUrlEnd(content, match.index, pattern.lastIndex);
      if (end === pattern.lastIndex) {
        continue;
      }
      pattern.lastIndex = end;
    }
    let end = pattern.lastIndex;
    while (/[.,;!]/u.test(content.charAt(end - 1))) {
      end--;
    }
    yield { index: match.index, value: content.slice(match.index, end) };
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
