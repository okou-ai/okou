import type { ArtifactDetail } from "@okouai/api-contracts/contracts/artifact-catalog";
import { command, computed } from "ccstate";
import type { ArtifactCatalogSelection } from "./create-artifact-catalog-signals.ts";
import type { MermaidDiagramPreviewCommand } from "../mermaid-diagram.ts";
import { createMarkdownPreviewTree } from "../markdown-preview-tree.ts";
import { fetchPreviewText, type TextPreviewContent } from "../text-preview.ts";

import { apiClient$ } from "../api-client.ts";
import { panelSession$ } from "../chat-page/panel-location.ts";
import { resolveCatalogPreview } from "../attachment-resource-url.ts";
import {
  currentHostedSiteUrl,
  hostedSiteUrlChanges$,
} from "../hosted-site-url-changes.ts";
import { publicAttachmentUrl } from "../../views/okou-page/attachment-url.ts";
import {
  classifyChatAttachment,
  type BodyPreviewKind,
} from "../chat-page/parse-body-blocks.ts";
import { selectArtifactPreviewSessions$ } from "../artifact-preview-sessions.ts";

interface ArtifactDetailPreview {
  readonly kind: BodyPreviewKind;
  readonly url: string;
  readonly filename: string;
  readonly contentType: string;
  readonly artifactKind?: "hosted-site" | "presentation-html";
}

/** Opening and publication notifications select the same preview-owned session. */
export function createCatalogPreviewSessionsRefresh$(
  catalog: ArtifactCatalogSelection,
) {
  return command(async ({ get, set }, signal: AbortSignal) => {
    const ownerSignal = get(panelSession$)?.signal;
    if (!ownerSignal || ownerSignal.aborted) {
      return;
    }
    const detail = await get(catalog.selectedArtifactDetail$);
    signal.throwIfAborted();
    if (!detail || ownerSignal.aborted) {
      return;
    }
    const url = artifactDetailPreview(detail).url;
    set(
      selectArtifactPreviewSessions$,
      "sidebar",
      {
        url,
        artifactId: detail.id,
        managementAvailable:
          detail.accessRole !== "editor" && detail.isOwner !== false,
        favoriteTarget:
          "isOwner" in detail ? { artifactId: detail.id } : undefined,
        fileId: "file" in detail ? detail.file.id : undefined,
      },
      ownerSignal,
    );
  });
}

/** Resource and text graphs shared by the page and thread catalog sidebars. */
export function createCatalogArtifactPreviewSignals(
  artifactCatalog: ArtifactCatalogSelection,
  openDiagram$: MermaidDiagramPreviewCommand,
  threadId?: string,
) {
  const markdownBaseUrl$ = computed(async (get) => {
    const detail = await get(artifactCatalog.selectedArtifactDetail$);
    return detail ? artifactDetailPreview(detail).url : location.href;
  });
  const preview$ = computed(async (get) => {
    const detail = await get(artifactCatalog.selectedArtifactDetail$);
    if (!detail || detail.kind === "shared-thread") {
      return null;
    }
    const source = artifactDetailPreview(detail);
    const url =
      "file" in detail
        ? source.url
        : currentHostedSiteUrl(source.url, get(hostedSiteUrlChanges$));
    return resolveCatalogPreview(get(apiClient$), url, source.contentType);
  });
  const resourceUrl$ = computed(async (get) => {
    return (await get(preview$))?.resourceUrl ?? null;
  });
  const imageUrl$ = computed(async (get) => {
    return (await get(preview$))?.imageUrl ?? null;
  });
  const shareUrl$ = computed(async (get) => {
    return (await get(preview$))?.shareUrl ?? null;
  });
  // Metadata notifications may rename a file without changing its bytes.
  // Scope the text read to this visit, and replace it on a new file revision.
  const readText$ = computed((get) => {
    get(panelSession$);
    let body: { fileId: string; text: Promise<TextPreviewContent> } | undefined;
    return (fileId: string, url: string) => {
      if (body?.fileId !== fileId) {
        body = { fileId, text: fetchPreviewText(url) };
      }
      return body.text;
    };
  });
  const text$ = computed(async (get) => {
    const readText = get(readText$);
    const [detail, url] = await Promise.all([
      get(artifactCatalog.selectedArtifactDetail$),
      get(resourceUrl$),
    ]);
    if (!url || !detail || !("file" in detail)) {
      throw new Error("Selected artifact preview is unavailable");
    }
    return readText(detail.file.id, url);
  });
  return {
    resourceUrl$,
    imageUrl$,
    shareUrl$,
    text$,
    markdownTree$: createMarkdownPreviewTree(text$, openDiagram$, threadId, {
      baseUrl: markdownBaseUrl$,
    }),
  };
}

/** One preview descriptor shared by the catalog dialog and sidebars. */
export function artifactDetailPreview(
  detail: ArtifactDetail,
): ArtifactDetailPreview {
  if (detail.kind === "shared-thread") {
    return {
      kind: "html",
      url: new URL(
        `/share/threads/${encodeURIComponent(detail.sharedThread.id)}`,
        window.location.origin,
      ).toString(),
      filename: detail.title,
      contentType: "text/html",
    };
  }
  if (detail.kind === "hosted-site" || detail.kind === "presentation") {
    return {
      kind: "html",
      url: detail.site.url,
      filename: detail.title,
      contentType: "text/html",
      artifactKind:
        detail.kind === "presentation" ? "presentation-html" : "hosted-site",
    };
  }
  return {
    kind: classifyChatAttachment({
      filename: detail.file.filename,
      url: detail.file.url,
      contentType: detail.file.contentType,
    }),
    url: publicAttachmentUrl(detail.file.url),
    filename: detail.file.filename,
    contentType: detail.file.contentType,
  };
}
