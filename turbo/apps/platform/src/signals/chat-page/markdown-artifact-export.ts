import { command } from "ccstate";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../external/feature-switch.ts";

import {
  hasHtmlPreviewNodes,
  markdownImageSources,
  preparePdfAssets,
} from "../../lib/message-pdf/assets.ts";
import { parseMessagePdfTree } from "../../lib/message-pdf/document.ts";
import { runDocumentExportWorker } from "../../lib/message-pdf/worker-client.ts";
import { generateMessagePdfBlob } from "../../lib/message-pdf/index.ts";
import { authenticatedWebFile } from "../../lib/message-url.ts";
import { fetchResource } from "../../lib/resource-fetch.ts";
import { triggerBlobDownload } from "../../views/okou-page/attachment-url.ts";
import { requiredAttachmentSource$ } from "../attachment-download-source.ts";
import { passArtifactPaywall$ } from "../okou-page/artifact-paywall.ts";
import { hasMermaidNodes, mermaidRuntime$ } from "../mermaid-diagram.ts";
import { cssTreeRuntime$ } from "../markdown-html-preview.ts";
import { openSettingsBillingPlansDialog$ } from "../okou-page/settings/settings-dialog.ts";

const MAX_MARKDOWN_EXPORT_BYTES = 5 * 1024 * 1024;

type MarkdownArtifactExportFormat = "pdf" | "docx";
type ResourceResolver = (
  url: string,
  signal: AbortSignal,
) => Promise<{ readonly resourceUrl: string }>;

interface MarkdownArtifactExportInput {
  readonly filename: string;
  readonly url: string;
  readonly format: MarkdownArtifactExportFormat;
}

function exportFilename(
  filename: string,
  format: MarkdownArtifactExportFormat,
): string {
  const safeBase = filename.trim().replace(/[\\/]/g, "-");
  const base =
    safeBase.replace(/\.[^/.]+$/u, "").replace(/^\.+/u, "") || "document";
  return `${base}.${format}`;
}

async function readResponseText(
  response: Response,
  signal: AbortSignal,
): Promise<string> {
  const contentLength = response.headers.get("content-length");
  if (
    contentLength &&
    /^\d+$/u.test(contentLength) &&
    Number(contentLength) > MAX_MARKDOWN_EXPORT_BYTES
  ) {
    throw new Error("Markdown file is too large to export");
  }
  if (!response.body) {
    return "";
  }
  const chunks: Uint8Array[] = [];
  let received = 0;
  for await (const chunk of response.body) {
    signal.throwIfAborted();
    received += chunk.byteLength;
    if (received > MAX_MARKDOWN_EXPORT_BYTES) {
      throw new Error("Markdown file is too large to export");
    }
    chunks.push(chunk);
  }
  signal.throwIfAborted();
  const bytes = new Uint8Array(received);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return new TextDecoder("utf-8").decode(bytes);
}

async function readMarkdownSource(
  url: string,
  signal: AbortSignal,
): Promise<{ source: string; baseUrl: string }> {
  const response = await fetchResource(
    url,
    {
      cache: "no-store",
      mode: "cors",
      referrerPolicy: "no-referrer",
    },
    signal,
  );
  if (!response.ok) {
    throw new Error(`Markdown source could not be loaded (${response.status})`);
  }
  return {
    source: await readResponseText(response, signal),
    baseUrl: url,
  };
}

function safeHttpUrl(value: string, baseUrl: string): string | undefined {
  if (!URL.canParse(value, baseUrl)) {
    return undefined;
  }
  const url = new URL(value, baseUrl);
  if (
    !["http:", "https:"].includes(url.protocol) ||
    url.username ||
    url.password
  ) {
    return undefined;
  }
  return url.href;
}

async function resolveImageUrls(
  sources: readonly string[],
  baseUrl: string,
  resolveResource: ResourceResolver,
  signal: AbortSignal,
): Promise<Map<string, string>> {
  const imageUrls = new Map<string, string>();
  for (const source of sources) {
    signal.throwIfAborted();
    const url = safeHttpUrl(source, baseUrl);
    if (!url) {
      // Data URLs are read directly by the renderer. Other schemes are passed
      // to its URL validator, which rejects them without making a request.
      imageUrls.set(source, source);
      continue;
    }
    const resource = await resolveResource(url, signal);
    imageUrls.set(source, resource.resourceUrl);
  }
  return imageUrls;
}

export const downloadMarkdownArtifact$ = command(
  async (
    { get, set },
    input: MarkdownArtifactExportInput,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    if (
      !authenticatedWebFile(input.url) &&
      !(await set(passArtifactPaywall$, "artifact_export", signal))
    ) {
      return;
    }
    const resource = await set(requiredAttachmentSource$, input.url, signal);
    if (resource.kind === "paywalled") {
      await set(openSettingsBillingPlansDialog$, "artifact_export", signal);
      return;
    }
    const { source, baseUrl } = await readMarkdownSource(
      resource.resourceUrl,
      signal,
    );
    const documentUrl = new URL(input.url, location.href).href;
    const resolveResource: ResourceResolver = (url, resourceSignal) => {
      return set(requiredAttachmentSource$, url, resourceSignal);
    };
    const htmlPreview =
      input.format === "pdf" &&
      (await get(featureSwitches$))[FeatureSwitchKey.MarkdownHtmlPreview] &&
      "report";
    signal.throwIfAborted();
    const tree = parseMessagePdfTree(source, htmlPreview);
    const cssTreeRuntime = hasHtmlPreviewNodes(tree)
      ? get(cssTreeRuntime$)
      : undefined;
    const cssTree = cssTreeRuntime ? await cssTreeRuntime : undefined;
    signal.throwIfAborted();
    const imageUrls = await resolveImageUrls(
      markdownImageSources(tree, documentUrl, cssTree),
      baseUrl,
      resolveResource,
      signal,
    );
    signal.throwIfAborted();
    const mermaidRuntime = hasMermaidNodes(tree)
      ? get(mermaidRuntime$)
      : undefined;
    const blob =
      input.format === "pdf"
        ? await generateMessagePdfBlob(
            [source],
            { imageUrls, htmlPreview, mermaidRuntime, cssTreeRuntime },
            signal,
            htmlPreview ? documentUrl : baseUrl,
          )
        : await runDocumentExportWorker(
            {
              kind: "docx",
              input: {
                source,
                assets: await preparePdfAssets(tree, imageUrls, signal, {
                  ...(mermaidRuntime ? { mermaidRuntime } : {}),
                  ...(cssTreeRuntime ? { cssTreeRuntime } : {}),
                }),
                baseUrl,
              },
            },
            signal,
          );
    triggerBlobDownload(
      blob,
      exportFilename(input.filename, input.format),
      signal,
    );
  },
);
