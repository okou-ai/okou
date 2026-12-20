/** Case- and accent-blind text, so "cafe" finds "Café". */
function fold(text: string) {
  return text.normalize("NFKD").replace(/\p{M}/gu, "").toLocaleLowerCase();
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
