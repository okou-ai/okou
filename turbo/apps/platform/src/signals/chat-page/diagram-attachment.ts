import type { ChatEventRow } from "@okouai/api-contracts/contracts/chat-event-rows";
import type { ArtifactRef } from "./thread-panel.ts";
import { panelParams } from "./panel-location.ts";
import { updatePanelParams$ } from "../route.ts";
import { chatEventFromRow } from "@okouai/api-contracts/contracts/chat-event-row-projection";
import { command, computed, state } from "ccstate";
import { EXIT, visit } from "unist-util-visit";
import { parseMarkdownTree } from "../../lib/markdown/pipeline.ts";
import { renderMermaidDiagramFile } from "../../lib/mermaid-renderer.ts";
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

function diagramSource(row: ChatEventRow, index: number) {
  const event = chatEventFromRow(row);
  if (event.eventType !== "output.message" || !event.content) {
    return;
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
  return code;
}

// A panel deep link works without a mounted chat. Only a cold database needs
// a catch-up. The caller owns the blob URL independently of the inline image.
export function createDiagramPanel(
  threadId: string,
  eventId: string,
  index: number,
) {
  const cached$ = createCachedChatEvent$(threadId, eventId);
  const svg$ = state<
    Pick<ArtifactRef, "url" | "filename" | "contentType"> | null | undefined
  >(undefined);
  const imageUrl$ = computed((get) => {
    return Promise.resolve(get(svg$)?.url ?? null);
  });
  const shareUrl$ = computed(() => {
    return Promise.resolve(null);
  });
  const ref$ = computed((get): Promise<ArtifactRef | null | undefined> => {
    const svg = get(svg$);
    return Promise.resolve(
      svg && {
        ...svg,
        kind: "image" as const,
        shareAvailable: false,
        imageUrl$,
        resourceUrl$: imageUrl$,
        shareUrl$,
      },
    );
  });
  const setup$ = command(async ({ get, set }, signal: AbortSignal) => {
    let row = await get(cached$);
    signal.throwIfAborted();
    if (!row) {
      [row] = await set(
        queryChatEventDatabase$,
        {
          dataKey: { kind: "chat-event", threadId },
          consistency: "catch-up",
          eventId,
        },
        signal,
      );
      signal.throwIfAborted();
    }
    const code = row && diagramSource(row, index);
    const file = code
      ? await renderMermaidDiagramFile(code, await get(mermaidRuntime$))
      : null;
    signal.throwIfAborted();
    set(
      svg$,
      file && {
        url: createObjectUrlResource(file, signal).url,
        filename: file.name,
        contentType: file.type,
      },
    );
  });
  return { ref$, setup$, reads: undefined };
}
