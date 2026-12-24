import type { Element, Properties, Root } from "hast";
import { sanitizeUri } from "micromark-util-sanitize-uri";
import { visit } from "unist-util-visit";

import {
  collectText,
  MARKDOWN_MERMAID_FENCE_ATTRIBUTE,
} from "../rehype-mermaid.ts";

/**
 * Unified HTML tag, attribute, and URL-protocol allowlist for Markdown output.
 *
 * Runs on the parsed hast tree before trusted post-processing plugins (slug,
 * code-block copy, Mermaid, Prism, table column labels) so authored HTML cannot
 * inject styles, Tailwind classes, arbitrary IDs, event handlers, or spoofed
 * `data-*` markers while plugin-owned structure remains intact.
 */
const ALLOWED_HTML_TAGS: ReadonlySet<string> = new Set([
  "a",
  "abbr",
  "address",
  "article",
  "aside",
  "audio",
  "b",
  "bdi",
  "bdo",
  "blockquote",
  "br",
  "caption",
  "cite",
  "code",
  "col",
  "colgroup",
  "data",
  "dd",
  "del",
  "details",
  "dfn",
  "div",
  "dl",
  "dt",
  "em",
  "figcaption",
  "figure",
  "footer",
  "h1",
  "h2",
  "h3",
  "h4",
  "h5",
  "h6",
  "header",
  "hr",
  "i",
  "img",
  "input",
  "ins",
  "kbd",
  "li",
  "main",
  "mark",
  "nav",
  "ol",
  "p",
  "picture",
  "pre",
  "q",
  "rp",
  "rt",
  "ruby",
  "s",
  "samp",
  "section",
  "small",
  "source",
  "span",
  "strong",
  "sub",
  "summary",
  "sup",
  "table",
  "tbody",
  "td",
  "tfoot",
  "th",
  "thead",
  "time",
  "tr",
  "u",
  "ul",
  "var",
  "video",
  "wbr",
]);

const GLOBAL_ALLOWED_PROPERTIES: ReadonlySet<string> = new Set(["dir", "lang"]);

const TAG_ALLOWED_PROPERTIES: Readonly<Record<string, ReadonlySet<string>>> = {
  a: new Set(["href"]),
  audio: new Set(["src", "controls", "muted", "loop", "preload"]),
  blockquote: new Set(["cite"]),
  col: new Set(["span", "align"]),
  colgroup: new Set(["span", "align"]),
  data: new Set(["value"]),
  del: new Set(["cite", "dateTime"]),
  details: new Set(["open"]),
  img: new Set(["src", "alt", "width", "height"]),
  ins: new Set(["cite", "dateTime"]),
  li: new Set(["value"]),
  ol: new Set(["start", "type", "reversed"]),
  q: new Set(["cite"]),
  source: new Set(["src", "type", "media"]),
  td: new Set(["align", "colSpan", "rowSpan", "scope", "headers"]),
  th: new Set(["align", "colSpan", "rowSpan", "scope", "headers"]),
  time: new Set(["dateTime"]),
  video: new Set([
    "src",
    "poster",
    "width",
    "height",
    "controls",
    "muted",
    "loop",
    "playsInline",
    "preload",
  ]),
};

const URL_PROPERTIES: ReadonlySet<string> = new Set([
  "href",
  "src",
  "poster",
  "cite",
]);

const ALLOWED_DIR_VALUES: ReadonlySet<string> = new Set(["ltr", "rtl", "auto"]);

const ALLOWED_ALIGN_VALUES: ReadonlySet<string> = new Set([
  "left",
  "center",
  "right",
  "justify",
]);

const CODE_LANGUAGE_CLASS = /^language-[A-Za-z0-9_+-]+$/u;
const MERMAID_FENCE_PROPERTY = MARKDOWN_MERMAID_FENCE_ATTRIBUTE.replace(
  /-([a-z])/gu,
  (_, letter: string) => {
    return letter.toUpperCase();
  },
);
const HTML_PREVIEW_PROPERTY = "dataOkouHtmlPreview";

// Marked's `cleanUrl` uses `encodeURI`, which percent-encodes IPv6 host
// brackets (`[`/`]` → `%5B`/`%5D`) and makes IPv6 destinations unparseable.
const ENCODED_IPV6_AUTHORITY =
  /^((?:https?|ftp):\/\/(?:[^/?#@]*@)?)%5B([0-9a-fA-F:.]+)%5D(?=$|[/:?#])/iu;

export interface MarkdownSanitizeOptions {
  readonly footnotePrefix?: string;
  readonly footnoteBackRefLabel?: string;
  readonly htmlPreviewSlots?: ReadonlySet<string>;
  readonly mermaid?: boolean;
}

function restoreIpv6AuthorityHref(value: string): string {
  if (!ENCODED_IPV6_AUTHORITY.test(value)) {
    return value;
  }
  const restored = value.replace(ENCODED_IPV6_AUTHORITY, "$1[$2]");
  return URL.canParse(restored) ? restored : value;
}

function isAllowedMarkdownUrl(
  tagName: string,
  property: string,
  value: unknown,
): boolean {
  if (typeof value !== "string") {
    return false;
  }
  // Embedded report images are also consumed by the document exporters.
  if (
    tagName === "img" &&
    property === "src" &&
    /^data:image\/(?:png|jpeg|gif|webp|avif|bmp);/iu.test(value)
  ) {
    return true;
  }
  const link = property === "href" && tagName === "a";
  // Use the protocol check only. JSX needs the original URL, without HTML escaping.
  const protocols = link ? /^(?:https?|ftp|mailto|tel)$/iu : /^https?$/iu;
  return sanitizeUri(value, protocols) !== "";
}

function stringList(value: unknown): string[] {
  if (Array.isArray(value)) {
    return value.filter((entry): entry is string => {
      return typeof entry === "string";
    });
  }
  if (typeof value === "string") {
    return value.split(/\s+/u).filter(Boolean);
  }
  return [];
}

function preserveFootnoteProperties(
  node: Element,
  clean: Properties,
  prefix: string,
  backRefLabel: string,
): void {
  const properties = node.properties;
  const labelId = `${prefix}label`;

  if (node.tagName === "section" && "dataFootnotes" in properties) {
    clean.dataFootnotes = "";
    clean.className = ["footnotes"];
    return;
  }
  if (node.tagName === "h2" && properties.id === labelId) {
    clean.id = labelId;
    clean.className = ["sr-only"];
    return;
  }
  if (
    node.tagName === "li" &&
    typeof properties.id === "string" &&
    properties.id.startsWith(prefix)
  ) {
    clean.id = properties.id;
    return;
  }
  if (node.tagName !== "a") {
    return;
  }
  if (typeof properties.id === "string" && properties.id.startsWith(prefix)) {
    clean.id = properties.id;
  }
  const describedBy = stringList(properties.ariaDescribedBy);
  if (describedBy.length === 1 && describedBy[0] === labelId) {
    clean.ariaDescribedBy = [labelId];
  }
  if (properties.ariaLabel === backRefLabel) {
    clean.ariaLabel = backRefLabel;
  }
  const normalizedPrefix = prefix.replaceAll("-", "").toLowerCase();
  const refKey = `data${normalizedPrefix}ref`;
  const backrefKey = `data${normalizedPrefix}backref`;
  for (const key of Object.keys(properties)) {
    const normalized = key.replaceAll("-", "").toLowerCase();
    if (normalized === refKey || normalized === backrefKey) {
      clean[key] = "";
    }
  }
}

function preservePipelineProperties(
  node: Element,
  clean: Properties,
  options: MarkdownSanitizeOptions,
): void {
  if (node.tagName === "code") {
    const languages = stringList(node.properties.className).filter((token) => {
      return CODE_LANGUAGE_CLASS.test(token);
    });
    if (languages.length > 0) {
      clean.className = languages;
    }
  }
  if (node.tagName === "pre" && options.mermaid) {
    const fence = node.properties[MERMAID_FENCE_PROPERTY];
    if (fence === "closed" || fence === "open") {
      clean[MERMAID_FENCE_PROPERTY] = fence;
    }
  }
  if (node.tagName === "div" && options.htmlPreviewSlots) {
    const slot = node.properties[HTML_PREVIEW_PROPERTY];
    if (typeof slot === "string" && options.htmlPreviewSlots.has(slot)) {
      clean[HTML_PREVIEW_PROPERTY] = slot;
    }
  }
  if (options.footnotePrefix) {
    preserveFootnoteProperties(
      node,
      clean,
      options.footnotePrefix,
      options.footnoteBackRefLabel ?? "Back to reference",
    );
  }
}

function sanitizeAllowedProperty(
  tagName: string,
  property: string,
  value: unknown,
): { keep: boolean; value: unknown } {
  if (property === "dir") {
    const normalized = typeof value === "string" ? value.toLowerCase() : "";
    return { keep: ALLOWED_DIR_VALUES.has(normalized), value: normalized };
  }
  if (property === "align") {
    const normalized = typeof value === "string" ? value.toLowerCase() : "";
    return { keep: ALLOWED_ALIGN_VALUES.has(normalized), value: normalized };
  }
  if (URL_PROPERTIES.has(property)) {
    const candidate =
      tagName === "a" && property === "href" && typeof value === "string"
        ? restoreIpv6AuthorityHref(value)
        : value;
    return {
      keep: isAllowedMarkdownUrl(tagName, property, candidate),
      value: candidate,
    };
  }
  return { keep: true, value };
}

declare module "hast" {
  interface Data {
    /** Only recognized layout hints survive. Never forward arbitrary titles to the DOM. */
    imageLayout?: "image_grid" | "image_list";
    imageAspectRatio?: number;
  }
}

function sanitizeElementProperties(
  node: Element,
  options: MarkdownSanitizeOptions,
): Properties {
  const allowedForTag = TAG_ALLOWED_PROPERTIES[node.tagName];
  const clean: Properties = {};

  if (node.tagName === "img" || node.tagName === "a") {
    const { title } = node.properties;
    const hint = typeof title === "string" ? title : "";
    const [layout, dimensions] = hint.split(" ");
    const size = /^([1-9]\d{0,6})x([1-9]\d{0,6})$/u.exec(dimensions ?? hint);
    if (
      node.tagName === "img" &&
      (layout === "image_list" || layout === "image_grid") &&
      (hint === layout || (size && hint === `${layout} ${dimensions}`))
    ) {
      node.data = { ...node.data, imageLayout: layout };
    }
    if (size && (dimensions === undefined || node.data?.imageLayout)) {
      node.data = {
        ...node.data,
        imageAspectRatio: Number(size[1]) / Number(size[2]),
      };
    }
  }

  for (const [property, value] of Object.entries(node.properties)) {
    if (
      !GLOBAL_ALLOWED_PROPERTIES.has(property) &&
      !allowedForTag?.has(property)
    ) {
      continue;
    }
    const result = sanitizeAllowedProperty(node.tagName, property, value);
    if (result.keep) {
      clean[property] = result.value as Properties[string];
    }
  }

  preservePipelineProperties(node, clean, options);
  return clean;
}

export function rehypeSanitizeMarkdown(options: MarkdownSanitizeOptions = {}) {
  return (tree: Root): void => {
    visit(tree, (node, index, parent) => {
      if (node.type === "raw" && parent && typeof index === "number") {
        parent.children[index] = { type: "text", value: node.value };
        return index;
      }
      if (node.type !== "element") {
        return undefined;
      }
      if (!ALLOWED_HTML_TAGS.has(node.tagName)) {
        if (parent && typeof index === "number") {
          const inner = collectText(node);
          const text = inner
            ? `<${node.tagName}>${inner}</${node.tagName}>`
            : `<${node.tagName}>`;
          parent.children[index] = { type: "text", value: text };
          return index;
        }
        return undefined;
      }
      if (node.tagName === "input" && parent && typeof index === "number") {
        const { type, disabled, checked } = node.properties;
        if (type !== "checkbox" || disabled !== true) {
          parent.children[index] = { type: "text", value: "<input>" };
          return index;
        }
        node.properties = { type, disabled, checked: checked === true };
        return undefined;
      }
      node.properties = sanitizeElementProperties(node, options);
      return undefined;
    });
  };
}
