const ACTIVITY_EXCERPT_LIMIT = 700;

/**
 * Bound a projected string by code points, dropping `U+0000` and unpaired
 * surrogates, while keeping truncation from splitting a surrogate pair.
 */
function boundedText(value: string, limit: number): string {
  return Array.from(value)
    .filter((character) => {
      // `Array.from` yields one non-empty code point per element.
      const code = character.codePointAt(0)!;
      return code !== 0 && (code < 0xd8_00 || code > 0xdf_ff);
    })
    .slice(0, limit)
    .join("");
}

export function activityExcerpt(value: string): string {
  return boundedText(value, ACTIVITY_EXCERPT_LIMIT);
}
function activityPhrase(value: string | null): string | null {
  if (value === null) {
    return null;
  }
  const line = value.trim();
  if (
    !line ||
    Array.from(line).some((character) => {
      return (
        character.charCodeAt(0) < 32 ||
        character === "\u2028" ||
        character === "\u2029"
      );
    }) ||
    /^(?:[#>*-]|\d+[.)]\s|["'`“])|[`*_]|\[[^\]]+\]\(/u.test(line)
  ) {
    return null;
  }
  return [
    ...new Intl.Segmenter(undefined, { granularity: "grapheme" }).segment(line),
  ]
    .slice(0, 60)
    .map((part) => {
      return part.segment;
    })
    .join("")
    .trimEnd();
}

export function activityPhrases(value: string | null): string[] | null {
  if (value === null) {
    return null;
  }
  const lines = value
    .trim()
    .split(/\r?\n/u)
    .filter((line) => {
      return line.trim();
    });
  if (lines.length === 0 || lines.length > 4) {
    return null;
  }
  const phrases = lines.map(activityPhrase);
  if (
    phrases.some((phrase) => {
      return phrase === null;
    })
  ) {
    return null;
  }
  return [
    ...new Set(
      phrases.filter((phrase) => {
        return phrase !== null;
      }),
    ),
  ];
}
