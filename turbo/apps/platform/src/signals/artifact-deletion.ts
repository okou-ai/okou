import { command, computed, state } from "ccstate";
import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import { resetSignal } from "./utils.ts";
import { artifactReferencesContract } from "@okouai/api-contracts/client/artifact-references";
import { artifactCatalogContract } from "@okouai/api-contracts/client/artifact-catalog";
import { toast } from "@okouai/ui/components/ui/sonner";
import { animationFrame } from "signal-timers";
import { accept } from "../lib/accept.ts";
import { i18n } from "../i18n/index.ts";
import { apiClient$, type ApiClientFactory } from "./api-client.ts";
import { authenticatedSessionKey$ } from "./auth.ts";
import {
  artifactCatalogReload$,
  reloadCatalog$,
} from "./artifacts-page/artifact-catalog-reload.ts";
import { closeArtifactCatalogPreview$ } from "./artifacts-page/artifact-catalog-signals.ts";
import { artifactLibraryViewport } from "./artifacts-page/artifact-library-viewport.ts";
import {
  libraryArtifactId$,
  sharedArtifactReference$,
} from "./artifacts-page/artifact-location.ts";
import {
  currentLeftThread$,
  currentRightThread$,
} from "./chat-page/chat-thread-pane-state.ts";
import { imagePanel$, readImageOwner$ } from "./chat-page/image-panel.ts";
import { closeDeletedThreadArtifact$ } from "./chat-page/panel-coordinator.ts";
import { toolPanel$ } from "./chat-page/tool-panel.ts";
import {
  detachedNavigateTo$,
  pathParams$,
  updatePanelParams$,
} from "./route.ts";

// A viewer can still read and download the artifact if management is unavailable.
async function ownedArtifact(
  client: ApiClientFactory,
  artifactId: string,
  sourceKind?: "shared-thread",
  signal?: AbortSignal,
) {
  const result = await accept(
    client(artifactCatalogContract).get({
      params: { artifactId },
      ...(sourceKind ? { query: { sourceKind } } : {}),
      fetchOptions: { cache: "no-store", signal },
    }),
    [200, 401, 403, 404],
    signal,
    { showErrorToast: false },
  );
  return result.status === 200 && result.body.accessRole !== "editor"
    ? result.body
    : null;
}

export const readOwnedFavorite$ = command(
  ({ get }, id: string, signal: AbortSignal) => {
    return ownedArtifact(get(apiClient$), id, undefined, signal);
  },
);

const selectedAttachment$ = computed((get) => {
  const image = get(imagePanel$);
  if (image) {
    return image.current?.artifactReads;
  }
  const tool = get(toolPanel$);
  const target = tool && get(tool.panel.target$);
  return target?.type === "artifact" && target.source.kind === "attachment"
    ? target.source.ref.artifactReads
    : undefined;
});

export const ownedAttachment$ = computed(async (get) => {
  const attachment = get(selectedAttachment$);
  if (!attachment) {
    return null;
  }
  const id = (await get(attachment.detail$))?.owner?.artifactId;
  return id ? ownedArtifact(get(apiClient$), id) : null;
});

export const ownedSharedArtifact$ = computed(async (get) => {
  if (!get(authenticatedSessionKey$)) {
    return null;
  }
  get(artifactCatalogReload$);
  const params = get(pathParams$);
  const client = get(apiClient$);
  if (params?.artifactShareId) {
    const owner = await accept(
      client(artifactReferencesContract).ownerArtifact({
        params: { reference: get(sharedArtifactReference$) },
        fetchOptions: { cache: "no-store" },
      }),
      [200, 401, 403, 404],
      undefined,
      { showErrorToast: false },
    );
    return owner.status === 200
      ? ownedArtifact(client, owner.body.artifactId)
      : null;
  }
  return params?.id
    ? ownedArtifact(client, String(params.id), "shared-thread")
    : null;
});

export type ArtifactDeletionOrigin = "row" | "sidebar" | "page";

export type DeletionTarget = Pick<ArtifactSummary, "id" | "title" | "kind"> & {
  readonly origin: ArtifactDeletionOrigin;
};

// A row can disappear on refresh while its confirmation stays open.
const target$ = state<DeletionTarget | null>(null);
export const deletionTarget$ = computed((get) => {
  return get(target$);
});

const resetConfirmation$ = resetSignal();
export const requestArtifactDeletion$ = command(
  (
    { set },
    { id, title, kind }: ArtifactSummary,
    origin: ArtifactDeletionOrigin,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    // Browsing the next image keeps the gallery panel mounted.
    const image = origin === "sidebar" ? set(readImageOwner$) : undefined;
    const owner = set(resetConfirmation$, image ?? signal);
    owner.throwIfAborted();
    set(target$, { id, title, kind, origin });
    owner.addEventListener(
      "abort",
      () => {
        set(target$, null);
      },
      { once: true },
    );
  },
);
export const closeArtifactDeletion$ = command(({ set }) => {
  set(resetConfirmation$);
});

export const deleteArtifact$ = command(
  async (
    { get, set },
    target: DeletionTarget,
    signal: AbortSignal,
    pageSignal: AbortSignal,
  ) => {
    const { id: artifactId, origin } = target;
    // The request belongs to this view. Focus restoration outlives the panel.
    await accept(
      get(apiClient$)(artifactCatalogContract).delete({
        params: { artifactId },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    if (get(target$) !== target) {
      return;
    }
    set(closeArtifactDeletion$);
    toast.success(
      i18n.t(($) => {
        return $.artifacts.deletion.success;
      }),
    );
    set(reloadCatalog$);
    if (origin === "page") {
      set(detachedNavigateTo$, "/artifacts");
      return;
    }
    const previewId = get(libraryArtifactId$);
    if (origin === "row" || previewId) {
      if (previewId === artifactId) {
        set(closeArtifactCatalogPreview$, pageSignal);
      }
      const viewport = artifactLibraryViewport();
      animationFrame(
        () => {
          viewport?.focus({ preventScroll: true });
        },
        { signal: pageSignal },
      );
      return;
    }
    const threadId = get(toolPanel$)?.threadId;
    const thread = [get(currentLeftThread$), get(currentRightThread$)].find(
      (candidate) => {
        return candidate?.threadId === threadId;
      },
    );
    if (thread && !pageSignal.aborted) {
      set(closeDeletedThreadArtifact$, thread, pageSignal);
    } else {
      set(updatePanelParams$, new URLSearchParams());
    }
  },
);
