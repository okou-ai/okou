import { command, computed, state } from "ccstate";
import type { Element, ElementContent, Root, RootContent } from "hast";
import { isSafeMediaUrl } from "../../lib/media-url.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";
import type { MarkdownCardRef } from "./markdown-card-ref.ts";

type Artifact = Extract<MarkdownCardRef, { kind: "artifact" }>;

interface MediaSource {
  readonly kind: "image" | "video";
  readonly ratio?: number;
  readonly url: string;
  readonly label: string;
  readonly card?: Artifact;
  readonly poster?: string;
  readonly layout?: "image_list" | "image_grid";
}

interface Display {
  readonly src: string;
  readonly status: "ready" | "failed";
  readonly ratio?: number;
}

// Fit a full 20:9 phone capture before cropping a longer page from the top.
export const minimumGalleryRatio = 9 / 20;

// Bound long screenshots and panoramas before comparing their heights at a
// common width. The uncapped ratio still determines how to draw the image.
export function galleryFrameRatio(ratio: number) {
  return Math.min(8, Math.max(minimumGalleryRatio, ratio));
}

// Allow for rounding both aspect ratios at the inclusive 10% boundary.
const maximumHeightRatio = 1.1 + 2 * Number.EPSILON;

function createSelection() {
  const pages$ = state<{ selected: string; previous: string } | undefined>(
    undefined,
  );
  const displays$ = state<ReadonlyMap<string, Display>>(new Map());
  const thumbnailRatios$ = state<ReadonlyMap<string, number>>(new Map());
  const start$ = state<{ x: number; y: number } | null>(null);
  const drag$ = state(0);
  const select$ = command(
    ({ get, set }, row: ChatMediaRow, index: number): void => {
      const target = row.items[index];
      const previous = row.items[row.index];
      if (target && previous && target !== previous) {
        set(pages$, { selected: target.url, previous: previous.url });
        // Keep the last page for a return tap after a distant jump. A failed
        // preload gets a fresh attempt when the reader selects that page.
        const displays = get(displays$);
        const retained = new Map<string, Display>();
        const nearby = row.items.slice(Math.max(0, index - 1), index + 2);
        for (const item of [previous, ...nearby]) {
          const display = displays.get(item.url);
          if (display && (item !== target || display.status === "ready")) {
            retained.set(item.url, display);
          }
        }
        set(displays$, retained);
      }
      set(start$, null);
      set(drag$, 0);
    },
  );
  return {
    selectedUrl$: computed((get) => {
      return get(pages$)?.selected;
    }),
    thumbnailRatios$: computed((get) => {
      return get(thumbnailRatios$);
    }),
    measureThumbnail$: command(({ get, set }, url: string, ratio: number) => {
      const current = get(thumbnailRatios$);
      if (current.get(url) !== ratio) {
        set(thumbnailRatios$, new Map(current).set(url, ratio));
      }
    }),
    displays$: computed((get) => {
      return get(displays$);
    }),
    setDisplay$: command(({ get, set }, url: string, display: Display) => {
      set(displays$, new Map(get(displays$)).set(url, display));
    }),
    previousUrl$: computed((get) => {
      return get(pages$)?.previous;
    }),
    select$,
    drag$: computed((get) => {
      return get(drag$);
    }),
    startSwipe$: command(({ set }, point: { x: number; y: number } | null) => {
      set(start$, point);
      set(drag$, 0);
    }),
    moveSwipe$: command(
      (
        { get, set },
        x: number,
        y: number,
        row: ChatMediaRow,
        width: number,
      ) => {
        const start = get(start$);
        if (!start) {
          return;
        }
        const dx = x - start.x;
        const dy = Math.abs(y - start.y);
        if (Math.abs(dx) < dy * 1.5) {
          if (dy > 8) {
            set(start$, null);
          }
          set(drag$, 0);
          return;
        }
        const edge =
          dx < 0 ? row.index >= row.items.length - 1 : row.index === 0;
        set(drag$, Math.max(-width, Math.min(width, dx)) * (edge ? 0.18 : 1));
      },
    ),
    endSwipe$: command(
      (
        { get, set },
        x: number,
        y: number,
        row: ChatMediaRow,
      ): number | undefined => {
        const start = get(start$);
        set(start$, null);
        set(drag$, 0);
        if (
          !start ||
          Math.abs(x - start.x) < Math.max(40, Math.abs(y - start.y) * 1.5)
        ) {
          return;
        }
        const next = row.index + (x < start.x ? 1 : -1);
        if (next >= 0 && next < row.items.length) {
          set(select$, row, next);
          return next;
        }
        return undefined;
      },
    ),
  };
}

export interface ChatMedia extends MediaSource {
  readonly threadId: string;
  readonly eventId: string;
}

export interface ChatMediaGallery {
  readonly items: readonly ChatMedia[];
  readonly selection: ReturnType<typeof createSelection>;
}

export interface ChatMediaRow extends ChatMediaGallery {
  readonly index: number;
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

function imageRatio(node: Element) {
  const { width, height } = node.properties;
  if (
    Number.isSafeInteger(width) &&
    Number.isSafeInteger(height) &&
    Number(width) > 0 &&
    Number(height) > 0
  ) {
    return Number(width) / Number(height);
  }
  return node.data?.imageAspectRatio;
}

function mediaItem(node: Element): MediaSource | undefined {
  if (node.tagName !== "img" && node.tagName !== "video") {
    return;
  }
  const card = node.data?.card;
  if (card?.kind === "artifact") {
    const { kind, url, filename } = card.signals;
    if (kind === "image" || kind === "video") {
      const label = labelOf(node).trim();
      return {
        kind,
        ratio: kind === "image" ? imageRatio(node) : undefined,
        url,
        card,
        label: label && label !== url ? label : filename,
      };
    }
    return;
  }
  return explicitMedia(node);
}

function explicitMedia(node: Element): MediaSource | undefined {
  // Never start fetching a third-party URL just because it is a link.
  const { src, poster } = node.properties;
  if (typeof src !== "string" || !isSafeMediaUrl(src)) {
    return;
  }
  if (node.tagName === "img" && node.data?.imageLoadSignals) {
    return {
      kind: "image",
      url: src,
      label: labelOf(node),
      ratio: imageRatio(node),
    };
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

function whitespace(node: RootContent) {
  return node.type === "text" && !node.value.trim();
}

// A caption, bullet or punctuation belongs to the same sentence as its
// reference. Keep the registered target, including the original viewer action.
function inlineReferences(node: Element) {
  if (["a", "pre", "code", "table"].includes(node.tagName)) {
    return;
  }
  const item = mediaItem(node);
  if (item && node.tagName === "img" && item.label) {
    node.tagName = "a";
    node.properties = { href: item.url };
    node.children = [{ type: "text", value: item.label }];
    return;
  }
  for (const child of node.children) {
    if (child.type === "element") {
      inlineReferences(child);
    }
  }
}

function containsMedia(node: ElementContent): boolean {
  if (node.type !== "element") {
    return false;
  }
  if (node.tagName === "img" || node.tagName === "video") {
    return true;
  }
  return node.children.some(containsMedia);
}

function trimCaptionNodes(nodes: readonly ElementContent[]): ElementContent[] {
  const result: ElementContent[] = [...nodes];
  while (result.length > 0) {
    const first = result[0];
    if (!first || first.type !== "text") {
      break;
    }
    const trimmed = first.value.trimStart();
    if (!trimmed) {
      result.shift();
      continue;
    }
    if (trimmed !== first.value) {
      result[0] = { ...first, value: trimmed };
    }
    break;
  }
  while (result.length > 0) {
    const last = result[result.length - 1];
    if (!last || last.type !== "text") {
      break;
    }
    const trimmed = last.value.trimEnd();
    if (!trimmed) {
      result.pop();
      continue;
    }
    if (trimmed !== last.value) {
      result[result.length - 1] = { ...last, value: trimmed };
    }
    break;
  }
  return result;
}

function previewItems(node: Element) {
  const children = node.tagName === "p" ? node.children : [node];
  const previews: {
    node: Element;
    captionNodes?: ElementContent[];
    item: MediaSource;
  }[] = [];
  // An illustrated row has one marked preview followed by rich inline caption
  // content (without nested media).
  const [first, ...rest] = children;
  if (
    node.tagName === "p" &&
    rest.length > 0 &&
    first?.type === "element" &&
    first.data?.imageLayout === "image_list" &&
    !rest.some(containsMedia)
  ) {
    const captionNodes = trimCaptionNodes(rest);
    const hasVisible = captionNodes.some((child) => {
      return child.type !== "element" || child.tagName !== "br";
    });
    const item = mediaItem(first);
    if (hasVisible && item?.kind === "image" && labelOf(first).trim()) {
      return [
        {
          node: first,
          captionNodes,
          item: {
            ...item,
            layout: first.data.imageLayout,
          },
        },
      ];
    }
  }
  for (const child of children) {
    if (whitespace(child)) {
      continue;
    }
    if (child.type !== "element") {
      return [];
    }
    const item = mediaItem(child);
    if (!item) {
      return [];
    }
    const grid =
      item.kind === "image" && child.data?.imageLayout === "image_grid";
    previews.push({
      node: child,
      item: grid ? { ...item, layout: "image_grid" } : item,
    });
  }
  return previews;
}

export function createChatMediaGalleries(threadId: string) {
  // Selection belongs to this occurrence, including across streaming reparses.
  const registry = createCardSignalsRegistry((key: string) => {
    return key;
  }, createSelection);
  return command(({ set }, tree: Root, eventId: string) => {
    let ordinal = 0;
    const result: RootContent[] = [];
    let active: Element | undefined;
    let items: ChatMedia[] = [];
    let narrowest = 0;
    let widest = 0;
    const seen = new Set<string>();
    for (const node of tree.children) {
      if (active && whitespace(node)) {
        continue;
      }
      const previews = node.type === "element" ? previewItems(node) : [];
      if (!previews.length) {
        if (node.type === "element") {
          inlineReferences(node);
        }
        active = undefined;
        seen.clear();
        result.push(node);
        continue;
      }
      for (const { node: part, captionNodes, item } of previews) {
        if (items[0]?.layout !== item.layout) {
          active = undefined;
          seen.clear();
        }
        if (item.layout !== "image_list" && seen.has(item.url)) {
          active?.children.push(part);
          continue;
        }
        // Compare the whole run, not just the previous pair. Untitled
        // legacy media share a stable frame even as thumbnails arrive.
        const ratio =
          item.ratio && !item.layout ? galleryFrameRatio(item.ratio) : 0;
        narrowest = Math.min(narrowest, ratio);
        widest = Math.max(widest, ratio);
        if (!active || widest > narrowest * maximumHeightRatio) {
          items = [];
          narrowest = ratio;
          widest = ratio;
          ordinal++;
          const selection = set(
            registry.register$,
            JSON.stringify([eventId, ordinal, item.url]),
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
        if (captionNodes) {
          active.children.push({
            type: "element",
            tagName: "div",
            properties: { className: ["mt-1"] },
            children: captionNodes,
          });
        }
        items.push({ ...item, threadId, eventId });
        seen.add(item.url);
      }
    }
    tree.children = result;
  });
}
