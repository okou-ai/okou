import { panelParams } from "./panel-location.ts";
import { updatePanelParams$ } from "../route.ts";
import { chatEventFromRow } from "@okouai/api-contracts/contracts/chat-event-row-projection";
import { command } from "ccstate";
import { EXIT, visit } from "unist-util-visit";
import { parseMarkdownTree } from "../../lib/markdown/pipeline.ts";
import { renderMermaidDiagramFile } from "../../lib/mermaid-renderer.ts";
import { mermaidRuntime$ } from "../mermaid-diagram.ts";
import { queryChatEventDatabase$ } from "../chat-database/signals.ts";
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

// A completed fence belongs to a message. Rebuild its SVG on the panel lifetime
// so closing the originating chat cannot revoke the expanded image.
export const resolveDiagram$ = command(
  async ({ get, set }, threadId: string, id: string, signal: AbortSignal) => {
    const match = /^diagram:(\d+):(.+)$/u.exec(id);
    const eventId = match?.[2];
    if (!eventId) {
      return;
    }
    const dataKey = { kind: "chat-event", threadId } as const;
    for (const consistency of ["cache-only", "catch-up"] as const) {
      const [row] = await set(
        queryChatEventDatabase$,
        { dataKey, consistency, eventId },
        signal,
      );
      signal.throwIfAborted();
      if (!row) {
        continue;
      }
      const event = chatEventFromRow(row);
      if (event.eventType !== "output.message" || !event.content) {
        return;
      }
      let index = Number(match[1]);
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
      let file: File | null = null;
      if (code) {
        const mermaid = await get(mermaidRuntime$);
        signal.throwIfAborted();
        file = await renderMermaidDiagramFile(code, mermaid);
        signal.throwIfAborted();
      }
      if (file) {
        return {
          url: createObjectUrlResource(file, signal).url,
          filename: file.name,
          contentType: file.type,
          shareAvailable: false,
        };
      }
      return;
    }
    return undefined;
  },
);
