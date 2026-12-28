import type { ChatEventRow } from "@okouai/api-contracts/contracts/chat-event-rows";
import type { ArtifactRef } from "./thread-panel.ts";
import { panelParams } from "./panel-location.ts";
import { updatePanelParams$ } from "../route.ts";
import { chatEventFromRow } from "@okouai/api-contracts/contracts/chat-event-row-projection";
import { command, computed, state } from "ccstate";
import { EXIT, visit } from "unist-util-visit";
import { parseMarkdownTree } from "../../lib/markdown/pipeline.ts";
import type { MermaidLiteApi } from "@okouai/mermaid-lite";
import {
  diagramFileMetadata,
  renderMermaidDiagramFile,
} from "../../lib/mermaid-renderer.ts";
import { mermaidRuntime$ } from "../mermaid-diagram.ts";
import {
  createCachedChatEvent$,
  queryChatEventDatabase$,
} from "../chat-database/signals.ts";
import { createObjectUrlResource } from "../object-url-resource.ts";
import { prepareNarrowPanelScroll$ } from "./chat-layout.ts";

export function diagramPreview(
  threadId: string,
  eventId: string,
  index: number,
) {
  return command(({ set }) => {
    set(prepareNarrowPanelScroll$);
    set(
      updatePanelParams$,
      panelParams({
        type: "attachment",
        threadId,
        attachmentId: `diagram:${index}:${eventId}`,
      }),
    );
  });
}

async function renderDiagram(
  row: ChatEventRow,
  index: number,
  runtime: Promise<MermaidLiteApi>,
) {
  const event = chatEventFromRow(row);
  if (event.eventType !== "output.message" || !event.content) {
    return null;
  }
  let code: string | undefined;
  visit(
    parseMarkdownTree(event.content, { math: true, mermaid: true }),
    "element",
    (node) => {
      if (node.data?.mermaid && index-- === 0) {
        code = node.data.mermaid.code;
        return EXIT;
      }
      return undefined;
    },
  );
  return code ? renderMermaidDiagramFile(code, await runtime) : null;
}

// A panel deep link works without a mounted chat. Only a cold database needs
// a catch-up. The caller owns the blob URL independently of the inline image.
export function createDiagramPanel(
  threadId: string,
  eventId: string,
  index: number,
) {
  const cached$ = createCachedChatEvent$(threadId, eventId);
  const file$ = computed(async (get) => {
    const row = await get(cached$);
    return row ? renderDiagram(row, index, get(mermaidRuntime$)) : undefined;
  });

  const internalReloadVersion$ = state(0);
  const reloadVersion$ = computed((get) => {
    return get(internalReloadVersion$);
  });
  const reloadPreview$ = command(({ set }) => {
    set(internalReloadVersion$, (version) => {
      return version + 1;
    });
  });
  const objectUrl$ = state<string | null | undefined>(undefined);
  const imageUrl$ = computed((get) => {
    return Promise.resolve(get(objectUrl$) ?? null);
  });
  const shareUrl$ = computed(() => {
    return Promise.resolve(null);
  });
  const ref$ = computed((get): Promise<ArtifactRef | null | undefined> => {
    const url = get(objectUrl$);
    return Promise.resolve(
      typeof url === "string"
        ? {
            ...diagramFileMetadata,
            url,
            kind: "image" as const,
            shareAvailable: false,
            imageUrl$,
            resourceUrl$: imageUrl$,
            shareUrl$,
            reloadPreview$,
            reloadVersion$,
          }
        : url,
    );
  });
  const setup$ = command(async ({ get, set }, signal: AbortSignal) => {
    let file = await get(file$);
    signal.throwIfAborted();
    if (file === undefined) {
      const [row] = await set(
        queryChatEventDatabase$,
        {
          dataKey: { kind: "chat-event", threadId },
          consistency: "catch-up",
          eventId,
        },
        signal,
      );
      signal.throwIfAborted();
      file = row ? await renderDiagram(row, index, get(mermaidRuntime$)) : null;
      signal.throwIfAborted();
    }
    set(objectUrl$, file ? createObjectUrlResource(file, signal).url : null);
  });
  return { ref$, setup$, reads: undefined };
}
