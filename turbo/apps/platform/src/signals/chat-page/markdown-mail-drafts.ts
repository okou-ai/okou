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

export type MailCardAccess = Command<void, [visible: boolean]>;

// Duplicate links share one card. Leave its request alone until the last
// occurrence scrolls out of the transcript.
export function createMailCardVisibility() {
  const visible$ = state<ReadonlySet<MailCardAccess>>(new Set());
  return command(
    (
      { get, set },
      events: readonly ChatEvent[],
      trees: ReadonlyMap<
        string,
        { readonly mailAccess?: readonly MailCardAccess[] }
      >,
    ) => {
      const previous = get(visible$);
      const next = new Set(
        events.flatMap((event) => {
          return trees.get(event.id)?.mailAccess ?? [];
        }),
      );
      if (!previous.size && !next.size) {
        return;
      }
      for (const card$ of previous) {
        if (!next.has(card$)) {
          set(card$, false);
        }
      }
      for (const card$ of next) {
        if (!previous.has(card$)) {
          set(card$, true);
        }
      }
      set(visible$, next);
    },
  );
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
          access.push(card.signals.setVisible$);
        } else if (card.kind === "mail-draft") {
          access.push(card.signals.setCardVisible$);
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
            access.push(card.signals.setPreviewVisible$);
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
        access.push(signals.setCardVisible$);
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
