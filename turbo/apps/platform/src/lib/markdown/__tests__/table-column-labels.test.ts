import type { Element } from "hast";
import { visit } from "unist-util-visit";
import { describe, expect, test } from "vitest";
import { parseMarkdownTree } from "../pipeline.ts";

function collectBodyCells(markdown: string): Element[] {
  const tree = parseMarkdownTree(markdown, {});
  const cells: Element[] = [];
  visit(tree, "element", (node) => {
    if (node.tagName === "td") {
      cells.push(node);
    }
  });
  return cells;
}

describe("table column label annotation", () => {
  test("stamps trimmed plain-text column headers on non-primary body cells", () => {
    const cells = collectBodyCells(
      "| Item | **Monthly** `Cost` | Owner |\n| --- | --- | --- |\n| API | $42 | Rivera |",
    );
    expect(cells).toHaveLength(3);
    expect(cells[0].properties.dataColumnLabel).toBeUndefined();
    expect(cells[1].properties.dataColumnLabel).toBe("Monthly Cost");
    expect(cells[2].properties.dataColumnLabel).toBe("Owner");
  });

  test("omits dataColumnLabel when a header cell is empty", () => {
    const cells = collectBodyCells(
      "| Name |  | Notes |\n| --- | --- | --- |\n| Alpha | hidden | ready |",
    );
    expect(cells).toHaveLength(3);
    expect(cells[0].properties.dataColumnLabel).toBeUndefined();
    expect(cells[1].properties.dataColumnLabel).toBeUndefined();
    expect(cells[2].properties.dataColumnLabel).toBe("Notes");
  });

  test("strips authored data-column-label attributes and respects colspan headers", () => {
    const cells = collectBodyCells(
      '<table><thead><tr><th>Name</th><th colspan="2">Metrics</th></tr></thead><tbody><tr><td data-column-label="Spoofed">Service</td><td data-column-label="Fake">99.9%</td><td>12ms</td></tr></tbody></table>',
    );
    expect(cells).toHaveLength(3);
    expect(cells[0].properties.dataColumnLabel).toBeUndefined();
    expect(cells[1].properties.dataColumnLabel).toBe("Metrics");
    expect(cells[2].properties.dataColumnLabel).toBe("Metrics");
  });
});
