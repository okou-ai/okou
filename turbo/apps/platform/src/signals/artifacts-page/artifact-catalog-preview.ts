import type { ArtifactDetail } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactChangedTopic } from "@okouai/api-contracts/validators/realtime";
import { command, computed, state, type Command, type Computed } from "ccstate";
import type { ArtifactCatalogSelection } from "./create-artifact-catalog-signals.ts";
import type { MermaidDiagramPreviewCommand } from "../mermaid-diagram.ts";
import { createMarkdownPreviewTree } from "../markdown-preview-tree.ts";
import { fetchPreviewText } from "../text-preview.ts";

import { setAblyPayloadLoop$ } from "../realtime.ts";
import { apiClient$ } from "../api-client.ts";
import { panelSession$ } from "../chat-page/panel-location.ts";
import {
  resolveArtifactSiteSidebarPreview,
  resolveSidebarPreview,
} from "../attachment-resource-url.ts";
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

/** Both sidebars subscribe to the selected artifact for the life of the panel. */
export function createCatalogPreviewSetup$(catalog: ArtifactCatalogSelection) {
  const refresh$ = command(async ({ get, set }, signal: AbortSignal) => {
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
    return detail;
  });
  const onArtifactChanged$ = command(
    async ({ set }, payload: unknown, signal: AbortSignal) => {
      signal.throwIfAborted();
      if (set(catalog.invalidateDetail$, payload)) {
        await set(refresh$, signal);
      }
      return false;
    },
  );
  return command(({ set }, signal: AbortSignal) => {
    set(
      setAblyPayloadLoop$,
      {
        scope: "member",
        topic: artifactChangedTopic,
        loopCommand$: onArtifactChanged$,
      },
      signal,
    );
    return set(refresh$, signal);
  });
}

/** Resource and text graphs shared by the page and thread catalog sidebars. */
export function createCatalogArtifactPreviewSignals(
  artifactCatalog: ArtifactCatalogSelection,
  openDiagram$: MermaidDiagramPreviewCommand,
  threadId?: string,
) {
  const internalReloadVersion$ = state(0);
  const reloadVersion$ = computed((get) => {
    return get(internalReloadVersion$);
  });
  const reloadPreview$ = command(({ set }) => {
    set(internalReloadVersion$, (version) => {
      return version + 1;
    });
  });
  const markdownBaseUrl$ = computed(async (get) => {
    const detail = await get(artifactCatalog.selectedArtifactDetail$);
    return detail ? artifactDetailPreview(detail).url : location.href;
  });
  const preview$ = computed(async (get) => {
    get(internalReloadVersion$);
    const detail = await get(artifactCatalog.selectedArtifactDetail$);
    if (!detail || detail.kind === "shared-thread") {
      return null;
    }
    const source = artifactDetailPreview(detail);
    // Library previews follow the public address. A chat keeps the running
    // iframe and updates its title link and share URL on rename.
    const url =
      threadId || "file" in detail
        ? source.url
        : currentHostedSiteUrl(source.url, get(hostedSiteUrlChanges$));
    if (detail.kind === "hosted-site" || detail.kind === "presentation") {
      return resolveArtifactSiteSidebarPreview(get(apiClient$), detail.id, url);
    }
    return resolveSidebarPreview(get(apiClient$), url, source.contentType);
  });
  return createSidebarPreview(
    preview$,
    markdownBaseUrl$,
    openDiagram$,
    threadId,
    { reloadPreview$, reloadVersion$ },
  );
}

export function createSidebarPreview(
  preview$: Computed<
    Promise<Awaited<ReturnType<typeof resolveSidebarPreview>> | null>
  >,
  markdownBaseUrl$: Computed<Promise<string>>,
  openDiagram$: MermaidDiagramPreviewCommand,
  threadId?: string,
  reload?: {
    readonly reloadPreview$: Command<void, []>;
    readonly reloadVersion$: Computed<number>;
  },
) {
  const artifactShareIdentity$ = computed(async (get) => {
    return (await get(preview$))?.artifactShareIdentity ?? null;
  });
  const resourceUrl$ = computed(async (get) => {
    return (await get(preview$))?.resourceUrl ?? null;
  });
  const imageUrl$ = computed(async (get) => {
    return (await get(preview$))?.imageUrl ?? null;
  });
  const shareUrl$ = computed(async (get) => {
    const url = (await get(preview$))?.shareUrl;
    return url ? currentHostedSiteUrl(url, get(hostedSiteUrlChanges$)) : null;
  });
  const text$ = computed(async (get) => {
    const reloadVersion = reload ? get(reload.reloadVersion$) : 0;
    const url = await get(resourceUrl$);
    if (!url) {
      throw new Error("Selected artifact preview is unavailable");
    }
    return fetchPreviewText(
      url,
      reloadVersion > 0 ? { cache: "no-store" } : undefined,
    );
  });
  return {
    resourceUrl$,
    artifactShareIdentity$,
    imageUrl$,
    shareUrl$,
    text$,
    markdownTree$: createMarkdownPreviewTree(text$, openDiagram$, threadId, {
      baseUrl: markdownBaseUrl$,
    }),
    ...(reload
      ? {
          reloadPreview$: reload.reloadPreview$,
          reloadVersion$: reload.reloadVersion$,
        }
      : {}),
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
