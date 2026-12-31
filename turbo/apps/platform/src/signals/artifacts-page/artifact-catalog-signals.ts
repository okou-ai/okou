import {
  navigatePanel$,
  hash$,
  historyState$,
  pathname$,
  replaceSearchParams$,
  searchParams$,
  detachedNavigateTo$,
} from "../route.ts";
import { panelParams } from "../chat-page/panel-location.ts";
import { command, state } from "ccstate";
import { animationFrame } from "signal-timers";
import {
  pageCatalog,
  artifactCatalogSidebar,
} from "./artifact-catalog-instance.ts";
import type {
  ArtifactCatalogCategory,
  ArtifactCatalogDirection,
  ArtifactCatalogKind,
  ArtifactSummary,
} from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactPreviewKind } from "./artifact-location.ts";
import { ROUTES } from "../route-paths.ts";
import { onRef } from "../utils.ts";
import {
  catalogKinds,
  catalogCategories,
  type ArtifactLibraryCollection,
} from "./create-artifact-catalog-signals.ts";
import { artifactLocalSyncEnabled$ } from "../external/feature-switch.ts";
import { reconcileDirectory$ } from "./owned-artifacts.ts";
import { artifactLibraryViewport } from "./artifact-library-viewport.ts";

const internalPreviewTrigger$ = state<HTMLElement | null>(null);

export const selectedArtifactCatalogKind$ = pageCatalog.selectedKind$;
export const selectedArtifactCatalogCategory$ = pageCatalog.selectedCategory$;

function artifactCatalogCategoryFromSearchParams(
  params: URLSearchParams,
): ArtifactCatalogCategory | null {
  const category = params.get("category");
  return (
    catalogCategories.find((item) => {
      return item === category;
    }) ?? null
  );
}

export function artifactCatalogKindFromSearchParams(
  params: URLSearchParams,
): ArtifactCatalogKind | null {
  const tab = params.get("tab");
  return (
    catalogKinds.find((item) => {
      return item === tab;
    }) ?? null
  );
}

export const initializeArtifactCatalogQueryFromRoute$ = command(
  (
    { set },
    params: URLSearchParams,
    favoritesEnabled: boolean,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    set(internalPreviewTrigger$, null);
    const category = artifactCatalogCategoryFromSearchParams(params);
    set(pageCatalog.initializeQuery$, {
      category,
      favoritesEnabled,
      kind: category ? null : artifactCatalogKindFromSearchParams(params),
      search: params.get("q") ?? "",
      direction: params.get("direction") === "asc" ? "asc" : "desc",
      collection:
        favoritesEnabled && params.get("collection") === "favorites"
          ? "favorites"
          : "all",
    });
  },
);

// A collection or category is a new Library page. The router retires the
// outgoing page and carries the independent preview panel to the new route.
const navigateLibrary$ = command(
  (
    { get, set },
    collection: ArtifactLibraryCollection,
    category: ArtifactCatalogCategory | null,
    clear: boolean,
  ) => {
    const next = new URLSearchParams(get(searchParams$));
    if (collection === "favorites") {
      next.set("collection", collection);
    } else {
      next.delete("collection");
    }
    if (category) {
      next.set("category", category);
      next.delete("tab");
    } else {
      next.delete("category");
      next.set("tab", "all");
    }
    if (clear) {
      next.delete("q");
    }
    next.set("direction", get(pageCatalog.direction$));
    set(detachedNavigateTo$, ROUTES.artifacts, {
      searchParams: next,
      replace: clear,
    });
  },
);

export const setArtifactCatalogCategory$ = command(
  (
    { get, set },
    category: ArtifactCatalogCategory | null,
    signal: AbortSignal,
  ) => {
    if (
      signal.aborted ||
      (get(selectedArtifactCatalogCategory$) === category &&
        !get(selectedArtifactCatalogKind$))
    ) {
      return;
    }
    set(navigateLibrary$, get(pageCatalog.collection$), category, false);
  },
);

export const artifactLibraryCollection$ = pageCatalog.collection$;

export const setArtifactLibraryCollection$ = command(
  (
    { get, set },
    collection: ArtifactLibraryCollection,
    signal: AbortSignal,
  ) => {
    if (!signal.aborted && collection !== get(artifactLibraryCollection$)) {
      set(
        navigateLibrary$,
        collection,
        get(selectedArtifactCatalogCategory$),
        false,
      );
    }
  },
);

export const clearArtifactLibraryFilters$ = command(
  ({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(navigateLibrary$, "all", null, true);
  },
);

export const artifactCatalogSearch$ = pageCatalog.search$;
export const artifactCatalogFirstPage$ = pageCatalog.firstPage$;

export const setArtifactCatalogSearch$ = command(
  ({ get, set }, search: string, signal: AbortSignal) => {
    const next = new URLSearchParams(get(searchParams$));
    if (search) {
      next.set("q", search);
    } else {
      next.delete("q");
    }
    set(replaceSearchParams$, next);
    return set(pageCatalog.setSearch$, search, signal);
  },
);

export const artifactCatalogDirection$ = pageCatalog.direction$;

export const setArtifactCatalogDirection$ = command(
  ({ get, set }, direction: ArtifactCatalogDirection, signal: AbortSignal) => {
    if (signal.aborted) {
      return;
    }
    const next = new URLSearchParams(get(searchParams$));
    next.set("direction", direction);
    set(detachedNavigateTo$, ROUTES.artifacts, { searchParams: next });
  },
);

export const cancelArtifactCatalogQuery$ = command(({ set }) => {
  set(internalPreviewTrigger$, null);
  set(pageCatalog.cancelQuery$);
});
export const reloadArtifactCatalog$ = pageCatalog.reload$;

// Realtime invalidation already refreshes the directory. Only a user retry
// should start another sync after the first checkpoint request failed.
export const retryArtifactCatalog$ = command(({ get, set }) => {
  if (
    get(artifactLocalSyncEnabled$) &&
    get(artifactLibraryCollection$) !== "favorites"
  ) {
    set(reconcileDirectory$);
    return;
  }
  set(reloadArtifactCatalog$);
});

export const mountedArtifactDetails$ = pageCatalog.mountedDetails$;
export const artifactLibraryResults$ = pageCatalog.list$;
export const artifactLibraryContentRef$ = pageCatalog.contentRef$;
export const artifactLibraryContentCommitted$ = pageCatalog.contentCommitted$;
export const loadMoreArtifactCatalog$ = pageCatalog.loadMore$;
export const loadThroughArtifactCatalog$ = pageCatalog.loadThroughArtifact$;

export const scrollArtifactCardIntoViewRef$ = onRef(
  command((_context, element: HTMLElement, signal: AbortSignal) => {
    signal.throwIfAborted();
    element.scrollIntoView({ block: "center" });
  }),
);

const ARTIFACT_SCROLL_HISTORY_STATE_KEY = "artifactCatalogScrollId";

export function artifactCatalogScrollTargetFromHistoryState(state: unknown) {
  return typeof state === "object" &&
    state !== null &&
    ARTIFACT_SCROLL_HISTORY_STATE_KEY in state &&
    typeof state[ARTIFACT_SCROLL_HISTORY_STATE_KEY] === "string"
    ? state[ARTIFACT_SCROLL_HISTORY_STATE_KEY]
    : null;
}

export const rememberArtifactCatalogScrollTarget$ = command(
  ({ get, set }, artifactId: string) => {
    const historyState = get(historyState$);
    set(
      replaceSearchParams$,
      get(searchParams$),
      {
        ...(typeof historyState === "object" && historyState !== null
          ? historyState
          : {}),
        [ARTIFACT_SCROLL_HISTORY_STATE_KEY]: artifactId,
      },
      get(hash$),
    );
  },
);

export const closeArtifactCatalogPreview$ = command(
  ({ get, set }, signal: AbortSignal) => {
    if (signal.aborted) {
      return;
    }
    const previewTrigger = get(internalPreviewTrigger$);
    set(internalPreviewTrigger$, null);
    set(navigatePanel$, new URLSearchParams());
    if (get(pathname$) === ROUTES.artifacts) {
      const viewport = artifactLibraryViewport();
      animationFrame(
        () => {
          if (get(artifactCatalogSidebar.open$)) {
            return;
          }
          const target = previewTrigger?.isConnected
            ? previewTrigger
            : viewport?.isConnected
              ? viewport
              : null;
          target?.focus({ preventScroll: true });
        },
        { signal },
      );
    }
  },
);

export const openArtifactFromTrigger$ = command(
  ({ get, set }, artifact: ArtifactSummary, trigger: HTMLElement) => {
    set(internalPreviewTrigger$, trigger);
    set(
      navigatePanel$,
      panelParams({
        type: "artifact",
        artifactId: artifact.id,
        previewKind: artifactPreviewKind(artifact),
        artifactSource:
          get(pageCatalog.collection$) === "favorites" ? "favorite" : undefined,
      }),
    );
  },
);
