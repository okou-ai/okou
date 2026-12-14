import { command, computed, state, type Command, type Computed } from "ccstate";
import { visit } from "unist-util-visit";
import type { Root } from "hast";

import {
  type HtmlPreviewBlock,
  createHtmlPreviewTemplate,
  htmlPreviewImageData,
  htmlPreviewWithBridge,
} from "../lib/markdown/html-preview.ts";
import { createAttachmentResourceUrl$ } from "./attachment-resource-url.ts";
import { createDeferredPromise, isNonArrayRecord, onRef } from "./utils.ts";

export interface MarkdownHtmlPreviewSignals {
  readonly block: HtmlPreviewBlock;
  readonly ready$: Computed<Promise<boolean>>;
  readonly frameRef$: Command<
    (() => void) | undefined,
    [HTMLIFrameElement | null]
  >;
}

declare module "hast" {
  interface Data {
    htmlPreviewSignals?: MarkdownHtmlPreviewSignals;
  }
}

function createMarkdownHtmlPreviewSignals(
  block: HtmlPreviewBlock,
  baseUrl: string,
): MarkdownHtmlPreviewSignals {
  const documentUrl = new URL(baseUrl, location.href).href;
  const template$ = computed(() => {
    return createHtmlPreviewTemplate(block, documentUrl);
  });
  const resources$ = computed((get) => {
    return get(template$).images.map((url) => {
      return {
        url,
        resourceUrl$: url.startsWith("data:")
          ? null
          : createAttachmentResourceUrl$(url),
      };
    });
  });
  const operation$ = state<Promise<void> | null>(null);
  const ready$ = computed(async (get) => {
    const operation = get(operation$);
    await operation;
    return operation !== null;
  });
  const load$ = command(
    async ({ get, set }, frame: HTMLIFrameElement, signal: AbortSignal) => {
      const replacements = new Map<string, string>();
      for (const resource of get(resources$)) {
        const url = resource.resourceUrl$
          ? await get(resource.resourceUrl$)
          : resource.url;
        signal.throwIfAborted();
        if (!url) {
          throw new Error("HTML preview image is unavailable");
        }
        replacements.set(resource.url, await htmlPreviewImageData(url, signal));
        signal.throwIfAborted();
      }
      const prepared = createHtmlPreviewTemplate(
        block,
        documentUrl,
        replacements,
      );
      const session = crypto.randomUUID();
      const loaded = createDeferredPromise<void>(
        { rejection: "owner" },
        signal,
      );
      const fail = () => {
        const error = new Error("HTML preview could not be laid out");
        if (!loaded.settled()) {
          loaded.reject(error);
        } else {
          const failed = createDeferredPromise<void>(
            { rejection: "owner" },
            signal,
          );
          set(operation$, failed.promise);
          failed.reject(error);
        }
      };
      window.addEventListener(
        "message",
        (event: MessageEvent<unknown>) => {
          const data = event.data;
          // Opaque frames all report origin "null": source and a fresh per-mount
          // token bind the receipt to this document, including after srcdoc changes.
          if (
            event.origin !== "null" ||
            event.source !== frame.contentWindow ||
            !isNonArrayRecord(data) ||
            data.session !== session
          ) {
            return;
          }
          if (data.type === "markdown-html-error") {
            fail();
            return;
          }
          if (data.type !== "markdown-html-height") {
            return;
          }
          if (
            typeof data.height !== "number" ||
            !Number.isInteger(data.height) ||
            data.height < 1 ||
            data.height > 16_000
          ) {
            fail();
            return;
          }
          const height = String(data.height);
          if (frame.height !== height) {
            frame.height = height;
          }
          if (!loaded.settled()) {
            loaded.resolve();
          }
        },
        { signal },
      );
      frame.srcdoc = htmlPreviewWithBridge(
        prepared.html,
        session,
        location.origin,
      );
      await loaded.promise;
      signal.throwIfAborted();
    },
  );
  const frameRef$ = onRef(
    command(async ({ set }, frame: HTMLIFrameElement, signal: AbortSignal) => {
      const operation = set(load$, frame, signal);
      set(operation$, operation);
      // The loadable owns failures; the mount waits without reporting them twice.
      await Promise.allSettled([operation]);
      signal.throwIfAborted();
    }),
  );
  return { block, ready$, frameRef$ };
}

export function embedMarkdownHtmlPreviews(tree: Root, baseUrl: string): void {
  visit(tree, "element", (node) => {
    if (node.data?.htmlPreview) {
      node.data.htmlPreviewSignals = createMarkdownHtmlPreviewSignals(
        node.data.htmlPreview,
        baseUrl,
      );
    }
  });
}
