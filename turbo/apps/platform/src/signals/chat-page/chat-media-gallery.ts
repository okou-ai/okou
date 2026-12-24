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
}

interface Display {
  readonly url: string;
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
  const selectedUrl$ = state<string | undefined>(undefined);
  const display$ = state<Display | undefined>(undefined);
  const thumbnailRatios$ = state<ReadonlyMap<string, number>>(new Map());
  const outgoing$ = state<{ url: string; full: boolean } | null>(null);
  const start$ = state<{ x: number; y: number } | null>(null);
  const drag$ = state(0);
  const select$ = command(
    ({ get, set }, row: ChatMediaRow, index: number): void => {
      const target = row.items[index];
      const previous = row.items[row.index];
      if (target && previous && target !== previous) {
        set(selectedUrl$, target.url);
        const loaded = get(display$);
        // Revisiting a failed item starts a fresh load, even after a video
        // whose metadata no longer updates the gallery state.
        if (loaded?.status === "failed") {
          set(display$, undefined);
        }
        const immediate = window.matchMedia(
          "(prefers-reduced-motion: reduce)",
        ).matches;
        set(
          outgoing$,
          immediate
            ? null
            : {
                url: previous.url,
                full: loaded?.url === previous.url && loaded.status === "ready",
              },
        );
      }
      set(start$, null);
      set(drag$, 0);
    },
  );
  return {
    selectedUrl$: computed((get) => {
      return get(selectedUrl$);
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
    display$: computed((get) => {
      return get(display$);
    }),
    setDisplay$: command(({ set }, display: Display) => {
      set(display$, display);
    }),
    outgoing$: computed((get) => {
      return get(outgoing$);
    }),
    select$,
    exited$: command(({ get, set }, url: string) => {
      if (get(outgoing$)?.url === url) {
        set(outgoing$, null);
      }
    }),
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

export function createChatMediaGalleries(threadId: string) {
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
      let narrowest = 0;
      let widest = 0;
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
            seen.clear();
            result.push(part);
            continue;
          }
          if (seen.has(item.url)) {
            active?.children.push(part);
            continue;
          }
          // Compare the whole run, not just the previous pair. Untitled
          // legacy media share a stable frame even as thumbnails arrive.
          const ratio = item.ratio ? galleryFrameRatio(item.ratio) : 0;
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
          items.push({ ...item, threadId, eventId });
          seen.add(item.url);
        }
      }
      return result;
    }
    tree.children = group(tree.children);
  });
}
