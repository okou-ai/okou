import { parseTrustedPlatformLink } from "./trusted-platform-url.ts";
import { command, state, type Command } from "ccstate";
import type { Element, Root, RootContent } from "hast";
import { SKIP, visit } from "unist-util-visit";
import { markdownCardKey } from "../../lib/markdown/pipeline.ts";
import type { MailDraftBatchCardSignalsRegistry } from "./mail-draft-batch.ts";
import type { MarkdownMailDraftBatchLink } from "./parse-body-blocks.ts";
import type { ChatEvent } from "./chat-event-types.ts";
import type { MarkdownCardRef } from "./markdown-card-ref.ts";
import {
  parseMailDraftUrl,
  type MailDraftCardSignalsRegistry,
} from "./mail-draft.ts";

export type MailCardAccess = Command<void, [AbortSignal | null]>;

// Scrolling and event notifications can have shorter lifetimes than the panel.
// Bind each lookup to the panel until its last occurrence leaves the window.
export function createMailCardWindow() {
  const window$ = state<{
    readonly signal: AbortSignal;
    readonly cards: ReadonlySet<MailCardAccess>;
  } | null>(null);
  const setup$ = command(({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(window$, { signal, cards: new Set<MailCardAccess>() });
    signal.addEventListener(
      "abort",
      () => {
        const current = get(window$);
        if (current?.signal === signal) {
          set(window$, null);
          for (const card$ of current.cards) {
            set(card$, null);
          }
        }
      },
      { once: true },
    );
  });
  const sync$ = command(
    (
      { get, set },
      events: readonly ChatEvent[],
      trees: ReadonlyMap<
        string,
        { readonly mailAccess?: readonly MailCardAccess[] }
      >,
    ) => {
      const current = get(window$);
      if (!current) {
        return;
      }
      const next = new Set<MailCardAccess>();
      for (const event of events) {
        const access = trees.get(event.id)?.mailAccess;
        if (access) {
          for (const card$ of access) {
            next.add(card$);
          }
        }
      }
      let changed = false;
      for (const card$ of current.cards) {
        if (!next.has(card$)) {
          set(card$, null);
          changed = true;
        }
      }
      for (const card$ of next) {
        if (!current.cards.has(card$)) {
          set(card$, current.signal);
          changed = true;
        }
      }
      if (changed) {
        set(window$, { signal: current.signal, cards: next });
      }
    },
  );
  return { setup$, sync$ };
}

interface MarkdownMailDraftBatchOptions {
  readonly registry: MailDraftBatchCardSignalsRegistry;
  readonly sourceLinks: readonly MarkdownMailDraftBatchLink[];
}

/** Keep inline mail links in place while sharing the cards' draft resources. */
export const embedMarkdownMailDrafts$ = command(
  (
    { set },
    tree: Root,
    registry: MailDraftCardSignalsRegistry,
    {
      registry: batchRegistry,
      sourceLinks: sourceBatchLinks,
    }: MarkdownMailDraftBatchOptions,
  ) => {
    const access: MailCardAccess[] = [];
    const batches = new Map<string, MarkdownMailDraftBatchLink[]>();
    for (const link of sourceBatchLinks) {
      const key = markdownCardKey(link.href);
      const occurrences = batches.get(key) ?? [];
      occurrences.push(link);
      batches.set(key, occurrences);
    }
    const standalone = new Map<
      Element,
      {
        card: Extract<MarkdownCardRef, { kind: "mail-draft-batch" }>;
        cardUrl: string;
      }
    >();
    visit(tree, "element", (node, _index, parent) => {
      const card = node.data?.card;
      if (card) {
        if (card.kind === "gmail-attachment") {
          access.push(card.signals.syncAccess$);
        } else if (card.kind === "mail-draft") {
          access.push(card.signals.bounceAccess.syncAccess$);
        }
        return SKIP;
      }
      if (node.tagName !== "a" || typeof node.properties.href !== "string") {
        return undefined;
      }
      const batch = batches.get(node.properties.href)?.shift();
      if (batch) {
        if (batch.descriptor) {
          const card = {
            kind: "mail-draft-batch" as const,
            signals: set(batchRegistry.register$, batch.descriptor.batchId),
          };
          // Marked may trim a URL's punctuation or normalize Unicode. Keep the
          // source descriptor and destination, not an accepted prefix of it.
          node.properties.href = batch.descriptor.originalUrl;
          if (
            batch.standalone &&
            parent?.type === "element" &&
            parent.tagName === "p" &&
            tree.children.includes(parent)
          ) {
            access.push(card.signals.syncPreview$);
            standalone.set(parent, { card, cardUrl: node.properties.href });
          } else {
            node.data = { ...node.data, card };
          }
        }
        return undefined;
      }
      const link = parseTrustedPlatformLink(node.properties.href);
      const descriptor = link && parseMailDraftUrl(link);
      if (descriptor) {
        const signals = set(registry.register$, descriptor);
        access.push(signals.bounceAccess.syncAccess$);
        node.data = {
          ...node.data,
          card: {
            kind: "mail-draft",
            signals,
          },
        };
      }
      return undefined;
    });

    // Nested list, table and prose anchors retain their Markdown position.
    tree.children = tree.children.map((node): RootContent => {
      const data = node.type === "element" ? standalone.get(node) : undefined;
      return data
        ? {
            type: "element",
            tagName: "div",
            properties: {},
            data,
            children: node.type === "element" ? node.children : [],
          }
        : node;
    });
    return access.length ? access : undefined;
  },
);
