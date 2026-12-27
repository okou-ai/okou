import { threadArtifactId } from "./artifact-location.ts";
import { artifactLibraryPreviewsContract } from "@okouai/api-contracts/client/artifact-library-previews";
import type { ArtifactLibraryPreview } from "@okouai/api-contracts/contracts/artifact-library-previews";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import {
  attachmentThumbnailUrl,
  createAttachmentPreviewRegistry,
  createAttachmentPreviewSignals,
  shouldRefreshArtifactPreview,
  type AttachmentPreviewSignals,
} from "../attachment-resource-url.ts";
import {
  command,
  computed,
  state,
  type Command,
  type Computed,
  type State,
} from "ccstate";
import { artifactCatalogContract } from "@okouai/api-contracts/client/artifact-catalog";
import { artifactFavoritesContract } from "@okouai/api-contracts/client/artifact-favorites";
import type {
  ArtifactCatalogCategory,
  ArtifactCatalogDirection,
  ArtifactCatalogKind,
  ArtifactCatalogListClientQuery,
  ArtifactCatalogListResponse,
  ArtifactDetail,
  ArtifactSummary,
} from "@okouai/api-contracts/contracts/artifact-catalog";

import { accept } from "../../lib/accept.ts";
import { publicAttachmentUrl } from "../../views/okou-page/attachment-url.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import {
  createImageLoadSignals,
  type ImageLoadSignals,
} from "../image-load.ts";
import { artifactDetailPreview } from "./artifact-catalog-preview.ts";
import { createArtifactLibraryViewport } from "./artifact-library-viewport.ts";

import { authenticatedSessionKey$ } from "../auth.ts";
import {
  artifactCatalogReload$,
  artifactFavoritesReload$,
  reloadCatalog$,
} from "./artifact-catalog-reload.ts";
import { debounceCommand, resetSignal } from "../utils.ts";

export const catalogCategories: readonly ArtifactCatalogCategory[] = [
  "document",
  "presentation",
  "website",
  "spreadsheet",
  "image",
  "video",
  "audio",
  "other",
];
export const catalogKinds: readonly ArtifactCatalogKind[] = [
  "file",
  "hosted-site",
  "image",
  "avatar",
  "presentation",
  "shared-thread",
];

// Every page uses the same query and page size for its cursor session.
const ARTIFACT_CATALOG_PAGE_SIZE = 60;
const ARTIFACT_CATALOG_SEARCH_DEBOUNCE_MS = 300;
const CATALOG_COVER_OPTIONS = {
  thumbnailSize: { width: 640 },
  showErrorToast: false,
} as const;

export type ArtifactLibraryCollection = "all" | "favorites";
export type CatalogArtifactDetail = ArtifactDetail & {
  readonly isOwner?: boolean;
};

export type CatalogArtifact = ArtifactSummary & {
  /**
   * Load state of the thumbnail, created when the page's data arrives. A
   * reload replaces the page and its signals; an already-broken thumbnail
   * then reports its state again on the image's next load cycle.
   */
  readonly thumbnailLoad: ImageLoadSignals;
  readonly thumbnailUrl$: Computed<Promise<string | null>>;
};

export interface ArtifactCatalogPage {
  readonly artifacts: readonly CatalogArtifact[];
  readonly nextCursor: string | null;
}

/**
 * One loaded catalog entry. Its data is fixed for the load that produced it,
 * so a view renders it once; only its favorite status is a signal, refreshed
 * after a favorite change.
 */
export interface CatalogArtifactSignal {
  /** The artifact id, unique within the loaded catalog. */
  readonly id: string;
  /** Null for a favorite whose artifact is no longer available. */
  readonly artifact: CatalogArtifact | null;
  /** When it was favorited, for entries of the favorites collection. */
  readonly favoritedAt?: string;
  /** Whether the entry carries a favorite status, fixed for its page. */
  readonly hasFavoriteStatus: boolean;
  readonly favorited$: Computed<Promise<boolean | undefined>>;
  readonly renderDetails$: Computed<boolean>;
}

interface CatalogQuery {
  readonly query: ArtifactCatalogListClientQuery;
  readonly collection: ArtifactLibraryCollection;
  readonly favoritesEnabled: boolean;
}

interface CatalogList {
  readonly artifacts: readonly CatalogArtifactSignal[];
  readonly nextCursor: string | null;
}

export interface ArtifactCatalogQuery {
  readonly favoritesEnabled: boolean;
  readonly category: ArtifactCatalogCategory | null;
  readonly kind: ArtifactCatalogKind | null;
  readonly search: string;
  readonly direction: ArtifactCatalogDirection;
  readonly collection?: ArtifactLibraryCollection;
}

function catalogArtifact(
  artifact: ArtifactSummary,
  previews$?: Computed<Promise<readonly ArtifactLibraryPreview[]>>,
): CatalogArtifact {
  const thumbnail = artifact.thumbnail;
  const fallback = thumbnail
    ? createAttachmentPreviewSignals(thumbnail.url, CATALOG_COVER_OPTIONS)
    : null;
  return {
    ...artifact,
    thumbnailLoad: createImageLoadSignals(),
    thumbnailUrl$: computed(async (get) => {
      if (!thumbnail || !fallback) {
        return null;
      }
      if (
        previews$ &&
        parseArtifactReference(
          publicAttachmentUrl(thumbnail.url),
          location.origin,
        )
      ) {
        const preview = (await get(previews$)).find(({ artifactId }) => {
          return artifactId === artifact.id;
        });
        if (preview) {
          return attachmentThumbnailUrl(
            preview,
            CATALOG_COVER_OPTIONS.thumbnailSize,
          );
        }
      }
      return get(fallback.thumbnailUrl$);
    }),
  };
}

export interface ArtifactCatalogSelection {
  readonly refreshArtifactPreviews$: Command<void, []>;

  readonly reloadSelectedArtifactDetail$: Command<void, []>;
  readonly ensureSelectedArtifactPreview$: Command<
    Promise<AttachmentPreviewSignals | null>,
    [string, AbortSignal]
  >;
  readonly selectedArtifactDetail$: Computed<
    Promise<CatalogArtifactDetail | null>
  >;
  readonly selectedArtifactPreview$: Computed<AttachmentPreviewSignals | null>;
}

export interface ArtifactCatalogViewSignals extends ArtifactCatalogSelection {
  readonly reload$: Command<void, []>;
  readonly catalog$: Computed<Promise<ArtifactCatalogPage>>;
  readonly loadMore$: Command<Promise<void>, [AbortSignal]>;
}

async function loadFavoriteStatuses(
  createClient: ApiClientFactory,
  page: ArtifactCatalogListResponse,
): Promise<Readonly<Record<string, boolean>>> {
  if (page.artifacts.length === 0) {
    return {};
  }
  const statuses = await accept(
    createClient(artifactFavoritesContract).status({
      query: {
        artifactIds: page.artifacts
          .map(({ id }) => {
            return id;
          })
          .join(","),
      },
    }),
    [200],
  );
  return statuses.body.favorites;
}

function createCoverBatch(artifacts: readonly ArtifactSummary[]) {
  const artifactIds = artifacts.flatMap(({ id, thumbnail }) => {
    return thumbnail &&
      parseArtifactReference(
        publicAttachmentUrl(thumbnail.url),
        location.origin,
      )
      ? [id]
      : [];
  });
  return computed(async (get) => {
    const result = await accept(
      get(apiClient$)(artifactLibraryPreviewsContract).resolve({
        body: { artifactIds },
      }),
      [200],
      undefined,
      { showErrorToast: false },
    );
    return result.body.previews;
  });
}

async function readCatalogPage(
  client: ApiClientFactory,
  { query, collection, favoritesEnabled }: CatalogQuery,
  mountedDetails$?: Computed<ReadonlySet<string>>,
  signal?: AbortSignal,
): Promise<CatalogList> {
  const renderDetails = (id: string) => {
    return computed((get) => {
      return !mountedDetails$ || get(mountedDetails$).has(id);
    });
  };
  if (collection === "favorites") {
    const { body } = await accept(
      client(artifactFavoritesContract).list({
        query: {
          limit: 50,
          ...(query.cursor ? { cursor: query.cursor } : {}),
          ...(query.category ? { category: query.category } : {}),
          ...(query.keyword ? { keyword: query.keyword } : {}),
        },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    return {
      artifacts: body.favorites.map(({ artifactId, artifact, createdAt }) => {
        return {
          id: artifactId,
          artifact: artifact ? catalogArtifact(artifact) : null,
          favoritedAt: createdAt,
          hasFavoriteStatus: true,
          favorited$: favoriteStatus$,
          renderDetails$: renderDetails(artifactId),
        };
      }),
      nextCursor: body.nextCursor,
    };
  }
  const { body } = await accept(
    client(artifactCatalogContract).list({ query, fetchOptions: { signal } }),
    [200],
    signal,
  );
  const statuses$ = computed((get) => {
    get(artifactFavoritesReload$);
    return loadFavoriteStatuses(get(apiClient$), body);
  });
  const previews$ = mountedDetails$
    ? createCoverBatch(body.artifacts)
    : undefined;
  return {
    artifacts: body.artifacts.map((artifact) => {
      return {
        id: artifact.id,
        artifact: catalogArtifact(artifact, previews$),
        hasFavoriteStatus: favoritesEnabled,
        favorited$: computed(async (get) => {
          return favoritesEnabled
            ? (await get(statuses$))[artifact.id]
            : undefined;
        }),
        renderDetails$: renderDetails(artifact.id),
      };
    }),
    nextCursor: body.nextCursor,
  };
}

const favoriteStatus$ = computed(() => {
  return Promise.resolve(true);
});

// A query owns just its current rows. A late cursor cannot extend a replacement list.
function createCatalogPaging(
  query$: Computed<CatalogQuery | null>,
  mountedDetails$?: Computed<ReadonlySet<string>>,
) {
  const appended$ = state<{ query: CatalogQuery; list: CatalogList } | null>(
    null,
  );
  const resetPaging$ = resetSignal();
  const firstPage$ = computed(async (get): Promise<CatalogList> => {
    const query = get(query$);
    return query
      ? await readCatalogPage(get(apiClient$), query, mountedDetails$)
      : { artifacts: [], nextCursor: null };
  });
  const list$ = computed((get) => {
    const appended = get(appended$);
    return appended && appended.query === get(query$)
      ? Promise.resolve(appended.list)
      : get(firstPage$);
  });
  const loadMore$ = command(async ({ get, set }, parent: AbortSignal) => {
    const query = get(query$);
    if (!query) {
      return;
    }
    const signal = set(resetPaging$, parent);
    const list = await get(list$);
    signal.throwIfAborted();
    if (!list.nextCursor || get(query$) !== query) {
      return;
    }
    const page = await readCatalogPage(
      get(apiClient$),
      {
        ...query,
        query: { ...query.query, cursor: list.nextCursor },
      },
      mountedDetails$,
      signal,
    );
    signal.throwIfAborted();
    if (get(query$) === query) {
      set(appended$, {
        query,
        list: {
          artifacts: [...list.artifacts, ...page.artifacts],
          nextCursor: page.nextCursor,
        },
      });
    }
  });
  const clearPages$ = command(({ set }) => {
    set(resetPaging$);
    set(appended$, null);
  });
  return { firstPage$, list$, loadMore$, clearPages$ };
}

export function createCatalogSelectionSignals(
  selectedId$: Computed<string | null> | State<string | null>,
  {
    reloadVersion$,
    chatThreadId,
    favoritePreview$,
  }: {
    reloadVersion$: Computed<number> | State<number>;
    chatThreadId?: string;
    favoritePreview$?: Computed<boolean>;
  },
): ArtifactCatalogSelection {
  const previews = createAttachmentPreviewRegistry();
  const internalDetailVersion$ = state(0);
  const reloadSelectedArtifactDetail$ = command(({ set }) => {
    set(previews.refresh$);
    set(internalDetailVersion$, (version) => {
      return version + 1;
    });
  });
  const registeredPreview$ = state<{
    id: string;
    preview: AttachmentPreviewSignals;
  } | null>(null);
  const selectedArtifactDetail$ = computed(
    async (get): Promise<CatalogArtifactDetail | null> => {
      get(reloadVersion$);
      get(artifactCatalogReload$);
      get(internalDetailVersion$);
      const artifactId = get(selectedId$);
      if (!artifactId) {
        return null;
      }
      if (favoritePreview$ && get(favoritePreview$)) {
        const result = await accept(
          get(apiClient$)(artifactFavoritesContract).get({
            params: { artifactId },
          }),
          [200, 404],
        );
        return result.status === 404 ? null : result.body;
      }
      const client = get(apiClient$)(artifactCatalogContract);
      const result = await accept(
        client.get({
          params: { artifactId },
          query: chatThreadId ? { chatThreadId } : {},
        }),
        [200, 404],
      );
      return result.status === 404 ? null : result.body;
    },
  );

  const ensureSelectedArtifactPreview$ = command(
    async ({ get, set }, artifactId: string, signal: AbortSignal) => {
      if (get(selectedId$) !== artifactId) {
        return null;
      }
      const detail = await get(selectedArtifactDetail$);
      signal.throwIfAborted();
      if (get(selectedId$) !== artifactId) {
        return null;
      }
      if (!detail) {
        set(registeredPreview$, null);
        return null;
      }
      const source = artifactDetailPreview(detail);
      const registered = set(previews.register$, {
        url: source.url,
        contentType: source.contentType,
        refreshOnArtifactChange: shouldRefreshArtifactPreview(source.kind),
      });
      set(registeredPreview$, { id: artifactId, preview: registered });
      return registered;
    },
  );

  return {
    refreshArtifactPreviews$: previews.refresh$,
    ensureSelectedArtifactPreview$,
    selectedArtifactDetail$,
    reloadSelectedArtifactDetail$,
    selectedArtifactPreview$: computed((get) => {
      const entry = get(registeredPreview$);
      return entry?.id === get(selectedId$) ? entry.preview : null;
    }),
  };
}

export function createArtifactCatalogSignals() {
  const filters$ = state<
    (ArtifactCatalogQuery & { readonly owner: string | null }) | null
  >(null);
  const search$ = state("");
  const layout = createArtifactLibraryViewport();
  const query$ = computed((get): CatalogQuery | null => {
    const filters = get(filters$);
    if (!filters?.owner || filters.owner !== get(authenticatedSessionKey$)) {
      return null;
    }
    const {
      kind,
      category,
      direction,
      collection = "all",
      favoritesEnabled,
    } = filters;
    get(artifactCatalogReload$);
    if (collection === "favorites") {
      get(artifactFavoritesReload$);
    }
    const keyword = filters.search.trim();
    return {
      collection,
      favoritesEnabled,
      query: {
        limit: ARTIFACT_CATALOG_PAGE_SIZE,
        ...(kind ? { kind } : {}),
        ...(category ? { category } : {}),
        direction,
        ...(keyword ? { keyword } : {}),
      },
    };
  });
  const { firstPage$, list$, loadMore$, clearPages$ } = createCatalogPaging(
    query$,
    layout.mountedDetails$,
  );
  const applySearch$ = command(({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const filters = get(filters$);
    if (filters) {
      set(clearPages$);
      set(filters$, { ...filters, search: get(search$) });
    }
  });
  const debounceSearch$ = debounceCommand(
    applySearch$,
    ARTIFACT_CATALOG_SEARCH_DEBOUNCE_MS,
  );
  const resetSearch$ = resetSignal();
  return {
    firstPage$,
    list$,
    loadMore$,
    contentRef$: layout.contentRef$,
    contentCommitted$: layout.contentCommitted$,
    collection$: computed((get) => {
      return get(filters$)?.collection ?? "all";
    }),
    selectedCategory$: computed((get) => {
      return get(filters$)?.category ?? null;
    }),
    selectedKind$: computed((get) => {
      return get(filters$)?.kind ?? null;
    }),
    direction$: computed((get) => {
      return get(filters$)?.direction ?? "desc";
    }),
    search$: computed((get) => {
      return get(search$);
    }),
    setSearch$: command(
      async ({ set }, search: string, parent: AbortSignal) => {
        const signal = set(resetSearch$, parent);
        set(search$, search);
        if (search.trim()) {
          await set(debounceSearch$, signal);
        } else {
          set(applySearch$, signal);
        }
      },
    ),
    initializeQuery$: command(({ get, set }, filters: ArtifactCatalogQuery) => {
      set(clearPages$);
      set(search$, filters.search);
      set(filters$, { ...filters, owner: get(authenticatedSessionKey$) });
    }),
    cancelQuery$: command(({ set }) => {
      set(resetSearch$);
      set(clearPages$);
      set(filters$, null);
    }),
    reload$: reloadCatalog$,
    loadThroughArtifact$: command(
      async ({ get, set }, id: string, signal: AbortSignal) => {
        const query = get(query$);
        let list = await get(list$);
        signal.throwIfAborted();
        while (
          get(query$) === query &&
          list.nextCursor &&
          !list.artifacts.some((item) => {
            return item.id === id;
          })
        ) {
          const cursor = list.nextCursor;
          await set(loadMore$, signal);
          signal.throwIfAborted();
          list = await get(list$);
          signal.throwIfAborted();
          if (list.nextCursor === cursor) {
            return;
          }
        }
      },
    ),
  };
}

function threadCatalog(
  chatThreadId: string,
  selectedId$: Computed<string | null> | State<string | null>,
): ArtifactCatalogViewSignals {
  const reloadVersion$ = state(0);
  const query$ = computed((get): CatalogQuery => {
    get(artifactCatalogReload$);
    get(reloadVersion$);
    return {
      query: {
        limit: ARTIFACT_CATALOG_PAGE_SIZE,
        ...(chatThreadId ? { chatThreadId } : {}),
      },
      collection: "all",
      favoritesEnabled: false,
    };
  });
  const { list$, loadMore$, clearPages$ } = createCatalogPaging(query$);
  const selection = createCatalogSelectionSignals(selectedId$, {
    reloadVersion$,
    chatThreadId,
  });
  return {
    ...selection,
    catalog$: computed(async (get) => {
      const { artifacts, nextCursor } = await get(list$);
      return {
        artifacts: artifacts.flatMap(({ artifact }) => {
          return artifact ? [artifact] : [];
        }),
        nextCursor,
      };
    }),
    loadMore$,
    reload$: command(({ set }) => {
      set(clearPages$);
      set(selection.refreshArtifactPreviews$);
      set(reloadVersion$, (version) => {
        return version + 1;
      });
    }),
  };
}
export function createThreadGallery(chatThreadId: string) {
  return threadCatalog(chatThreadId, threadArtifactId(chatThreadId));
}
export function createThreadResourceCatalog(chatThreadId: string) {
  const copyId$ = state<string | null>(null);
  return {
    ...threadCatalog(chatThreadId, copyId$),
    selectArtifactForCopy$: command(({ set }, artifactId: string) => {
      set(copyId$, artifactId);
    }),
  };
}
