/**
 * Case- and accent-blind text, so "cafe" finds "Café". Only the combining
 * diacritics block is dropped: vowel signs and voicing marks in other scripts
 * (Devanagari matras, kana dakuten) change the word, so they stay.
 */
export function fold(text: string) {
  return text
    .normalize("NFD")
    .replace(/[\u0300-\u036f]/gu, "")
    .toLocaleLowerCase();
}

/**
 * Whether a template answers a page search. Every word of the query must
 * appear in a localized or English name, match another term (slug, category),
 * or begin either name's initials, so "lm" finds Liquid Metal and "cnc" CNC Chamfer.
 */
export function matchesTemplateQuery(
  query: string,
  name: string | readonly string[],
  terms: readonly string[] = [],
) {
  const words = fold(query).trim().split(/\s+/u).filter(Boolean);
  if (words.length === 0) {
    return true;
  }
  const names = typeof name === "string" ? [name] : name;
  const text = fold([...names, ...terms].join(" "));
  const initials = names.map((title) => {
    return fold(title)
      .split(/[^\p{L}\p{N}]+/u)
      .filter(Boolean)
      .map((word) => {
        return word.charAt(0);
      })
      .join("");
  });
  return words.every((word) => {
    return (
      text.includes(word) ||
      initials.some((prefix) => {
        return prefix.startsWith(word);
      })
    );
  });
}
