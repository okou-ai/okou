import { libraryArtifactId$, threadArtifactId } from "./artifact-location.ts";
import { artifactLibraryPreviewsContract } from "@okouai/api-contracts/client/artifact-library-previews";
import type { ArtifactLibraryPreview } from "@okouai/api-contracts/contracts/artifact-library-previews";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import {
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
import type { ArtifactFavorite } from "@okouai/api-contracts/contracts/artifact-favorites";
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
import { monotonicNow } from "../../lib/time.ts";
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
  setActiveLibrary$,
} from "./artifact-catalog-reload.ts";
import {
  debounceCommand,
  detach,
  onRef,
  Reason,
  resetSignal,
} from "../utils.ts";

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
const FAVORITES_PREFETCH_MAX_AGE_MS = 15_000;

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

/**
 * What the loaded catalog shows, as a primitive: appending artifacts to
 * results that are already visible leaves it unchanged.
 */
export type ArtifactCatalogContent = "results" | "empty" | "emptyWithMore";

interface CatalogPageResponse extends ArtifactCatalogListResponse {
  readonly favorites?: readonly ArtifactFavorite[];
  readonly favoriteStatuses?: Readonly<Record<string, boolean>>;
  readonly requestFavoriteStatuses$?: Computed<
    Promise<Readonly<Record<string, boolean>>>
  >;
  readonly thumbnailPreviews$?: Computed<
    Promise<readonly ArtifactLibraryPreview[] | null>
  >;
  readonly favoriteCovers$?: Computed<
    Promise<ReadonlyMap<string, string | null>>
  >;
}

export interface ArtifactCatalogQuery {
  readonly favoritesEnabled: boolean;
  readonly category: ArtifactCatalogCategory | null;
  readonly kind: ArtifactCatalogKind | null;
  readonly search: string;
  readonly direction: ArtifactCatalogDirection;
  readonly collection?: ArtifactLibraryCollection;
}

// Keep only completed server pages and the scroll position between routes.
// An in-flight request, its signal and its derived thumbnails belong to one page.
interface LibraryResult extends ArtifactCatalogListResponse {
  readonly favorites?: readonly ArtifactFavorite[];
}
interface LibraryHistoryEntry {
  readonly pages: {
    query: ArtifactCatalogListClientQuery;
    result: LibraryResult;
  }[];
  scrollTop: number | null;
  prefetchedAt?: number;
}

type LibraryHistory = Map<string, LibraryHistoryEntry>;

function historyEntry(history: LibraryHistory, key: string) {
  const existing = history.get(key);
  if (existing) {
    return existing;
  }
  const entry: LibraryHistoryEntry = { pages: [], scrollTop: null };
  history.set(key, entry);
  return entry;
}

interface CatalogQuerySnapshot {
  readonly query: ArtifactCatalogListClientQuery;
  readonly favoritesEnabled: boolean;
  readonly collection: ArtifactLibraryCollection;
  readonly history?: LibraryHistoryEntry;
}

/** One catalog query; a new identity means the list is refetched. */
export interface CatalogIdentity {
  readonly query: Promise<CatalogQuerySnapshot>;
}

/** The loaded entries of one catalog identity, in server order. */
interface CatalogList {
  readonly identity: CatalogIdentity;
  readonly artifacts: readonly CatalogArtifactSignal[];
  readonly nextCursor: string | null;
}

interface CatalogPagingOperation {
  readonly identity: CatalogIdentity;
  /** A failed page keeps its place until an explicit retry. */
  readonly request: Promise<void> | null;
}

function catalogArtifact(
  page: CatalogPageResponse,
  artifact: ArtifactSummary,
): CatalogArtifact {
  const thumbnailPreview = artifact.thumbnail
    ? createAttachmentPreviewSignals(
        artifact.thumbnail.url,
        CATALOG_COVER_OPTIONS,
      )
    : null;
  return {
    ...artifact,
    thumbnailLoad: createImageLoadSignals(),
    thumbnailUrl$: computed(async (get) => {
      if (!thumbnailPreview || !artifact.thumbnail) {
        return null;
      }
      if (page.favoriteCovers$) {
        const cover = (await get(page.favoriteCovers$)).get(artifact.id);
        return cover
          ? await get(
              createAttachmentPreviewSignals(cover, CATALOG_COVER_OPTIONS)
                .thumbnailUrl$,
            )
          : null;
      }
      const previews =
        page.thumbnailPreviews$ &&
        parseArtifactReference(
          publicAttachmentUrl(artifact.thumbnail.url),
          location.origin,
        )
          ? await get(page.thumbnailPreviews$)
          : [];
      if (previews === null) {
        return null;
      }
      const preview = previews.find(({ artifactId }) => {
        return artifactId === artifact.id;
      });
      if (preview) {
        const resolved = createAttachmentPreviewSignals(
          artifact.thumbnail.url,
          {
            ...CATALOG_COVER_OPTIONS,
            resolvedToken: {
              token: preview.url,
              expiresAt: preview.expiresAt,
              contentType: preview.contentType,
              publicUrl: null,
            },
          },
        );
        return await get(resolved.thumbnailUrl$);
      }
      // Public covers and share aliases keep their existing resolver.
      return await get(thumbnailPreview.thumbnailUrl$);
    }),
  };
}

/** One page's entries, each created once with its own favorite status. */
function createCatalogArtifacts(
  page: CatalogPageResponse,
  mountedDetails$?: Computed<ReadonlySet<string>>,
): CatalogArtifactSignal[] {
  const favoriteStatuses$ = page.requestFavoriteStatuses$;
  const hasFavoriteStatus = Boolean(page.favoriteStatuses ?? favoriteStatuses$);
  const artifacts = new Map(
    page.artifacts.map((artifact) => {
      return [artifact.id, catalogArtifact(page, artifact)] as const;
    }),
  );
  const entry = (id: string, favoritedAt?: string): CatalogArtifactSignal => {
    return {
      id,
      artifact: artifacts.get(id) ?? null,
      ...(favoritedAt === undefined ? {} : { favoritedAt }),
      hasFavoriteStatus,
      favorited$: computed(async (get) => {
        return favoriteStatuses$
          ? (await get(favoriteStatuses$))[id]
          : page.favoriteStatuses?.[id];
      }),
      renderDetails$: computed((get) => {
        return mountedDetails$ ? get(mountedDetails$).has(id) : true;
      }),
    };
  };
  return page.favorites
    ? page.favorites.map((favorite) => {
        return entry(favorite.artifactId, favorite.createdAt);
      })
    : page.artifacts.map((artifact) => {
        return entry(artifact.id);
      });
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
  readonly content$: Computed<Promise<ArtifactCatalogContent>>;
  /** The collection the loaded list was fetched for. */
  /** The query the loaded list answers. */
  readonly contentIdentity$: Computed<Promise<CatalogIdentity>>;
  /** The current query; it differs from `contentIdentity$` while refetching. */
  readonly queryIdentity$: Computed<CatalogIdentity>;
  /** One signal per loaded artifact, in server order. */
  readonly artifacts$: Computed<Promise<readonly CatalogArtifactSignal[]>>;
  readonly pagingState$: Computed<"idle" | "loading" | "error">;
  readonly loadMore$: Command<Promise<void>, [AbortSignal]>;
  readonly loadThroughArtifact$: Command<Promise<void>, [string, AbortSignal]>;
}

export interface ArtifactCatalogSignals extends Omit<
  ArtifactCatalogViewSignals,
  "reload$"
> {
  readonly reload$: Command<void, [AbortSignal]>;
  readonly libraryResults$: Computed<
    Promise<{
      readonly artifacts: readonly CatalogArtifactSignal[];
      readonly contentRef$: ReturnType<typeof createCatalogContentRef>;
      readonly contentCommitted$: ReturnType<
        typeof createArtifactLibraryViewport
      >["contentCommitted$"];
    }>
  >;
  readonly collection$: Computed<ArtifactLibraryCollection>;
  readonly selectedCategory$: Computed<ArtifactCatalogCategory | null>;
  readonly selectedKind$: Computed<ArtifactCatalogKind | null>;
  readonly search$: Computed<string>;
  readonly isSearchQuery$: Computed<boolean>;
  readonly firstPage$: Computed<Promise<CatalogList>>;
  readonly setSearch$: Command<void, [string, AbortSignal]>;
  readonly direction$: Computed<ArtifactCatalogDirection>;
  readonly initializeQuery$: Command<void, [ArtifactCatalogQuery, AbortSignal]>;
  readonly cancelQuery$: Command<void, [boolean]>;
}

async function loadLibraryPreviews(
  createClient: ApiClientFactory,
  artifactIds: string[],
  signal: AbortSignal,
) {
  signal.throwIfAborted();
  const response = await accept(
    createClient(artifactLibraryPreviewsContract).resolve({
      body: { artifactIds },
      fetchOptions: { signal },
    }),
    [200],
    signal,
    { showErrorToast: false },
  );
  signal.throwIfAborted();
  return response.body.previews;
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

function createFavoritesRead(
  createClient: ApiClientFactory,
  query: ArtifactCatalogListClientQuery,
) {
  return async (signal: AbortSignal | undefined, showErrorToast = true) => {
    const response = await accept(
      createClient(artifactFavoritesContract).list({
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
      { showErrorToast },
    );
    return response.body;
  };
}

async function readLibraryPage(
  createClient: ApiClientFactory,
  query: ArtifactCatalogListClientQuery,
  collection: ArtifactLibraryCollection,
  signal: AbortSignal,
  prefetch = false,
): Promise<LibraryResult> {
  signal.throwIfAborted();
  if (collection === "favorites") {
    const result = await createFavoritesRead(createClient, query)(
      signal,
      !prefetch,
    );
    signal.throwIfAborted();
    return {
      artifacts: result.favorites.flatMap((favorite) => {
        return favorite.artifact ? [favorite.artifact] : [];
      }),
      nextCursor: result.nextCursor,
      favorites: result.favorites,
    };
  }
  const result = await accept(
    createClient(artifactCatalogContract).list({
      query,
      fetchOptions: { signal },
    }),
    [200],
    signal,
  );
  signal.throwIfAborted();
  return result.body;
}

function libraryPageResources(
  createClient: ApiClientFactory,
  { query, result }: LibraryHistoryEntry["pages"][number],
  favoritesEnabled: boolean,
  signal: AbortSignal,
  returning: boolean,
): CatalogPageResponse {
  const favorites = result.favorites;
  if (favorites) {
    return {
      ...result,
      favoriteStatuses: Object.fromEntries(
        favorites.map((favorite) => {
          return [favorite.artifactId, true];
        }),
      ),
      favoriteCovers$: computed(async (get) => {
        // Returning to a saved list requires current viewer authorization.
        const items = returning
          ? (
              await createFavoritesRead(get(apiClient$), query)(
                undefined,
                false,
              )
            ).favorites
          : favorites;
        return new Map(
          items.map((favorite) => {
            return [
              favorite.artifactId,
              favorite.artifact?.thumbnail?.url ?? null,
            ];
          }),
        );
      }),
    };
  }
  const page: CatalogPageResponse = favoritesEnabled
    ? {
        ...result,
        requestFavoriteStatuses$: computed((get) => {
          get(artifactFavoritesReload$);
          return loadFavoriteStatuses(get(apiClient$), result);
        }),
      }
    : result;
  const artifactIds = result.artifacts
    .filter((artifact) => {
      return (
        artifact.thumbnail &&
        parseArtifactReference(
          publicAttachmentUrl(artifact.thumbnail.url),
          location.origin,
        )
      );
    })
    .map(({ id }) => {
      return id;
    });
  // A batch belongs to the page that loaded these rows. Its completion does
  // not delay the titles. The individual cards share the same response.
  if (!artifactIds.length) {
    return page;
  }
  const previews = loadLibraryPreviews(createClient, artifactIds, signal);
  detach(previews, Reason.Deferred, "load Library cover batch");
  return {
    ...page,
    thumbnailPreviews$: computed(() => {
      return previews;
    }),
  };
}

async function readLibraryResults(
  identity: CatalogIdentity,
  createClient: ApiClientFactory,
  mountedDetails$: Computed<ReadonlySet<string>>,
  signal: AbortSignal,
): Promise<CatalogList> {
  const { query, history, collection, favoritesEnabled } = await identity.query;
  signal.throwIfAborted();
  if (!history) {
    return { identity, artifacts: [], nextCursor: null };
  }
  const returning =
    history.pages.length > 0 && history.prefetchedAt === undefined;
  if (history.prefetchedAt !== undefined) {
    if (monotonicNow() - history.prefetchedAt > FAVORITES_PREFETCH_MAX_AGE_MS) {
      history.pages.length = 0;
    }
    history.prefetchedAt = undefined;
  }
  if (!history.pages.length) {
    const result = await readLibraryPage(
      createClient,
      query,
      collection,
      signal,
    );
    signal.throwIfAborted();
    history.pages.push({ query, result });
  }
  const artifacts = history.pages.flatMap((entry) => {
    return createCatalogArtifacts(
      libraryPageResources(
        createClient,
        entry,
        favoritesEnabled,
        signal,
        returning,
      ),
      mountedDetails$,
    );
  });
  return {
    identity,
    artifacts,
    nextCursor: history.pages.at(-1)?.result.nextCursor ?? null,
  };
}

function createCatalogSource(query$: Computed<Promise<CatalogQuerySnapshot>>) {
  const { reloadVersion$, invalidate$ } = createCatalogReloadSignals();
  const identity$ = computed((get): CatalogIdentity => {
    get(artifactCatalogReload$);
    get(reloadVersion$);
    return { query: get(query$) };
  });
  const firstPage$ = computed(async (get): Promise<CatalogList> => {
    const identity = get(identity$);
    const { query } = await identity.query;
    const result = await accept(
      get(apiClient$)(artifactCatalogContract).list({ query }),
      [200],
    );
    return {
      identity,
      artifacts: createCatalogArtifacts(result.body),
      nextCursor: result.body.nextCursor,
    };
  });
  return { reloadVersion$, invalidate$, identity$, firstPage$ };
}

interface CatalogSource {
  readonly identity$: Computed<CatalogIdentity>;
  readonly firstPage$: Computed<Promise<CatalogList>>;
  readonly mountedDetails$?: Computed<ReadonlySet<string>>;
}

/**
 * The loaded artifacts of one view. `artifacts$` holds one signal per loaded
 * artifact, created once; load more appends to it, so the entries already
 * loaded keep their identity.
 */
function createCatalogListSignals(
  firstPage$: CatalogSource["firstPage$"],
  internalLoaded$: State<CatalogList | null>,
) {
  /** The loaded metadata. Favorite controls resolve their own status. */
  const list$ = computed(async (get): Promise<CatalogList> => {
    const firstPage = await get(firstPage$);
    const loaded = get(internalLoaded$);
    return loaded?.identity === firstPage.identity ? loaded : firstPage;
  });

  return {
    list$,
    artifacts$: computed(
      async (get): Promise<readonly CatalogArtifactSignal[]> => {
        return (await get(list$)).artifacts;
      },
    ),
    /** The loaded artifacts as one page for catalog consumers. */
    catalog$: computed(async (get): Promise<ArtifactCatalogPage> => {
      const list = await get(list$);
      return {
        artifacts: list.artifacts.flatMap(({ artifact }) => {
          return artifact ? [artifact] : [];
        }),
        nextCursor: list.nextCursor,
      };
    }),
    content$: computed(async (get): Promise<ArtifactCatalogContent> => {
      const list = await get(list$);
      if (list.artifacts.length > 0) {
        return "results";
      }
      // An empty favorites page can still be followed by more favorites.
      const { favoritesEnabled, collection } = await list.identity.query;
      return favoritesEnabled && collection === "favorites" && list.nextCursor
        ? "emptyWithMore"
        : "empty";
    }),
    contentIdentity$: computed(async (get): Promise<CatalogIdentity> => {
      return (await get(list$)).identity;
    }),
  };
}

function createCatalogPagingSignals({
  identity$,
  firstPage$,
  mountedDetails$,
}: CatalogSource) {
  const internalLoaded$ = state<CatalogList | null>(null);
  const operation$ = state<CatalogPagingOperation | null>(null);
  const pagingState$ = computed((get): "idle" | "loading" | "error" => {
    const operation = get(operation$);
    if (!operation || operation.identity !== get(identity$)) {
      return "idle";
    }
    return operation.request ? "loading" : "error";
  });
  const resetPages$ = command(({ set }) => {
    set(internalLoaded$, null);
  });
  const { list$, ...listSignals } = createCatalogListSignals(
    firstPage$,
    internalLoaded$,
  );

  const loadPage$ = command(
    async (
      { get, set },
      identity: CatalogIdentity,
      signal: AbortSignal,
    ): Promise<void> => {
      const loaded = get(internalLoaded$);
      const current = () => {
        return get(identity$) === identity && get(internalLoaded$) === loaded;
      };
      const list = await get(list$);
      signal.throwIfAborted();
      if (!current() || list.identity !== identity) {
        return;
      }
      const cursor = list.nextCursor;
      if (!cursor) {
        return;
      }
      const snapshot = await identity.query;
      signal.throwIfAborted();
      if (!current()) {
        return;
      }
      const query = { ...snapshot.query, cursor };
      const createClient = get(apiClient$);
      const result = snapshot.history
        ? await readLibraryPage(
            createClient,
            query,
            snapshot.collection,
            signal,
          )
        : (
            await accept(
              createClient(artifactCatalogContract).list({
                query,
                fetchOptions: { signal },
              }),
              [200],
              signal,
            )
          ).body;
      signal.throwIfAborted();
      if (!current()) {
        return;
      }
      const entry = { query, result };
      snapshot.history?.pages.push(entry);
      const page = snapshot.history
        ? libraryPageResources(
            createClient,
            entry,
            snapshot.favoritesEnabled,
            signal,
            false,
          )
        : result;
      set(internalLoaded$, {
        identity,
        artifacts: [
          ...list.artifacts,
          ...createCatalogArtifacts(page, mountedDetails$),
        ],
        nextCursor: page.nextCursor,
      });
    },
  );
  const loadMore$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      signal.throwIfAborted();
      const identity = get(identity$);
      const previous = get(operation$);
      if (previous?.identity === identity && previous.request) {
        await previous.request;
        signal.throwIfAborted();
        return;
      }
      const operation = {
        identity,
        request: set(loadPage$, identity, signal),
      };
      set(operation$, operation);
      using _paging = {
        [Symbol.dispose]() {
          // Only the owner can release this cursor. Cancellation leaves it
          // available for scrolling again. A failed load needs a manual retry.
          if (get(operation$) === operation) {
            set(
              operation$,
              signal.aborted ? null : { identity, request: null },
            );
          }
        },
      };
      await operation.request;
      signal.throwIfAborted();
      if (get(operation$) === operation) {
        set(operation$, null);
      }
    },
  );

  return {
    ...listSignals,
    pagingState$,
    loadMore$,
    resetPages$,
  };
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

function createCatalogPagingView(source: CatalogSource) {
  const {
    catalog$,
    content$,
    contentIdentity$,
    artifacts$,
    pagingState$,
    loadMore$,
    resetPages$,
  } = createCatalogPagingSignals(source);

  const loadThroughArtifact$ = command(
    async ({ get, set }, artifactId: string, signal: AbortSignal) => {
      const identity = get(source.identity$);
      let loaded = await get(catalog$);
      signal.throwIfAborted();
      if (get(source.identity$) !== identity) {
        return;
      }
      while (
        loaded.nextCursor &&
        !loaded.artifacts.some((artifact) => {
          return artifact.id === artifactId;
        })
      ) {
        const loadedCount = loaded.artifacts.length;
        const loadedCursor = loaded.nextCursor;
        await set(loadMore$, signal);
        signal.throwIfAborted();
        if (get(source.identity$) !== identity) {
          return;
        }
        loaded = await get(catalog$);
        signal.throwIfAborted();
        if (get(source.identity$) !== identity) {
          return;
        }
        if (
          loaded.artifacts.length === loadedCount &&
          loaded.nextCursor === loadedCursor
        ) {
          return;
        }
      }
    },
  );

  return {
    catalog$,
    content$,
    contentIdentity$,
    queryIdentity$: source.identity$,
    artifacts$,
    pagingState$,
    loadMore$,
    loadThroughArtifact$,
    resetPages$,
  };
}

function createCatalogView(
  selectedId$: Computed<string | null> | State<string | null>,
  source: ReturnType<typeof createCatalogSource> & {
    chatThreadId: string;
  },
) {
  return {
    ...createCatalogPagingView(source),
    ...createCatalogSelectionSignals(selectedId$, source),
  };
}

function createCatalogReloadSignals() {
  const version$ = state(0);
  return {
    reloadVersion$: computed((get) => {
      return get(version$);
    }),
    invalidate$: command(({ set }) => {
      set(version$, (version) => {
        return version + 1;
      });
    }),
  };
}

function createCatalogContentRef(
  layout: ReturnType<typeof createArtifactLibraryViewport>,
  entry: LibraryHistoryEntry,
) {
  return onRef(
    command(({ set }, content: HTMLDivElement, signal: AbortSignal) => {
      const viewport = content.closest<HTMLElement>(
        '[data-slot="scroll-area-viewport"]',
      );
      if (!viewport) {
        return;
      }
      const previousTop = entry.scrollTop;
      const targetId = content.dataset.artifactScrollTarget;
      const containsTarget =
        targetId &&
        content.querySelector(`[data-artifact-id="${CSS.escape(targetId)}"]`);
      // An explicit history or deep-link target owns the initial positioning.
      if (previousTop !== null || !containsTarget) {
        viewport.scrollTop = previousTop ?? 0;
      }
      const rememberScroll = () => {
        entry.scrollTop = viewport.scrollTop;
      };
      rememberScroll();
      viewport.addEventListener("scroll", rememberScroll, { signal });
      set(layout.observe$, content, viewport, signal);
    }),
  );
}

// One route owns one list. Only completed responses can be reused by
// another route with the same workspace, keyword and order.
function createLibraryHistory(query$: State<ArtifactCatalogQuery>) {
  const reload$ = state(0);
  const search$ = computed((get) => {
    return get(query$).search;
  });
  const direction$ = computed((get) => {
    return get(query$).direction;
  });
  const all$ = computed((get) => {
    get(authenticatedSessionKey$);
    get(artifactCatalogReload$);
    get(reload$);
    get(search$);
    get(direction$);
    return new Map<string, LibraryHistoryEntry>();
  });
  const favorites$ = computed((get) => {
    get(all$);
    get(artifactFavoritesReload$);
    return new Map<string, LibraryHistoryEntry>();
  });
  return {
    all$,
    favorites$,
    search$,
    direction$,
    clear$: command(({ set }) => {
      set(reload$, (n) => {
        return n + 1;
      });
    }),
  };
}

async function libraryQuery(
  filters: ArtifactCatalogQuery,
  keyword: Promise<string>,
  history?: LibraryHistoryEntry,
): Promise<CatalogQuerySnapshot> {
  const { kind, category, direction, collection = "all" } = filters;
  const search = await keyword;
  return {
    query: {
      limit: ARTIFACT_CATALOG_PAGE_SIZE,
      ...(kind ? { kind } : {}),
      ...(category ? { category } : {}),
      direction,
      ...(search ? { keyword: search } : {}),
    },
    favoritesEnabled: filters.favoritesEnabled,
    collection,
    history,
  };
}

function createLibraryPage(
  identity: CatalogIdentity,
  entry: LibraryHistoryEntry,
  layout: ReturnType<typeof createArtifactLibraryViewport>,
  firstPage: Promise<CatalogList>,
  signal?: AbortSignal,
) {
  const firstPage$ = computed(() => {
    return firstPage;
  });
  const view = createCatalogPagingView({
    firstPage$,
    identity$: computed(() => {
      return identity;
    }),
    mountedDetails$: layout.mountedDetails$,
  });
  return {
    view,
    firstPage$,
    contentRef$: createCatalogContentRef(layout, entry),
    contentCommitted$: layout.contentCommitted$,
    loadMore$: command(({ set }, owner: AbortSignal) => {
      return signal
        ? set(view.loadMore$, AbortSignal.any([signal, owner]))
        : Promise.resolve();
    }),
    loadThroughArtifact$: command(({ set }, id: string, owner: AbortSignal) => {
      return signal
        ? set(view.loadThroughArtifact$, id, AbortSignal.any([signal, owner]))
        : Promise.resolve();
    }),
  };
}

function createFavoritesPrefetch(
  history: ReturnType<typeof createLibraryHistory>,
) {
  return command(
    async (
      { get },
      page: ReturnType<typeof createLibraryPage>,
      signal: AbortSignal,
    ) => {
      const first = await get(page.firstPage$);
      signal.throwIfAborted();
      const { query, favoritesEnabled, collection } =
        await first.identity.query;
      signal.throwIfAborted();
      if (!favoritesEnabled || collection !== "all") {
        return;
      }
      const entry = historyEntry(
        get(history.favorites$),
        query.category ?? "all",
      );
      if (entry.pages.length) {
        return;
      }
      const started = monotonicNow();
      const result = await readLibraryPage(
        get(apiClient$),
        query,
        "favorites",
        signal,
        true,
      );
      signal.throwIfAborted();
      entry.prefetchedAt = started;
      entry.pages.push({ query, result });
    },
  );
}

function createActiveCatalogView(
  page$: Computed<ReturnType<typeof createLibraryPage>>,
) {
  return {
    catalog$: computed((get) => {
      return get(get(page$).view.catalog$);
    }),
    content$: computed((get) => {
      return get(get(page$).view.content$);
    }),
    contentIdentity$: computed((get) => {
      return get(get(page$).view.contentIdentity$);
    }),
    queryIdentity$: computed((get) => {
      return get(get(page$).view.queryIdentity$);
    }),
    artifacts$: computed((get) => {
      return get(get(page$).view.artifacts$);
    }),
    libraryResults$: computed(async (get) => {
      const page = get(page$);
      return {
        artifacts: await get(page.view.artifacts$),
        contentRef$: page.contentRef$,
        contentCommitted$: page.contentCommitted$,
      };
    }),
    pagingState$: computed((get) => {
      return get(get(page$).view.pagingState$);
    }),
    loadMore$: command(({ get, set }, signal: AbortSignal) => {
      return set(get(page$).loadMore$, signal);
    }),
    loadThroughArtifact$: command(
      ({ get, set }, id: string, signal: AbortSignal) => {
        return set(get(page$).loadThroughArtifact$, id, signal);
      },
    ),
  };
}

function createLibraryReader(
  filters$: State<ArtifactCatalogQuery>,
  history: ReturnType<typeof createLibraryHistory>,
  current$: State<ReturnType<typeof createLibraryPage> | null>,
) {
  const prefetchFavorites$ = createFavoritesPrefetch(history);
  const resetQuery$ = resetSignal();
  const debounce$ = debounceCommand(
    command((_context, search: string, signal: AbortSignal) => {
      signal.throwIfAborted();
      return search.trim();
    }),
    ARTIFACT_CATALOG_SEARCH_DEBOUNCE_MS,
  );
  const read$ = command(
    (
      { get, set },
      filters: ArtifactCatalogQuery,
      debounce: boolean,
      parent: AbortSignal,
    ) => {
      parent.throwIfAborted();
      const signal = set(resetQuery$, parent);
      const search = filters.search.trim();
      const keyword =
        debounce && search
          ? set(debounce$, search, signal)
          : Promise.resolve(search);
      set(filters$, filters);
      const pages = get(
        filters.collection === "favorites" ? history.favorites$ : history.all$,
      );
      const key =
        filters.category ?? (filters.kind ? "kind:" + filters.kind : "all");
      const entry = historyEntry(pages, key);
      const layout = createArtifactLibraryViewport();
      const identity: CatalogIdentity = {
        query: libraryQuery(filters, keyword, entry),
      };
      const firstPage = readLibraryResults(
        identity,
        get(apiClient$),
        layout.mountedDetails$,
        signal,
      );
      const page = createLibraryPage(
        identity,
        entry,
        layout,
        firstPage,
        signal,
      );
      set(current$, page);
      detach(
        set(prefetchFavorites$, page, signal),
        Reason.Deferred,
        "prepare the current Library page and its favorites",
      );
    },
  );
  return { read$, resetQuery$ };
}

export function createArtifactCatalogSignals(): ArtifactCatalogSignals {
  const initial: ArtifactCatalogQuery = {
    favoritesEnabled: false,
    kind: null,
    category: null,
    search: "",
    direction: "desc",
  };
  const filters$ = state(initial);
  const history = createLibraryHistory(filters$);
  const selectionReload = createCatalogReloadSignals();
  const selection = createCatalogSelectionSignals(
    libraryArtifactId$,
    selectionReload,
  );
  const current$ = state<ReturnType<typeof createLibraryPage> | null>(null);
  const page$ = computed((get) => {
    const current = get(current$);
    if (current) {
      return current;
    }
    const identity = {
      query: libraryQuery(initial, Promise.resolve("")),
    };
    return createLibraryPage(
      identity,
      { pages: [], scrollTop: null },
      createArtifactLibraryViewport(),
      Promise.resolve({ identity, artifacts: [], nextCursor: null }),
    );
  });
  const view = createActiveCatalogView(page$);

  const { read$, resetQuery$ } = createLibraryReader(
    filters$,
    history,
    current$,
  );
  const refresh$ = command(({ get, set }, signal: AbortSignal) => {
    set(read$, get(filters$), false, signal);
  });
  return {
    ...selection,
    ...view,
    collection$: computed((get) => {
      return get(filters$).collection ?? "all";
    }),
    selectedCategory$: computed((get) => {
      return get(filters$).category;
    }),
    selectedKind$: computed((get) => {
      return get(filters$).kind;
    }),
    search$: history.search$,
    firstPage$: computed((get) => {
      return get(get(page$).firstPage$);
    }),
    isSearchQuery$: computed((get) => {
      return Boolean(get(history.search$).trim());
    }),
    setSearch$: command(({ get, set }, search: string, signal: AbortSignal) => {
      const filters = get(filters$);
      if (filters.search !== search) {
        set(read$, { ...filters, search }, true, signal);
      }
    }),
    direction$: history.direction$,
    initializeQuery$: command(
      ({ set }, query: ArtifactCatalogQuery, signal: AbortSignal) => {
        set(selection.refreshArtifactPreviews$);
        set(selectionReload.invalidate$);
        set(setActiveLibrary$, {
          signal,
          favorites: query.collection === "favorites",
          refresh$,
        });
        set(read$, query, false, signal);
      },
    ),
    cancelQuery$: command(({ set }, staying: boolean) => {
      set(setActiveLibrary$, null);
      set(resetQuery$);
      if (!staying) {
        set(current$, null);
        set(history.clear$);
      }
    }),
    reload$: command(({ get, set }, signal: AbortSignal) => {
      if (signal.aborted) {
        return;
      }
      set(history.clear$);
      set(selection.refreshArtifactPreviews$);
      set(selectionReload.invalidate$);
      set(read$, get(filters$), false, signal);
    }),
  };
}

/** Each consumer owns its request cache, cursor and selection. */
function threadCatalog(
  chatThreadId: string,
  selectedId$: Computed<string | null> | State<string | null>,
) {
  const source = {
    ...createCatalogSource(
      computed(() => {
        return Promise.resolve<CatalogQuerySnapshot>({
          query: {
            limit: ARTIFACT_CATALOG_PAGE_SIZE,
            ...(chatThreadId ? { chatThreadId } : {}),
          },
          favoritesEnabled: false,
          collection: "all",
        });
      }),
    ),
    chatThreadId,
  };
  const { resetPages$, ...view } = createCatalogView(selectedId$, source);
  const reload$ = command(({ set }) => {
    set(resetPages$);
    set(view.refreshArtifactPreviews$);
    set(source.invalidate$);
  });
  return { ...view, reload$ };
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
