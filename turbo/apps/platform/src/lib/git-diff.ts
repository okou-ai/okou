export interface DiffRow {
  readonly patchLine: number;
  readonly oldLine?: number;
  readonly newLine?: number;
  readonly text: string;
}

// The node sends one file at a time. Only interpret file headers before the
// first hunk: "---" and "+++" can also be lines of source inside a hunk.
export function gitDiffRows(patch: string): DiffRow[] {
  // A 512 KiB patch can contain hundreds of thousands of blank lines. Keep
  // those selectable as one wrapped text block instead of mounting a grid.
  const lines = patch.split("\n", 5001);
  if (
    lines.length > 5000 ||
    patch.startsWith("diff --cc ") ||
    patch.startsWith("diff --combined ")
  ) {
    return [{ patchLine: 0, text: patch }];
  }
  const rows: DiffRow[] = [];
  let oldLine: number | undefined;
  let newLine: number | undefined;
  for (const [patchLine, line] of lines.entries()) {
    const header = /^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@/u.exec(line);
    if (header) {
      if (oldLine !== undefined) {
        rows.push({ patchLine, text: "⋯" });
      }
      oldLine = Number(header[1]);
      newLine = Number(header[2]);
    } else if (oldLine === undefined || newLine === undefined) {
      if (line && !/^(?:diff --git |index |--- |\+\+\+ )/u.test(line)) {
        rows.push({ patchLine, text: line });
      }
    } else if (line.startsWith("+")) {
      rows.push({ patchLine, newLine: newLine++, text: line.slice(1) });
    } else if (line.startsWith("-")) {
      rows.push({ patchLine, oldLine: oldLine++, text: line.slice(1) });
    } else if (line.startsWith(" ")) {
      rows.push({
        patchLine,
        oldLine: oldLine++,
        newLine: newLine++,
        text: line.slice(1),
      });
    } else if (line) {
      rows.push({ patchLine, text: line });
    }
  }
  return rows.length ? rows : [{ patchLine: 0, text: patch }];
}
