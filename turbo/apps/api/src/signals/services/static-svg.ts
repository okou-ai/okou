import type { Buffer } from "node:buffer";
import { SaxesParser } from "saxes";

const SVG_NAMESPACE = "http://www.w3.org/2000/svg";
const SVG_ELEMENTS: readonly string[] = [
  "svg",
  "g",
  "defs",
  "metadata",
  "recraft-signature",
  "path",
  "rect",
  "circle",
  "ellipse",
  "line",
  "polyline",
  "polygon",
  "linearGradient",
  "radialGradient",
  "stop",
  "clipPath",
  "mask",
  "title",
  "desc",
  "text",
  "tspan",
  "use",
] as const;

export function isStaticSvg(value: Buffer): boolean {
  let safe = true;
  let rootSeen = false;
  const parser = new SaxesParser({ xmlns: true });
  parser.on("error", () => {
    safe = false;
  });
  parser.on("doctype", () => {
    safe = false;
  });
  parser.on("processinginstruction", () => {
    safe = false;
  });
  parser.on("opentag", (tag) => {
    if (
      tag.uri !== SVG_NAMESPACE ||
      !SVG_ELEMENTS.includes(tag.local) ||
      (!rootSeen && tag.local !== "svg")
    ) {
      safe = false;
    }
    rootSeen = true;
    for (const attr of Object.values(tag.attributes)) {
      if (attr.uri === "http://www.w3.org/2000/xmlns/") {
        continue;
      }
      const isRecraftDisplayStyle =
        tag.local === "svg" && /^display\s*:\s*block\s*;?\s*$/.test(attr.value);
      if (
        /^on/i.test(attr.local) ||
        (attr.local === "style" && !isRecraftDisplayStyle) ||
        attr.local === "base" ||
        attr.value.includes("\\") ||
        (attr.local === "href" && !/^#[\w.:-]+$/.test(attr.value)) ||
        (/url\s*\(/i.test(attr.value) && !/^url\(#[\w.:-]+\)$/.test(attr.value))
      ) {
        safe = false;
      }
    }
  });
  parser.write(value.toString("utf8")).close();
  return rootSeen && safe;
}
