import { artifactAccessContract } from "@okouai/api-contracts/client/artifact-access";
import { command, computed, state } from "ccstate";
import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import { resetSignal } from "./utils.ts";
import { artifactReferencesContract } from "@okouai/api-contracts/client/artifact-references";
import {
  artifactTitles$,
  reconcileDirectory$,
} from "./artifacts-page/owned-artifacts.ts";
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
import {
  imageGallery$,
  imageLocation$,
  selectGalleryEntry,
} from "./chat-page/image-panel.ts";
import { closeDeletedThreadArtifact$ } from "./chat-page/panel-coordinator.ts";
import {
  closeLightboxWithDialogExit$,
  lightboxUrl$,
} from "./okou-page/attachment-chips.ts";
import { toolPanel$ } from "./chat-page/tool-panel.ts";
import {
  detachedNavigateTo$,
  panelSearchParams$,
  pathParams$,
  navigatePanel$,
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

export const ownedAttachment$ = computed(async (get) => {
  const location = get(imageLocation$);
  const gallery = location ? get(imageGallery$) : null;
  const attachment = location
    ? gallery
      ? selectGalleryEntry(await gallery, location.imageId).current
          ?.artifactReads
      : undefined
    : get(toolPanel$)?.panel.attachment?.reads;
  if (!attachment) {
    return null;
  }
  const id = (await get(attachment.detail$))?.owner?.artifactId;
  return id ? ownedArtifact(get(apiClient$), id) : null;
});

export const ownedDialogImage$ = computed(async (get) => {
  const preview = get(lightboxUrl$);
  if (!preview?.gallery || !preview.artifactReads) {
    return null;
  }
  const id = (await get(preview.artifactReads.detail$))?.owner?.artifactId;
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

export type ArtifactActionOrigin =
  "row" | "sidebar" | "dialog" | "page" | "workspace";

export type ArtifactActionTarget = Pick<
  ArtifactSummary,
  "id" | "title" | "kind"
> & {
  readonly action: "delete" | "rename";
  readonly origin: ArtifactActionOrigin;
};

// A row can disappear on refresh while its confirmation stays open.
const target$ = state<ArtifactActionTarget | null>(null);
export const artifactActionTarget$ = computed((get) => {
  return get(target$);
});

const resetConfirmation$ = resetSignal();
export const requestArtifactAction$ = command(
  (
    { get, set },
    action: ArtifactActionTarget["action"],
    { id, title, kind }: ArtifactSummary,
    origin: ArtifactActionOrigin,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const owner = set(resetConfirmation$, signal);
    owner.throwIfAborted();
    set(target$, {
      id,
      title: get(artifactTitles$).get(id)?.title ?? title,
      kind,
      origin,
      action,
    });
    owner.addEventListener(
      "abort",
      () => {
        set(target$, null);
      },
      { once: true },
    );
  },
);
export const closeArtifactAction$ = command(({ set }) => {
  set(resetConfirmation$);
});

export const renameArtifact$ = command(
  async (
    { get, set },
    target: ArtifactActionTarget,
    title: string,
    signal: AbortSignal,
  ) => {
    if (title.trim() === target.title) {
      set(closeArtifactAction$);
      return;
    }
    await accept(
      get(apiClient$)(artifactAccessContract).rename({
        params: { artifactId: target.id },
        body: { title },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    if (get(target$) === target) {
      set(closeArtifactAction$);
    }
    set(reconcileDirectory$);
    set(reloadCatalog$);
  },
);

export const deleteArtifact$ = command(
  async (
    { get, set },
    target: ArtifactActionTarget,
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
    set(closeArtifactAction$);
    toast.success(
      i18n.t(($) => {
        return $.artifacts.deletion.success;
      }),
    );
    set(reloadCatalog$);
    set(reconcileDirectory$);
    if (origin === "dialog") {
      set(closeLightboxWithDialogExit$, pageSignal);
      return;
    }
    if (origin === "workspace") {
      if (get(panelSearchParams$).get("pnl_artifactId") === artifactId) {
        set(navigatePanel$, new URLSearchParams());
      }
      return;
    }
    if (origin === "page") {
      set(detachedNavigateTo$, "/artifacts");
      return;
    }
    if (origin === "row" || get(libraryArtifactId$)) {
      if (origin === "sidebar") {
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
      set(navigatePanel$, new URLSearchParams());
    }
  },
);
