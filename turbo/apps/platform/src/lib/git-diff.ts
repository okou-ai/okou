// Only promote file patches. A diff fence can also be a short +/- snippet
// without file headers or a hunk, which Prism should highlight as usual.
export function isFilePatch(text: string): boolean {
  return (
    (text.startsWith("diff --git ") || text.startsWith("--- ")) &&
    /^--- .+\r?\n\+\+\+ .+\r?\n@@ -\d+/mu.test(text)
  );
}
