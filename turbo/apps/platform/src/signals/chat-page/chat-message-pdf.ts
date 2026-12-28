import { saveAttachmentBlob$ } from "../attachment-lifetime.ts";
import { chatThreadPdfFilenameContract } from "@okouai/api-contracts/client/chat-thread-pdf-filename";
import { command, computed, type Computed } from "ccstate";
import type { Root } from "hast";
import {
  hasHtmlPreviewNodes,
  markdownImageSources,
} from "../../lib/message-pdf/assets.ts";

import { artifactDownloadType } from "../../lib/artifact-download-type.ts";
import { accept } from "../../lib/accept.ts";
import { generateMessagePdfBlob } from "../../lib/message-pdf/index.ts";
import { apiClient$ } from "../api-client.ts";
import { createObjectUrlResource } from "../object-url-resource.ts";
import { requiredAttachmentSource$ } from "../attachment-download-source.ts";
import { eventBodyPlan } from "./parse-body-blocks.ts";
import { createDeferredPromise, onRef } from "../utils.ts";
import { hasMermaidNodes, mermaidRuntime$ } from "../mermaid-diagram.ts";
import { cssTreeRuntime$ } from "../markdown-html-preview.ts";

/** Pass the committed DOM owner's lifetime directly to the click action. */
export class GenerateMessagePdfEvent extends Event {
  constructor(readonly generate: (signal: AbortSignal) => void) {
    super("okou:generate-message-pdf", { bubbles: true });
  }
}

export const messagePdfActionRef$ = onRef(
  command((_context, element: HTMLSpanElement, signal: AbortSignal) => {
    element.addEventListener(
      "okou:generate-message-pdf",
      (event) => {
        if (event instanceof GenerateMessagePdfEvent) {
          event.generate(signal);
        }
      },
      { signal },
    );
  }),
);

interface MessagePdfInput {
  readonly downloadNow?: boolean;
  readonly threadId: string;
  readonly eventIds: readonly string[];
  readonly contents: readonly string[];
  readonly trees: readonly Root[];
  readonly trigger: HTMLElement;
}

export const defaultMessagePdfFilename = "okou-message.pdf";

export const idlePdfFilename$ = computed((): string | undefined => {
  return undefined;
});

interface MessagePdfDownload {
  readonly filename$: Computed<Promise<string | undefined>>;
  readonly ref: (element: HTMLAnchorElement | null) => (() => void) | undefined;
}

const requestPdfFilename$ = command(
  async (
    { get },
    threadId: string,
    eventIds: readonly string[],
    signal: AbortSignal,
  ): Promise<string | undefined> => {
    const name = await accept(
      get(apiClient$)(chatThreadPdfFilenameContract).generate({
        params: { threadId },
        body: { eventIds: [...eventIds] },
        fetchOptions: { signal },
      }),
      [200],
      signal,
      { showErrorToast: false },
    );
    signal.throwIfAborted();
    return name.body ? `${name.body}.pdf` : undefined;
  },
);

const generatePdfContent$ = command(
  async (
    { get, set },
    input: Pick<MessagePdfInput, "contents" | "trees">,
    signal: AbortSignal,
  ): Promise<Blob> => {
    const cssTreeRuntime = input.trees.some(hasHtmlPreviewNodes)
      ? get(cssTreeRuntime$)
      : undefined;
    const cssTree = cssTreeRuntime ? await cssTreeRuntime : undefined;
    signal.throwIfAborted();
    const imageSources = new Set<string>();
    for (const tree of input.trees) {
      for (const source of markdownImageSources(tree, location.href, cssTree)) {
        if (!source.startsWith("data:")) {
          imageSources.add(source);
        }
      }
    }
    const imageUrls = new Map<string, string>();
    const fileCards = new Map<string, string>();
    for (const source of imageSources) {
      // Resolve under this click's access and cancellation, not a preview's
      // cached presigned URL, which may already have expired.
      const resource = await set(requiredAttachmentSource$, source, signal);
      if (resource.artifact) {
        const kind = artifactDownloadType(resource.artifact);
        if (kind !== "image" && kind !== "other") {
          fileCards.set(source, resource.artifact.filename);
          continue;
        }
      }
      imageUrls.set(source, resource.resourceUrl);
    }
    const sources = input.contents.map((content) => {
      return eventBodyPlan(content).treeSource;
    });
    const mermaidRuntime = input.trees.some(hasMermaidNodes)
      ? get(mermaidRuntime$)
      : undefined;
    const pdfCssTreeRuntime =
      cssTreeRuntime ??
      (sources.some((source) => {
        return source.includes("html-preview");
      })
        ? get(cssTreeRuntime$)
        : undefined);
    return await generateMessagePdfBlob(
      sources,
      {
        imageUrls,
        fileCards,
        htmlPreview: "chat",
        mermaidRuntime,
        cssTreeRuntime: pdfCssTreeRuntime,
      },
      signal,
    );
  },
);

/** The toolbar prepares a reusable download link. A Mac menu export also saves immediately. */
export const generateMessagePdf$ = command(
  async (
    { set },
    input: MessagePdfInput,
    signal: AbortSignal,
  ): Promise<MessagePdfDownload> => {
    signal.throwIfAborted();
    // The name can settle before the link mounts. Let the link own its
    // result, including a missing name or a failed suggestion.
    const filename = createDeferredPromise<string | undefined>(
      { rejection: "owner" },
      signal,
    );
    // A menu export uses the name available when the bytes are ready.
    // A later suggestion still updates the toolbar link for future downloads.
    let suggestedName: string | undefined;
    async function suggestName() {
      suggestedName = await set(
        requestPdfFilename$,
        input.threadId,
        input.eventIds,
        signal,
      );
      return suggestedName;
    }
    filename.resolve(suggestName());
    const blob = await set(generatePdfContent$, input, signal);
    signal.throwIfAborted();
    if (input.downloadNow) {
      set(
        saveAttachmentBlob$,
        blob,
        suggestedName ?? defaultMessagePdfFilename,
      );
    }
    const transferFocus =
      !input.downloadNow && document.activeElement === input.trigger;
    return {
      filename$: computed(() => {
        return filename.promise;
      }),
      // Acquire the URL only when the download link commits. Each attachment
      // gets its own resource, including a React Strict Mode reattachment.
      ref: (element) => {
        if (!element || signal.aborted) {
          return;
        }
        const resource = createObjectUrlResource(blob, signal);
        element.href = resource.url;
        if (
          transferFocus &&
          (document.activeElement === input.trigger ||
            document.activeElement === document.body)
        ) {
          element.focus();
        }
        return resource.release;
      },
    };
  },
);
