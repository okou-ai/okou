import { command, computed, state, type State } from "ccstate";
import type { Element, ElementContent, Root, RootContent } from "hast";
import { isSafeMediaUrl } from "../../lib/media-url.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";
import type { MarkdownCardRef } from "./markdown-card-ref.ts";

type Artifact = Extract<MarkdownCardRef, { kind: "artifact" }>;

interface MediaSource {
  readonly kind: "image" | "video";
  readonly url: string;
  readonly label: string;
  readonly card?: Artifact;
  readonly poster?: string;
}

interface Measurement {
  readonly url: string;
  readonly ratio: number;
  readonly status: "preview" | "ready" | "failed";
}

function createMeasurements() {
  // Keep a thumbnail's dimensions even after its row becomes a standalone
  // image and the strip unmounts. The active frame never resizes a group.
  const ratio$ = state(0);
  const display$ = state<Measurement | undefined>(undefined);
  return {
    ratio$: computed((get) => {
      return get(ratio$);
    }),
    rememberRatio$: command(({ get, set }, width: number, height: number) => {
      if (!get(ratio$) && width > 0 && height > 0) {
        set(ratio$, width / height);
      }
    }),
    display$: computed((get) => {
      return get(display$);
    }),
    measured$: command(
      (
        { get, set },
        url: string,
        width: number,
        height: number,
        preview = false,
      ) => {
        const current = get(display$);
        // A cached placeholder can finish after the selected frame.
        if (preview && current?.url === url && current.status !== "preview") {
          return;
        }
        if (width <= 0 || height <= 0) {
          const ratio = current?.url === url ? current.ratio : 0;
          set(display$, { url, ratio, status: "failed" });
          return;
        }
        set(display$, {
          url,
          ratio: width / height,
          status: preview ? "preview" : "ready",
        });
      },
    ),
  };
}

function createSelection(sequence$: State<number>) {
  const measurements = createMeasurements();
  const chosenAt$ = state(0);
  const outgoing$ = state<{ url: string; full: boolean } | null>(null);
  const start$ = state<{ x: number; y: number } | null>(null);
  const drag$ = state(0);
  const select$ = command(
    ({ get, set }, row: ChatMediaRow, index: number): void => {
      const target = row.items[index];
      const previous = row.items[row.index];
      if (target && previous && target !== previous) {
        set(target.selection.choose$);
        const loaded = get(measurements.display$);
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
    ...measurements,
    chosenAt$: computed((get) => {
      return get(chosenAt$);
    }),
    choose$: command(({ get, set }) => {
      const next = get(sequence$) + 1;
      set(sequence$, next);
      set(chosenAt$, next);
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
  readonly selection: ReturnType<typeof createSelection>;
}

export interface ChatMediaRow {
  readonly items: readonly ChatMedia[];
  readonly index: number;
  readonly selection: ReturnType<typeof createSelection>;
  readonly ratio: number;
}

export interface ChatMediaGallery {
  readonly items: readonly ChatMedia[];
  readonly rows$: ReturnType<typeof createRows>;
}

// New thumbnail measurements can move row boundaries after a click. Each
// row shows its most recently chosen item, or its first item by default.
function createRows(items: readonly ChatMedia[]) {
  return computed((get): ChatMediaRow[] => {
    const rows: ChatMediaRow[] = [];
    let start = 0;
    let anchor = 0;
    let narrowest = Infinity;
    let widest = 0;
    let latest = 0;
    let selected = 0;
    function append(end: number) {
      const first = items[start];
      if (first) {
        rows.push({
          items: items.slice(start, end),
          index: selected,
          selection: first.selection,
          ratio: anchor,
        });
      }
    }
    for (const [index, item] of items.entries()) {
      const ratio = get(item.selection.ratio$);
      if (ratio) {
        narrowest = Math.min(narrowest, ratio);
        widest = Math.max(widest, ratio);
        if (widest * 10 > narrowest * 11) {
          append(index);
          start = index;
          narrowest = ratio;
          widest = ratio;
          anchor = ratio;
          latest = 0;
          selected = 0;
        }
        anchor ||= ratio;
      }
      const chosenAt = get(item.selection.chosenAt$);
      if (chosenAt > latest) {
        latest = chosenAt;
        selected = index - start;
      }
    }
    append(items.length);
    return rows;
  });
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

export function createChatMediaGalleries(threadId: string) {
  // Selection belongs to this occurrence, including across streaming reparses.
  const sequence$ = state(0);
  const registry = createCardSignalsRegistry(
    (key: string) => {
      return key;
    },
    () => {
      return createSelection(sequence$);
    },
  );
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
            ordinal++;
            active = {
              type: "element",
              tagName: "div",
              properties: {},
              data: { mediaGallery: { items, rows$: createRows(items) } },
              children: [],
            };
            result.push(active);
          }
          // Keep original nodes discoverable by folded-work and artifact navigation.
          active.children.push(part);
          if (!seen.has(item.url)) {
            const selection = set(
              registry.register$,
              JSON.stringify([eventId, ordinal, item.url]),
            );
            items.push({ ...item, threadId, eventId, selection });
            seen.add(item.url);
          }
        }
      }
      return result;
    }
    tree.children = group(tree.children);
  });
}
