import {
  artifactCatalogReload$,
  reloadCatalog$,
} from "./artifacts-page/artifact-catalog-reload.ts";
import { command, computed, state, type Computed } from "ccstate";
import type { CatalogArtifactDetail } from "./artifacts-page/create-artifact-catalog-signals.ts";
import type { MessageArtifactRead } from "./chat-page/chat-artifact-preview.ts";
import { artifactReferencesContract } from "@okouai/api-contracts/client/artifact-references";
import { artifactCatalogContract } from "@okouai/api-contracts/client/artifact-catalog";
import type {
  ArtifactDetail,
  ArtifactSummary,
} from "@okouai/api-contracts/contracts/artifact-catalog";
import { toast } from "@okouai/ui/components/ui/sonner";

import { accept } from "../lib/accept.ts";
import { i18n } from "../i18n/index.ts";
import { apiClient$ } from "./api-client.ts";
import { onRef, resetSignal } from "./utils.ts";
import { authenticatedSessionKey$ } from "./auth.ts";
export type ArtifactDeletionSourceKind = "shared-thread" | "reference";

interface ArtifactDeletionIdentity {
  readonly artifactId: string;
  readonly sourceKind?: ArtifactDeletionSourceKind;
  readonly catalogDetail$?: Computed<Promise<CatalogArtifactDetail | null>>;
}
export type ArtifactDeletionSource =
  ArtifactDeletionIdentity | MessageArtifactRead;

export interface ArtifactDeletionRequest {
  readonly target: ArtifactSummary;
  readonly trigger: HTMLElement;
}

export const emptyArtifactDeletionDetail$ = computed(() => {
  return Promise.resolve<ArtifactDetail | null>(null);
});

const internalViewport$ = state<HTMLElement | null>(null);
export const artifactCatalogViewport$ = computed((get) => {
  return get(internalViewport$);
});

export const artifactCatalogViewportRef$ = onRef(
  command(({ get, set }, element: HTMLElement, signal: AbortSignal) => {
    set(internalViewport$, element);
    signal.addEventListener(
      "abort",
      () => {
        if (get(internalViewport$) === element) {
          set(internalViewport$, null);
        }
      },
      { once: true },
    );
  }),
);

export const deleteOwnedArtifact$ = command(
  async ({ get, set }, artifactId: string, signal: AbortSignal) => {
    await accept(
      get(apiClient$)(artifactCatalogContract).delete({
        params: { artifactId },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    toast.success(
      i18n.t(($) => {
        return $.artifacts.deletion.success;
      }),
    );
    set(reloadCatalog$);
  },
);

export function createArtifactDeletion(
  identity$: Computed<
    ArtifactDeletionIdentity | null | Promise<ArtifactDeletionIdentity | null>
  >,
  surface: "dialog" | "sidebar" | "page" | "catalog-row",
) {
  const detail$ = computed(async (get) => {
    const identity = await get(identity$);
    if (!identity) {
      return null;
    }
    if (identity.catalogDetail$) {
      const detail = await get(identity.catalogDetail$);
      return detail?.id === identity.artifactId &&
        detail.accessRole !== "editor" &&
        detail.isOwner !== false
        ? detail
        : null;
    }
    // Shared pages need an owner-scoped read to resolve the catalog ID.
    get(artifactCatalogReload$);
    if (surface === "page" && !get(authenticatedSessionKey$)) {
      return null;
    }
    const { artifactId, sourceKind } = identity;
    const createClient = get(apiClient$);
    // Ownership is a background capability check. A failure keeps Delete
    // unavailable and must not interrupt another preview.
    let catalogId = artifactId;
    if (sourceKind === "reference") {
      const owner = await accept(
        createClient(artifactReferencesContract).ownerArtifact({
          params: { reference: artifactId },
          fetchOptions: { cache: "no-store" },
        }),
        [200, 401, 403, 404],
        undefined,
        { showErrorToast: false },
      );

      if (owner.status !== 200) {
        return null;
      }
      catalogId = owner.body.artifactId;
    }
    const result = await accept(
      createClient(artifactCatalogContract).get({
        params: { artifactId: catalogId },
        ...(sourceKind && sourceKind !== "reference"
          ? { query: { sourceKind } }
          : {}),
        fetchOptions: { cache: "no-store" },
      }),
      [200, 401, 403, 404],
      undefined,
      { showErrorToast: false },
    );

    return result.status === 200 && result.body.accessRole !== "editor"
      ? result.body
      : null;
  });
  const pending$ = state<ArtifactDeletionRequest | null>(null);
  const cancelledTrigger$ = state<HTMLElement | null>(null);
  return {
    detail$,
    pending$: computed((get) => {
      return get(pending$);
    }),
    request$: command(
      ({ set }, target: ArtifactSummary, trigger: HTMLElement) => {
        set(cancelledTrigger$, null);
        set(pending$, { target, trigger });
      },
    ),
    clear$: command(({ set }) => {
      set(pending$, null);
    }),
    cancel$: command(({ get, set }) => {
      set(cancelledTrigger$, get(pending$)?.trigger ?? null);
      set(pending$, null);
    }),
    finalFocus$: command(({ get, set }) => {
      const trigger = get(cancelledTrigger$);
      set(cancelledTrigger$, null);
      if (trigger?.isConnected) {
        return trigger;
      }
      return surface === "page" ? false : (get(internalViewport$) ?? false);
    }),
  };
}

function createPreviewDeletionScope(surface: "dialog" | "sidebar" | "page") {
  const menuTrigger$ = state<HTMLButtonElement | null>(null);
  const menuTriggerRef$ = onRef(
    command(({ get, set }, element: HTMLButtonElement, signal: AbortSignal) => {
      set(menuTrigger$, element);
      signal.addEventListener(
        "abort",
        () => {
          if (get(menuTrigger$) === element) {
            set(menuTrigger$, null);
          }
        },
        { once: true },
      );
    }),
  );
  const source$ = state<ArtifactDeletionSource | null>(null);
  const identity$ = computed(
    async (get): Promise<ArtifactDeletionIdentity | null> => {
      const source = get(source$);
      if (!source || "artifactId" in source) {
        return source;
      }
      const artifactId = (await get(source))?.owner?.artifactId;
      return artifactId ? { artifactId } : null;
    },
  );
  const deletion = createArtifactDeletion(identity$, surface);
  const resetSelection$ = resetSignal();
  const select$ = command(
    (
      { set },
      source: ArtifactDeletionSource | null,
      parentSignal: AbortSignal,
    ) => {
      parentSignal.throwIfAborted();
      const signal = set(resetSelection$, parentSignal);
      if (!source) {
        return;
      }
      set(source$, source);
      signal.addEventListener(
        "abort",
        () => {
          set(source$, null);
          set(deletion.clear$);
        },
        { once: true },
      );
    },
  );
  const requestFromMenu$ = command(
    async ({ get, set }, signal: AbortSignal) => {
      const source = get(source$);
      const trigger = get(menuTrigger$);
      if (!source || !trigger) {
        return;
      }
      const detail = await get(deletion.detail$);
      signal.throwIfAborted();
      if (detail && get(source$) === source && get(menuTrigger$) === trigger) {
        // The menu item unmounts on selection. Restore focus to its trigger.
        set(deletion.request$, detail, trigger);
      }
    },
  );
  return {
    ...deletion,
    source$: computed((get) => {
      return get(source$);
    }),
    identity$,
    select$,
    menuTriggerRef$,
    requestFromMenu$,
  };
}

// Each preview surface owns its selected artifact; no URL cache.
const previewDeletionScopes = Object.freeze({
  dialog: createPreviewDeletionScope("dialog"),
  sidebar: createPreviewDeletionScope("sidebar"),
  page: createPreviewDeletionScope("page"),
});
export function artifactPreviewDeletionScope(
  surface: keyof typeof previewDeletionScopes,
) {
  return previewDeletionScopes[surface];
}
