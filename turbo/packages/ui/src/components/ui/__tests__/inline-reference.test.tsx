import { existsSync } from "node:fs";
import { readFile } from "node:fs/promises";
import { resolve } from "node:path";

import tailwindcss from "@tailwindcss/postcss";
import { render, screen } from "@testing-library/react";
import postcss from "postcss";
import { afterAll, beforeAll, describe, expect, it } from "vitest";

import { inlineReferenceVariants } from "../inline-reference";

describe("inlineReferenceVariants", () => {
  const style = document.createElement("style");

  beforeAll(async () => {
    const packageRoot = existsSync(resolve(process.cwd(), "src/styles"))
      ? process.cwd()
      : resolve(process.cwd(), "packages/ui");
    const path = resolve(packageRoot, "src/styles/globals.css");
    const source = `${await readFile(path, "utf8")}
      @source "../components/ui/inline-reference.ts";
    `;
    const compiled = await postcss([
      tailwindcss({ base: packageRoot }),
    ]).process(source, { from: path });
    const rules: string[] = [];
    compiled.root.walkRules((rule) => {
      const declarations = rule.nodes.filter((node) => {
        return (
          node.type === "decl" &&
          (node.prop === "height" ||
            node.prop === "margin-block" ||
            node.prop === "margin-top" ||
            node.prop === "margin-bottom" ||
            node.prop === "vertical-align" ||
            node.prop === "line-height" ||
            node.prop === "--spacing" ||
            node.prop === "--tw-leading")
        );
      });
      if (declarations.length > 0) {
        rules.push(`${rule.selector} { ${declarations.join("; ")} }`);
      }
    });
    style.textContent = rules.join("\n");
    document.head.append(style);
  });

  afterAll(() => {
    style.remove();
  });

  it("fits within a 24px leading-6 line box without shifting text baseline", () => {
    render(
      <span className={inlineReferenceVariants({ interactive: true })}>
        Planning doc
      </span>,
    );

    const chip = screen.getByText("Planning doc");
    const computed = getComputedStyle(chip);
    const height = Number.parseFloat(computed.height);
    const marginBlock = computed.marginBlock
      ? computed.marginBlock.trim().split(/\s+/).map(Number.parseFloat)
      : [
          Number.parseFloat(computed.marginTop || "0"),
          Number.parseFloat(computed.marginBottom || "0"),
        ];
    const verticalMargin =
      marginBlock.length === 1
        ? (marginBlock[0] ?? 0) * 2
        : (marginBlock[0] ?? 0) + (marginBlock[1] ?? 0);

    expect(height).toBe(22);
    expect(verticalMargin).toBe(2);
    expect(height + verticalMargin).toBeLessThanOrEqual(24);
    expect(computed.verticalAlign).toBe("top");
  });
});
