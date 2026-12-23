import { command, computed, state } from "ccstate";
import type { Element, ElementContent, Root, RootContent } from "hast";
import { isSafeMediaUrl } from "../../lib/media-url.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";
import type { MarkdownCardRef } from "./markdown-card-ref.ts";

type Artifact = Extract<MarkdownCardRef, { kind: "artifact" }>;

export interface ChatMedia {
  readonly kind: "image" | "video";
  readonly url: string;
  readonly label: string;
  readonly card?: Artifact;
  readonly poster?: string;
}

function createSelection() {
  const index$ = state(0);
  const display$ = state<
    { url: string; format: "portrait" | "normal" | "error" } | undefined
  >(undefined);
  const start$ = state<{ x: number; y: number } | null>(null);
  return {
    display$: computed((get) => {
      return get(display$);
    }),
    measured$: command(
      ({ set }, url: string, width: number, height: number) => {
        const format =
          width === 0 || height === 0
            ? "error"
            : height > width * 1.3
              ? "portrait"
              : "normal";
        set(display$, { url, format });
      },
    ),
    selected$: computed((get) => {
      return get(index$);
    }),
    select$: command(({ set }, index: number) => {
      set(index$, index);
    }),
    startSwipe$: command(({ set }, point: { x: number; y: number } | null) => {
      set(start$, point);
    }),
    endSwipe$: command(({ get, set }, x: number, y: number, count: number) => {
      const start = get(start$);
      set(start$, null);
      if (
        !start ||
        Math.abs(x - start.x) < Math.max(40, Math.abs(y - start.y) * 1.5)
      ) {
        return;
      }
      const next = get(index$) + (x < start.x ? 1 : -1);
      if (next >= 0 && next < count) {
        set(index$, next);
        return next;
      }
      return undefined;
    }),
  };
}

export interface ChatMediaGallery {
  readonly items: readonly ChatMedia[];
  readonly selection: ReturnType<typeof createSelection>;
}

declare module "hast" {
  interface Data {
    mediaGallery?: ChatMediaGallery;
  }
}

function labelOf(node: ElementContent): string {
  if (node.type === "text") {
    return node.value;
  }
  if (node.type !== "element") {
    return "";
  }
  return typeof node.properties.alt === "string"
    ? node.properties.alt
    : node.children.map(labelOf).join("");
}

function mediaItem(node: Element): ChatMedia | undefined {
  const child = node.children[0];
  if (
    ["strong", "em"].includes(node.tagName) &&
    node.children.length === 1 &&
    child?.type === "element"
  ) {
    return mediaItem(child);
  }
  if (node.tagName === "a" && node.children.some(containsImage)) {
    // A linked image already has its own destination.
    return;
  }
  const card = node.data?.card;
  if (card?.kind === "artifact") {
    const { kind, url, filename } = card.signals;
    if (kind === "image" || kind === "video") {
      const label = labelOf(node).trim();
      return {
        kind,
        url,
        card,
        label: label && label !== url ? label : filename,
      };
    }
    return;
  }
  return explicitMedia(node);
}

function explicitMedia(node: Element): ChatMedia | undefined {
  // Never start fetching a third-party URL just because it is a link.
  const { src, poster } = node.properties;
  if (typeof src !== "string" || !isSafeMediaUrl(src)) {
    return;
  }
  if (node.tagName === "img" && node.data?.imageLoadSignals) {
    return { kind: "image", url: src, label: labelOf(node) };
  }
  if (
    node.tagName === "video" &&
    !node.data?.videoPosterPreview &&
    node.children.length === 0
  ) {
    return {
      kind: "video",
      url: src,
      label: "",
      poster: typeof poster === "string" ? poster : undefined,
    };
  }
  return undefined;
}

function containsImage(node: ElementContent): boolean {
  return (
    node.type === "element" &&
    (node.tagName === "img" || node.children.some(containsImage))
  );
}

function separator(node: RootContent) {
  return node.type === "text"
    ? /^[\s·•|、]*$/u.test(node.value)
    : node.type === "element" && node.tagName === "br";
}

// Split only paragraphs with media. A table, code sample, or enclosing link
// keeps its native semantics and never participates in a gallery.
function downloadRow(children: ElementContent[]): Element[] {
  const previews: Element[] = [];
  let otherFile = false;
  for (const child of children) {
    if (separator(child)) {
      continue;
    }
    if (child.type !== "element") {
      return [];
    }
    const link =
      child.tagName === "strong" && child.children.length === 1
        ? child.children[0]
        : child;
    if (
      link?.type !== "element" ||
      link.tagName !== "a" ||
      link.data?.card?.kind !== "artifact" ||
      link.children.some(containsImage)
    ) {
      return [];
    }
    if (mediaItem(link)) {
      previews.push(link);
    } else {
      otherFile = true;
    }
  }
  return otherFile ? previews : [];
}

function splitParagraph(node: Element): Element[] {
  // A mixed row of downloads keeps its filenames and original click targets.
  const downloads = downloadRow(node.children);
  if (downloads.length > 0) {
    return [node, ...downloads];
  }
  let start = 0;
  const parts: Element[] = [];
  function prose(end: number) {
    const children = node.children.slice(start, end);
    if (
      children.some((child) => {
        return !separator(child);
      })
    ) {
      const last = children.at(-1);
      if (
        end < node.children.length &&
        last?.type === "text" &&
        /^[\s·•|、]+$/u.test(last.value)
      ) {
        children.pop();
      }
      parts.push({ ...node, children });
    }
  }
  for (const [index, child] of node.children.entries()) {
    if (child.type === "element" && mediaItem(child)) {
      prose(index);
      parts.push(child);
      start = index + 1;
    }
  }
  if (start === 0) {
    return [node];
  }
  prose(node.children.length);
  return parts;
}

export function createChatMediaGalleries() {
  // Selection belongs to this occurrence, including across streaming reparses.
  const registry = createCardSignalsRegistry((key: string) => {
    return key;
  }, createSelection);
  return command(({ set }, tree: Root, eventId: string) => {
    let ordinal = 0;
    function group<T extends RootContent>(children: T[]): (T | Element)[] {
      const result: (T | Element)[] = [];
      let active: Element | undefined;
      let items: ChatMedia[] = [];
      const seen = new Set<string>();
      for (const node of children) {
        if (
          node.type === "element" &&
          ["blockquote", "ul", "ol", "li"].includes(node.tagName)
        ) {
          node.children = group(node.children);
        }
        const parts =
          node.type === "element" && node.tagName === "p"
            ? splitParagraph(node)
            : [node];
        for (const part of parts) {
          const item = part.type === "element" ? mediaItem(part) : undefined;
          if (part.type !== "element" || !item) {
            if (active && separator(part)) {
              continue;
            }
            active = undefined;
            result.push(part);
            continue;
          }
          if (!active) {
            items = [];
            seen.clear();
            const selection = set(
              registry.register$,
              JSON.stringify([eventId, ordinal++, item.url]),
            );
            active = {
              type: "element",
              tagName: "div",
              properties: {},
              data: { mediaGallery: { items, selection } },
              children: [],
            };
            result.push(active);
          }
          // Keep original nodes discoverable by folded-work and artifact navigation.
          active.children.push(part);
          if (!seen.has(item.url)) {
            items.push(item);
            seen.add(item.url);
          }
        }
      }
      return result;
    }
    tree.children = group(tree.children);
  });
}
