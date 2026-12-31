import { fold } from "../../template-search.ts";

/** What search reads of one result. */
interface Searchable {
  /** Its name in the reader's language, then in English. */
  readonly names: readonly string[];
  /** What else describes it, such as its description and its choices. */
  readonly terms: readonly string[];
}

/** Words without their punctuation, so "what's new" finds "What’s new". */
function wordsOf(text: string) {
  return fold(text)
    .split(/[^\p{L}\p{M}\p{N}]+/u)
    .filter(Boolean);
}

/** Scripts that put no space between words are matched anywhere in the text. */
const UNSPACED =
  /[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Hangul}]/u;

function hasWord(text: readonly string[], word: string) {
  return text.some((candidate) => {
    return UNSPACED.test(word)
      ? candidate.includes(word)
      : candidate.startsWith(word);
  });
}

/** Lower is better. `null` means the result does not answer the query. */
function rank(
  { names, terms }: Searchable,
  words: readonly string[],
): number | null {
  if (words.length === 0) {
    return null;
  }
  const query = words.join(" ");
  const named = names.map((name) => {
    return wordsOf(name).join(" ");
  });
  if (named.includes(query)) {
    return 0;
  }
  const starts = named.some((name) => {
    return name.startsWith(query);
  });
  if (starts) {
    return 1;
  }
  const startsWord = named.some((name) => {
    return name.includes(` ${query}`);
  });
  if (startsWord) {
    return 2;
  }
  const contains = named.some((name) => {
    return words.every((word) => {
      // One letter is in almost every name, so it has to begin a word.
      return (word.length > 1 || UNSPACED.test(word)) && name.includes(word);
    });
  });
  if (contains) {
    return 3;
  }
  const described = [...names, ...terms].flatMap(wordsOf);
  return words.every((word) => {
    return hasWord(described, word);
  })
    ? 4
    : null;
}

/** Every item that answers the query, best first. Ties keep their order. */
export function searchSettings<T extends Searchable>(
  items: readonly T[],
  query: string,
): readonly T[] {
  const words = wordsOf(query);
  return items
    .flatMap((item) => {
      const score = rank(item, words);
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
  const words = wordsOf(query);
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
