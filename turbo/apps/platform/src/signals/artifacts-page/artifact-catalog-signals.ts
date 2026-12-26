import {
  updatePanelParams$,
  hash$,
  historyState$,
  pathname$,
  replaceSearchParams$,
  searchParams$,
  updateSearchParams$,
} from "../route.ts";
import { panelParams } from "../chat-page/panel-location.ts";
import { command, computed, state } from "ccstate";
import { animationFrame } from "signal-timers";
import {
  pageCatalog,
  artifactCatalogSidebar,
} from "./artifact-catalog-instance.ts";
import type {
  ArtifactCatalogCategory,
  ArtifactCatalogDirection,
  ArtifactCatalogKind,
} from "@okouai/api-contracts/contracts/artifact-catalog";
import { ROUTES } from "../route-paths.ts";
import { onRef } from "../utils.ts";
import {
  catalogKinds,
  catalogCategories,
  type ArtifactLibraryCollection,
} from "./create-artifact-catalog-signals.ts";
import { artifactCatalogViewport$ } from "../artifact-deletion.ts";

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
    set(
      pageCatalog.initializeQuery$,
      {
        category,
        kind: category ? null : artifactCatalogKindFromSearchParams(params),
        search: params.get("q") ?? "",
        direction: params.get("direction") === "asc" ? "asc" : "desc",
        collection:
          favoritesEnabled && params.get("collection") === "favorites"
            ? "favorites"
            : "all",
      },
      signal,
    );
  },
);

const writeArtifactCatalogQueryToRoute$ = command(
  ({ get, set }, replace: boolean) => {
    const next = new URLSearchParams(get(searchParams$));
    const kind = get(pageCatalog.selectedKind$);
    if (get(pageCatalog.collection$) === "favorites") {
      next.set("collection", "favorites");
    } else {
      next.delete("collection");
    }
    const category = get(pageCatalog.selectedCategory$);
    if (category) {
      next.set("category", category);
      next.delete("tab");
    } else {
      next.delete("category");
      next.set("tab", kind ?? "all");
    }
    const search = get(pageCatalog.search$);
    if (search) {
      next.set("q", search);
    } else {
      next.delete("q");
    }
    next.set("direction", get(pageCatalog.direction$));

    if (next.toString() === get(searchParams$).toString()) {
      return;
    }
    set(replace ? replaceSearchParams$ : updateSearchParams$, next);
  },
);

export const setArtifactCatalogCategory$ = command(
  ({ set }, category: ArtifactCatalogCategory | null, signal: AbortSignal) => {
    if (signal.aborted) {
      return;
    }
    set(pageCatalog.setCategory$, category, signal);
    set(writeArtifactCatalogQueryToRoute$, false);
  },
);

export const artifactLibraryCollection$ = pageCatalog.collection$;

export const setArtifactLibraryCollection$ = command(
  ({ set }, collection: ArtifactLibraryCollection, signal: AbortSignal) => {
    if (signal.aborted) {
      return;
    }
    set(pageCatalog.setCollection$, collection, signal);
    set(writeArtifactCatalogQueryToRoute$, false);
  },
);

export const clearArtifactLibraryFilters$ = command(
  async ({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(pageCatalog.setCollection$, "all", signal);
    set(pageCatalog.setCategory$, null, signal);
    const update = set(pageCatalog.setSearch$, "", signal);
    set(writeArtifactCatalogQueryToRoute$, true);
    await update;
  },
);

export const artifactCatalogSearch$ = pageCatalog.search$;
export const artifactCatalogIsSearchQuery$ = pageCatalog.isSearchQuery$;
export const artifactCatalogFirstPage$ = pageCatalog.firstPage$;

export const setArtifactCatalogSearch$ = command(
  async ({ set }, search: string, signal: AbortSignal): Promise<void> => {
    const update = set(pageCatalog.setSearch$, search, signal);
    set(writeArtifactCatalogQueryToRoute$, true);
    await update;
    signal.throwIfAborted();
  },
);

export const artifactCatalogDirection$ = pageCatalog.direction$;

export const setArtifactCatalogDirection$ = command(
  ({ set }, direction: ArtifactCatalogDirection, signal: AbortSignal) => {
    if (signal.aborted) {
      return;
    }
    set(pageCatalog.setDirection$, direction, signal);
    set(writeArtifactCatalogQueryToRoute$, false);
  },
);

export const cancelArtifactCatalogQuery$ = command(({ set }) => {
  set(internalPreviewTrigger$, null);
  set(pageCatalog.cancelQuery$);
});

export const reloadArtifactCatalog$ = pageCatalog.reload$;

// Scroll events describe the page already on screen. Only a successfully
// loaded catalog can supply a cursor. A refetch owns a fresh snapshot, so
// even a late completion from the old view cannot start its next page.
const visibleCatalog$ = computed((get) => {
  const request = get(pageCatalog.catalog$);
  let nextCursor: string | null = null;
  const read = async () => {
    const page = await request;
    nextCursor = page.nextCursor;
    return page;
  };
  return {
    page: read(),
    hasMore() {
      return nextCursor !== null;
    },
  };
});

export const artifactCatalog$ = computed((get) => {
  return get(visibleCatalog$).page;
});

export const artifactCatalogContent$ = pageCatalog.content$;

export const artifactCatalogContentCollection$ = pageCatalog.contentCollection$;
export const artifactCatalogContentIdentity$ = pageCatalog.contentIdentity$;
export const artifactCatalogQueryIdentity$ = pageCatalog.queryIdentity$;

export const artifactLibraryResults$ = pageCatalog.libraryResults$;

export const emptyArtifactLibraryContentRef$ = command(
  (_context, _element: HTMLDivElement | null) => {},
);

export const artifactCatalogPagingState$ = pageCatalog.pagingState$;

export const loadMoreArtifactCatalog$ = pageCatalog.loadMore$;

/** Scroll metrics of the catalog viewport, read when the scroll event fires. */
interface ArtifactCatalogScrollPosition {
  readonly scrollHeight: number;
  readonly scrollTop: number;
  readonly clientHeight: number;
}

/**
 * Load the next page when the viewport is scrolled within two viewport heights
 * of the end of the loaded results. Only a catalog that has already loaded can
 * be extended: a pending first page or refetch returns without queueing a load
 * from these scroll metrics, and a failed catalog keeps its retry in the
 * results.
 */
export const loadMoreArtifactCatalogNearEnd$ = command(
  async (
    { get, set },
    viewport: ArtifactCatalogScrollPosition,
    signal: AbortSignal,
  ): Promise<void> => {
    const remaining =
      viewport.scrollHeight - viewport.scrollTop - viewport.clientHeight;
    if (
      remaining > viewport.clientHeight * 2 ||
      get(artifactCatalogPagingState$) !== "idle" ||
      !get(visibleCatalog$).hasMore()
    ) {
      return;
    }
    signal.throwIfAborted();
    await set(loadMoreArtifactCatalog$, signal);
  },
);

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
    set(updatePanelParams$, new URLSearchParams());
    if (get(pathname$) === ROUTES.artifacts) {
      const viewport = get(artifactCatalogViewport$);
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
  ({ get, set }, artifactId: string, trigger: HTMLElement) => {
    set(internalPreviewTrigger$, trigger);
    set(
      updatePanelParams$,
      panelParams({
        type: "artifact",
        artifactId,
        artifactSource:
          get(pageCatalog.collection$) === "favorites" ? "favorite" : undefined,
      }),
    );
  },
);
