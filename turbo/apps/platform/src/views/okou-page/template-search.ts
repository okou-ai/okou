/**
 * Case- and accent-blind text, so "cafe" finds "Café". Only the combining
 * diacritics block is dropped: vowel signs and voicing marks in other scripts
 * (Devanagari matras, kana dakuten) change the word, so they stay.
 */
function fold(text: string) {
  return text
    .normalize("NFD")
    .replace(/[\u0300-\u036f]/gu, "")
    .toLocaleLowerCase();
}

/**
 * Whether a template answers a page search. Every word of the query must
 * appear in the name or in one of its other terms (slug, category), or begin
 * the name's initials, so "lm" finds Liquid Metal and "cnc" CNC Chamfer.
 */
export function matchesTemplateQuery(
  query: string,
  name: string,
  terms: readonly string[] = [],
) {
  const words = fold(query).trim().split(/\s+/u).filter(Boolean);
  if (words.length === 0) {
    return true;
  }
  const text = fold([name, ...terms].join(" "));
  const initials = fold(name)
    .split(/[^\p{L}\p{N}]+/u)
    .filter(Boolean)
    .map((word) => {
      return word.charAt(0);
    })
    .join("");
  return words.every((word) => {
    return text.includes(word) || initials.startsWith(word);
  });
}
