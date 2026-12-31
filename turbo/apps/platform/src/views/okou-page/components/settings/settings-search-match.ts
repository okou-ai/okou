import { fold } from "../../template-search.ts";

/** What search reads of one result. */
interface Searchable {
  /** Its name in the reader's language, then in English. */
  readonly names: readonly string[];
  /** What else describes it, such as its description and its choices. */
  readonly terms: readonly string[];
}

function tokens(text: string) {
  return text.split(/[^\p{L}\p{M}\p{N}]+/u).filter(Boolean);
}

/** Scripts that put no space between words are matched anywhere in the text. */
const UNSPACED =
  /[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Hangul}]/u;

function describedBy(text: string, word: string) {
  return UNSPACED.test(word)
    ? text.includes(word)
    : tokens(text).some((token) => {
        return token.startsWith(word);
      });
}

/** Lower is better. `null` means the result does not answer the query. */
function rank({ names, terms }: Searchable, query: string): number | null {
  const text = names.map(fold);
  const words = query.split(/\s+/u);
  if (text.includes(query)) {
    return 0;
  }
  const starts = text.some((name) => {
    return name.startsWith(query);
  });
  if (starts) {
    return 1;
  }
  const startsWord = text.some((name) => {
    return tokens(name).some((token) => {
      return token.startsWith(query);
    });
  });
  if (startsWord) {
    return 2;
  }
  const contains = text.some((name) => {
    return words.every((word) => {
      // One letter is in almost every name, so it has to begin a word.
      return (word.length > 1 || UNSPACED.test(word)) && name.includes(word);
    });
  });
  if (contains) {
    return 3;
  }
  const described = fold([...names, ...terms].join(" "));
  return words.every((word) => {
    return describedBy(described, word);
  })
    ? 4
    : null;
}

/** Every item that answers the query, best first. Ties keep their order. */
export function searchSettings<T extends Searchable>(
  items: readonly T[],
  query: string,
): readonly T[] {
  const folded = fold(query).trim();
  return items
    .flatMap((item) => {
      const score = rank(item, folded);
      return score === null ? [] : [{ item, score }];
    })
    .sort((a, b) => {
      return a.score - b.score;
    })
    .map(({ item }) => {
      return item;
    });
}

interface TextPart {
  readonly start: number;
  readonly text: string;
  readonly matched: boolean;
}

/** Splits a name at the words of the query, so a result can show why it is here. */
export function matchedParts(name: string, query: string): TextPart[] {
  const words = fold(query).trim().split(/\s+/u).filter(Boolean);
  // Folding can change the length of a character, so remember where each came from.
  let folded = "";
  const origin: number[] = [];
  let index = 0;
  for (const character of name) {
    folded += fold(character);
    while (origin.length < folded.length) {
      origin.push(index);
    }
    index += character.length;
  }
  const matched = new Set<number>();
  for (const word of words) {
    const start = folded.indexOf(word);
    for (let at = start; start !== -1 && at < start + word.length; at += 1) {
      const from = origin[at];
      if (from !== undefined) {
        matched.add(from);
      }
    }
  }
  const parts: { start: number; text: string; matched: boolean }[] = [];
  index = 0;
  for (const character of name) {
    const hit = matched.has(index);
    const last = parts.at(-1);
    if (last?.matched === hit) {
      last.text += character;
    } else {
      parts.push({ start: index, text: character, matched: hit });
    }
    index += character.length;
  }
  return parts;
}
