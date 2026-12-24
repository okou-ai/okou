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
import { artifactCatalogRevision$ } from "../artifact-deletion.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { pageSignal$ } from "../page-signal.ts";
import {
  artifactFavoritesEnabled$,
  artifactFavoritesRevision$,
} from "../artifact-favorites.ts";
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
  readonly category: ArtifactCatalogCategory | null;
  readonly kind: ArtifactCatalogKind | null;
  readonly search: string;
  readonly direction: ArtifactCatalogDirection;
  readonly collection?: ArtifactLibraryCollection;
}

type CatalogPageRequest = (
  createClient: ApiClientFactory,
  query: ArtifactCatalogListClientQuery,
  options: {
    readonly favoritesEnabled: boolean;
    readonly collection: ArtifactLibraryCollection;
    readonly activation$: State<CatalogTabActivation | null>;
    readonly prefetch?: boolean;
  },
  signal?: AbortSignal,
) => Promise<CatalogPageResponse>;

interface CatalogTabFilter {
  readonly kind: ArtifactCatalogKind | null;
  readonly category: ArtifactCatalogCategory | null;
  readonly collection: ArtifactLibraryCollection;
}

interface CatalogTabActivation {
  readonly startedAt: number;
  readonly run: <T>(
    request: (signal: AbortSignal) => Promise<T>,
    owner: AbortSignal,
  ) => Promise<T>;
}

interface CatalogQuerySnapshot {
  readonly query: ArtifactCatalogListClientQuery;
  readonly favoritesEnabled: boolean;
  readonly collection: ArtifactLibraryCollection;
  readonly library?: {
    readonly request: CatalogPageRequest | null;
    readonly activation$: State<CatalogTabActivation | null>;
  };
}

/** One catalog query; a new identity means the list is refetched. */
export interface CatalogIdentity {
  readonly revision: number;
  readonly reloadVersion: number;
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
  readonly request: Promise<void>;
  readonly result: PromiseSettledResult<void> | null;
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
  readonly contentCollection$: Computed<Promise<ArtifactLibraryCollection>>;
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

export interface ArtifactCatalogSignals extends ArtifactCatalogViewSignals {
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
  readonly setCollection$: Command<void, [ArtifactLibraryCollection]>;
  readonly selectedCategory$: Computed<ArtifactCatalogCategory | null>;
  readonly setCategory$: Command<void, [ArtifactCatalogCategory | null]>;
  readonly selectedKind$: Computed<ArtifactCatalogKind | null>;
  readonly search$: Computed<string>;
  readonly isSearchQuery$: Computed<boolean>;
  readonly firstPage$: Computed<Promise<CatalogList>>;
  readonly setSearch$: Command<Promise<void>, [string, AbortSignal]>;
  readonly direction$: Computed<ArtifactCatalogDirection>;
  readonly setDirection$: Command<void, [ArtifactCatalogDirection]>;
  readonly initializeQuery$: Command<void, [ArtifactCatalogQuery, AbortSignal]>;
  readonly cancelQuery$: Command<void, []>;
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
  signal: AbortSignal,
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
      fetchOptions: { signal },
    }),
    [200],
    signal,
  );
  return statuses.body.favorites;
}

function createFavoritesRead(
  createClient: ApiClientFactory,
  query: ArtifactCatalogListClientQuery,
) {
  return async (signal: AbortSignal, showErrorToast = true) => {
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

function artifactLibraryPageRequest(
  ownerSignal: AbortSignal,
): CatalogPageRequest {
  return async (createClient, query, options, signal) => {
    const { favoritesEnabled, collection, activation$ } = options;
    const requestSignal = signal
      ? AbortSignal.any([ownerSignal, signal])
      : ownerSignal;
    requestSignal.throwIfAborted();
    const runForTab = <T>(
      active: CatalogTabActivation,
      request: (signal: AbortSignal) => Promise<T>,
    ) => {
      return active.run(request, ownerSignal);
    };
    if (favoritesEnabled && collection === "favorites") {
      const readFavorites = createFavoritesRead(createClient, query);
      const refreshCovers = (signal: AbortSignal) => {
        return readFavorites(signal, false);
      };
      const requestedAt = monotonicNow();
      const result = await readFavorites(requestSignal, !options.prefetch);
      requestSignal.throwIfAborted();
      return {
        artifacts: result.favorites.flatMap((favorite) => {
          return favorite.artifact ? [favorite.artifact] : [];
        }),
        nextCursor: result.nextCursor,
        favorites: result.favorites,
        favoriteStatuses: Object.fromEntries(
          result.favorites.map((favorite) => {
            return [favorite.artifactId, true];
          }),
        ),
        favoriteCovers$: computed(async (get) => {
          const active = get(activation$);
          if (!active) {
            return new Map();
          }
          // The initial response already contains viewer-authorized covers.
          const page =
            active.startedAt <= requestedAt
              ? result
              : await runForTab(active, refreshCovers);
          return new Map(
            page.favorites.map((favorite) => {
              return [
                favorite.artifactId,
                favorite.artifact?.thumbnail?.url ?? null,
              ];
            }),
          );
        }),
      };
    }
    const result = await accept(
      createClient(artifactCatalogContract).list({
        query,
        fetchOptions: { signal: requestSignal },
      }),
      [200],
      requestSignal,
    );
    requestSignal.throwIfAborted();
    const requestFavoriteStatuses = (signal: AbortSignal) => {
      return loadFavoriteStatuses(createClient, result.body, signal);
    };
    const page: CatalogPageResponse = favoritesEnabled
      ? {
          ...result.body,
          requestFavoriteStatuses$: computed((get) => {
            get(artifactFavoritesRevision$);
            const active = get(activation$);
            return active === null
              ? Promise.resolve({})
              : runForTab(active, requestFavoriteStatuses);
          }),
        }
      : result.body;
    const artifactIds = result.body.artifacts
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
    const requestPreviews = (signal: AbortSignal) => {
      return loadLibraryPreviews(createClient, artifactIds, signal);
    };
    return {
      ...page,
      // A cached page keeps its metadata and resolves covers for the visible tab.
      thumbnailPreviews$: computed((get) => {
        const active = get(activation$);
        if (active === null) {
          return Promise.resolve(null);
        }
        return artifactIds.length === 0
          ? Promise.resolve([])
          : runForTab(active, requestPreviews);
      }),
    };
  };
}

function createArtifactLibraryQuerySignals() {
  const internalCollection$ = state<ArtifactLibraryCollection>("all");
  const internalSearch$ = state("");
  const internalKeyword$ = state(Promise.resolve(""));
  const internalDirection$ = state<ArtifactCatalogDirection>("desc");
  const internalRequest$ = state<CatalogPageRequest | null>(null);
  const resetRequests$ = resetSignal();
  const resetSearch$ = resetSignal();
  const restartRequests$ = command(({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const requestSignal = set(resetRequests$, signal);
    set(internalRequest$, () => {
      return artifactLibraryPageRequest(requestSignal);
    });
  });
  const debounceSearch$ = debounceCommand(
    command((_context, search: string, signal: AbortSignal) => {
      signal.throwIfAborted();
      return search.trim();
    }),
    ARTIFACT_CATALOG_SEARCH_DEBOUNCE_MS,
  );
  const setSearch$ = command(
    async (
      { get, set },
      search: string,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();
      if (get(internalSearch$) === search) {
        return;
      }
      const searchSignal = set(resetSearch$, signal);
      set(internalSearch$, search);
      const keyword = search.trim()
        ? set(debounceSearch$, search, searchSignal)
        : Promise.resolve("");
      set(internalKeyword$, keyword);
      set(restartRequests$, signal);
      await keyword;
      signal.throwIfAborted();
      searchSignal.throwIfAborted();
    },
  );
  const setDirection$ = command(
    ({ set }, direction: ArtifactCatalogDirection) => {
      set(internalDirection$, direction);
    },
  );
  const initialize$ = command(
    ({ set }, query: ArtifactCatalogQuery, signal: AbortSignal) => {
      signal.throwIfAborted();
      set(resetSearch$);
      set(internalCollection$, query.collection ?? "all");
      set(internalSearch$, query.search);
      set(internalKeyword$, Promise.resolve(query.search.trim()));
      set(setDirection$, query.direction);
      set(restartRequests$, signal);
    },
  );
  const cancel$ = command(({ get, set }) => {
    set(resetSearch$);
    set(resetRequests$);
    set(internalRequest$, null);
    set(internalKeyword$, Promise.resolve(get(internalSearch$).trim()));
  });
  return {
    collection$: computed((get) => {
      return get(internalCollection$);
    }),
    setCollection$: command(
      ({ set }, collection: ArtifactLibraryCollection) => {
        set(internalCollection$, collection);
      },
    ),
    search$: computed((get) => {
      return get(internalSearch$);
    }),
    keyword$: computed((get) => {
      return get(internalKeyword$);
    }),
    direction$: computed((get) => {
      return get(internalDirection$);
    }),
    request$: computed((get) => {
      return get(internalRequest$);
    }),
    setSearch$,
    setDirection$,
    initialize$,
    restartRequests$,
    cancel$,
  };
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return()<Promise>.identity.query<Promise>.library.activation$
function catalogFirstPageReader(
  identity: CatalogIdentity,
  createClient: ApiClientFactory,
  mountedDetails$?: Computed<ReadonlySet<string>>,
) {
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return<Promise>.identity.query<Promise>.library.activation$
  return async (
    signal?: AbortSignal,
    prefetch = false,
  ): Promise<CatalogList> => {
    const { query, library, ...options } = await identity.query;
    signal?.throwIfAborted();
    // Route setup installs the request owner before mounting this catalog.
    const page = !library
      ? (
          await accept(
            createClient(artifactCatalogContract).list({
              query,
              fetchOptions: { signal },
            }),
            [200],
            signal,
          )
        ).body
      : library.request
        ? await library.request(
            createClient,
            query,
            { ...options, activation$: library.activation$, prefetch },
            signal,
          )
        : { artifacts: [], nextCursor: null };
    return {
      identity,
      artifacts: createCatalogArtifacts(page, mountedDetails$),
      nextCursor: page.nextCursor,
    };
  };
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.reloadVersion$
function createCatalogSource(
  query$: Computed<Promise<CatalogQuerySnapshot>>,
  tab?: {
    readonly collection: ArtifactLibraryCollection;
    readonly mountedDetails$: Computed<ReadonlySet<string>>;
    // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return<Promise>.identity.query<Promise>.library.activation$
    readonly readFirstPage: (
      read: ReturnType<typeof catalogFirstPageReader>,
    ) => Promise<CatalogList>;
  },
) {
  const reloadVersion$ = state(0);
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.query<Promise>.library.activation$
  const identity$ = computed((get): CatalogIdentity => {
    return {
      revision: get(artifactCatalogRevision$),
      reloadVersion:
        get(reloadVersion$) +
        (tab?.collection === "favorites" ? get(artifactFavoritesRevision$) : 0),
      query: get(query$),
    };
  });
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return<Promise>.identity.query<Promise>.library.activation$
  const firstPage$ = computed((get): Promise<CatalogList> => {
    const read = catalogFirstPageReader(
      get(identity$),
      get(apiClient$),
      tab?.mountedDetails$,
    );
    return tab ? tab.readFirstPage(read) : read();
  });
  return {
    reloadVersion$,
    identity$,
    firstPage$,
    mountedDetails$: tab?.mountedDetails$,
  };
}

type CatalogSource = ReturnType<typeof createCatalogSource>;

/**
 * The loaded artifacts of one view. `artifacts$` holds one signal per loaded
 * artifact, created once; load more appends to it, so the entries already
 * loaded keep their identity.
 */
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.contentIdentity$.result<Promise>.query<Promise>.library.activation$
function createCatalogListSignals(
  firstPage$: CatalogSource["firstPage$"],
  internalLoaded$: State<CatalogList | null>,
) {
  /** The loaded metadata. Favorite controls resolve their own status. */
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return<Promise>.identity.query<Promise>.library.activation$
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
    contentCollection$: computed(
      async (get): Promise<ArtifactLibraryCollection> => {
        const list = await get(list$);
        return (await list.identity.query).collection;
      },
    ),
    // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return<Promise>.query<Promise>.library.activation$
    contentIdentity$: computed(async (get): Promise<CatalogIdentity> => {
      return (await get(list$)).identity;
    }),
  };
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.contentIdentity$.result<Promise>.query<Promise>.library.activation$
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
    return operation.result === null
      ? "loading"
      : operation.result.status === "rejected"
        ? "error"
        : "idle";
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
      const page = snapshot.library?.request
        ? await snapshot.library.request(
            createClient,
            query,
            {
              favoritesEnabled: snapshot.favoritesEnabled,
              collection: snapshot.collection,
              activation$: snapshot.library.activation$,
            },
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
      if (previous?.identity === identity && previous.result === null) {
        await previous.request;
        signal.throwIfAborted();
        return;
      }
      const operation: CatalogPagingOperation = {
        identity,
        request: set(loadPage$, identity, signal),
        result: null,
      };
      set(operation$, operation);
      const [result] = await Promise.allSettled([operation.request]);
      if (signal.aborted) {
        if (get(operation$) === operation) {
          set(operation$, null);
        }
        signal.throwIfAborted();
      }
      if (get(operation$) === operation) {
        set(operation$, { ...operation, result });
      }
      if (result.status === "rejected") {
        const reason: unknown = result.reason;
        throw reason;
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

export type LibraryDetailRequest = (
  client: ApiClientFactory,
  artifactId: string,
) => Promise<CatalogArtifactDetail | null>;

export function libraryDetailRequest(
  favorite: boolean,
  signal: AbortSignal,
): LibraryDetailRequest {
  return async (createClient, artifactId) => {
    signal.throwIfAborted();
    const options = { params: { artifactId }, fetchOptions: { signal } };
    if (favorite) {
      const result = await accept(
        createClient(artifactFavoritesContract).get(options),
        [200, 404],
        signal,
      );
      return result.status === 404 ? null : result.body;
    }
    const result = await accept(
      createClient(artifactCatalogContract).get({ ...options, query: {} }),
      [200, 404],
      signal,
    );
    return result.status === 404 ? null : result.body;
  };
}

export function createCatalogSelectionSignals(
  selectedId$: Computed<string | null> | State<string | null>,
  {
    reloadVersion$,
    chatThreadId,
    detailRequest$,
  }: {
    reloadVersion$: State<number>;
    chatThreadId?: string;
    detailRequest$?: State<LibraryDetailRequest | null>;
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
      get(artifactCatalogRevision$);
      get(internalDetailVersion$);
      const artifactId = get(selectedId$);
      if (!artifactId) {
        return null;
      }
      if (detailRequest$) {
        const request = get(detailRequest$);
        return request ? await request(get(apiClient$), artifactId) : null;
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

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.queryIdentity$.result.query<Promise>.library.activation$
function createCatalogPagingView(source: CatalogSource) {
  const {
    catalog$,
    content$,
    contentCollection$,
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
    contentCollection$,
    contentIdentity$,
    queryIdentity$: source.identity$,
    artifacts$,
    pagingState$,
    loadMore$,
    loadThroughArtifact$,
    resetPages$,
  };
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.queryIdentity$.result.query<Promise>.library.activation$
function createCatalogView(
  selectedId$: Computed<string | null> | State<string | null>,
  source: CatalogSource & {
    chatThreadId: string;
  },
) {
  return {
    ...createCatalogPagingView(source),
    ...createCatalogSelectionSignals(selectedId$, source),
  };
}

/** Re-read the first page, discard old cursors, and refresh mutable previews. */
function createCatalogReload$(
  { reloadVersion$ }: { reloadVersion$: State<number> },
  ...invalidations: readonly Command<void, []>[]
) {
  return command(({ set }) => {
    for (const invalidate of invalidations) {
      set(invalidate);
    }
    set(reloadVersion$, (version) => {
      return version + 1;
    });
  });
}

function createCatalogContentRef(
  layout: ReturnType<typeof createArtifactLibraryViewport>,
) {
  const scrollTop$ = state<number | null>(null);
  return onRef(
    command(({ get, set }, content: HTMLDivElement, signal: AbortSignal) => {
      const viewport = content.closest<HTMLElement>(
        '[data-slot="scroll-area-viewport"]',
      );
      if (!viewport) {
        return;
      }
      const previousTop = get(scrollTop$);
      const targetId = content.dataset.artifactScrollTarget;
      const containsTarget =
        targetId &&
        content.querySelector(`[data-artifact-id="${CSS.escape(targetId)}"]`);
      // An explicit history or deep-link target owns the initial positioning.
      if (previousTop !== null || !containsTarget) {
        viewport.scrollTop = previousTop ?? 0;
      }
      const rememberScroll = () => {
        set(scrollTop$, viewport.scrollTop);
      };
      rememberScroll();
      viewport.addEventListener("scroll", rememberScroll, { signal });
      set(layout.observe$, content, viewport, signal);
    }),
  );
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.activation$
function createCatalogTab(
  {
    keyword,
    direction,
    request,
  }: {
    keyword: Promise<string>;
    direction: ArtifactCatalogDirection;
    request: CatalogPageRequest | null;
  },
  filter: CatalogTabFilter,
) {
  const resetActive$ = resetSignal();
  const layout = createArtifactLibraryViewport();
  const activation$ = state<CatalogTabActivation | null>(null);
  let activeSignal: AbortSignal | undefined;
  let prefetchSignal: AbortSignal | undefined;
  let prefetchedAt: number | undefined;
  let firstPageRequest: object | undefined;
  let retryFirstPage = false;
  const { kind, category, collection } = filter;
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return<Promise>.library.activation$
  const query$ = computed(async (get): Promise<CatalogQuerySnapshot> => {
    const favoritesEnabled = get(artifactFavoritesEnabled$);
    const search = await keyword;
    return {
      query: {
        limit: ARTIFACT_CATALOG_PAGE_SIZE,
        ...(kind ? { kind } : {}),
        ...(category ? { category } : {}),
        direction,
        ...(search ? { keyword: search } : {}),
      },
      favoritesEnabled: await favoritesEnabled,
      collection,
      library: { request, activation$ },
    };
  });
  const source = createCatalogSource(query$, {
    collection,
    mountedDetails$: layout.mountedDetails$,
    // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return<Promise>.identity.query<Promise>.library.activation$
    readFirstPage: (read) => {
      const request = {};
      firstPageRequest = request;
      const prefetch = !activeSignal && prefetchSignal;
      if (prefetch) {
        prefetchedAt = monotonicNow();
      }
      return read(activeSignal ?? prefetchSignal, Boolean(prefetch)).finally(
        () => {
          if (firstPageRequest === request) {
            firstPageRequest = undefined;
          }
        },
      );
    },
  });
  const view = createCatalogPagingView(source);
  return {
    filter,
    view,
    firstPage$: source.firstPage$,
    contentRef$: createCatalogContentRef(layout),
    contentCommitted$: layout.contentCommitted$,
    activation$,
    prefetch$: command(async ({ get }, signal: AbortSignal) => {
      if (activeSignal || prefetchSignal || retryFirstPage) {
        return;
      }
      prefetchSignal = signal;
      const [result] = await Promise.allSettled([
        get(source.firstPage$),
      ]).finally(() => {
        prefetchSignal = undefined;
      });
      if (signal.aborted) {
        retryFirstPage ||= result.status === "rejected" && !activeSignal;
        return;
      }
      retryFirstPage ||= result.status === "rejected" && !activeSignal;
    }),
    activate$: command(({ set }, signal: AbortSignal) => {
      const active = set(resetActive$, signal);
      set(layout.reset$);
      activeSignal = active;
      const now = monotonicNow();
      const freshPrefetch =
        prefetchedAt !== undefined &&
        (firstPageRequest !== undefined ||
          now - prefetchedAt <= FAVORITES_PREFETCH_MAX_AGE_MS);
      if (
        retryFirstPage ||
        prefetchSignal?.aborted ||
        (prefetchedAt !== undefined && !freshPrefetch)
      ) {
        // Retry an aborted page or an unused, expired prefetch on entry.
        retryFirstPage = false;
        set(source.reloadVersion$, (version) => {
          return version + 1;
        });
      }
      set(activation$, {
        // A fresh prefetched first page already has viewer-authorized covers.
        startedAt: freshPrefetch ? (prefetchedAt ?? now) : now,
        run: (request, owner) => {
          return request(AbortSignal.any([active, owner]));
        },
      });
      prefetchedAt = undefined;
    }),
    deactivate$: command(({ set }) => {
      if (activeSignal && firstPageRequest) {
        retryFirstPage = true;
        firstPageRequest = undefined;
      }
      activeSignal = undefined;
      set(resetActive$);
      set(activation$, null);
    }),
  };
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.result[].tab$.result.activation$
function createCatalogTabCache(
  library: ReturnType<typeof createArtifactLibraryQuerySignals>,
) {
  // The finite set of tabs belongs to one page, search, sort, and account.
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return[].tab$.result.activation$
  return computed((get) => {
    get(authenticatedSessionKey$);
    const snapshot = {
      request: get(library.request$),
      keyword: get(library.keyword$),
      direction: get(library.direction$),
    };
    const filters = [
      { kind: null, category: null },
      ...catalogCategories.map((category) => {
        return { kind: null, category };
      }),
      ...catalogKinds.map((kind) => {
        return { kind, category: null };
      }),
    ];
    const collections: readonly ArtifactLibraryCollection[] = [
      "all",
      "favorites",
    ];
    // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return[].tab$.result.activation$
    return collections.flatMap((collection) => {
      // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.tab$.result.activation$
      return filters.map((filter) => {
        const key = { ...filter, collection };
        // Keep one graph per visited or prefetched tab for this query.
        return {
          filter: key,
          // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.activation$
          tab$: computed(() => {
            return createCatalogTab(snapshot, key);
          }),
        };
      });
    });
  });
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.selectedTab$.result.activation$
function createCatalogTabs(
  source: {
    kind$: State<ArtifactCatalogKind | null>;
    category$: State<ArtifactCatalogCategory | null>;
  },
  library: ReturnType<typeof createArtifactLibraryQuerySignals>,
) {
  const tabs$ = createCatalogTabCache(library);
  const resetPrefetch$ = resetSignal();
  const prefetchTarget$ = state<ReturnType<typeof createCatalogTab> | null>(
    null,
  );
  const cancelPrefetch$ = command(({ set }) => {
    set(resetPrefetch$);
    set(prefetchTarget$, null);
  });
  // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.activation$
  const selectedTab$ = computed((get) => {
    const kind = get(source.kind$);
    const category = get(source.category$);
    const collection = get(library.collection$);
    const tab = get(tabs$).find(({ filter }) => {
      return (
        filter.kind === kind &&
        filter.category === category &&
        filter.collection === collection
      );
    });
    if (!tab) {
      throw new Error("Unsupported artifact catalog tab");
    }
    return get(tab.tab$);
  });
  const prefetchFavorites$ = command(
    async (
      { get, set },
      tab: ReturnType<typeof createCatalogTab>,
      active: AbortSignal,
      page: AbortSignal,
    ) => {
      if (!(await get(artifactFavoritesEnabled$)) || active.aborted) {
        return;
      }
      // Let the current catalog request finish before adding background work.
      const [loaded] = await Promise.allSettled([get(tab.view.artifacts$)]);
      if (loaded.status !== "fulfilled" || active.aborted) {
        return;
      }
      const target = get(tabs$).find(({ filter }) => {
        return (
          filter.collection === "favorites" &&
          filter.kind === null &&
          filter.category === tab.filter.category
        );
      });
      if (!target) {
        return;
      }
      const favorites = get(target.tab$);
      set(prefetchTarget$, favorites);
      await set(favorites.prefetch$, set(resetPrefetch$, page));
    },
  );
  return {
    selectedTab$,
    deactivateTab$: command(({ get, set }) => {
      set(get(selectedTab$).deactivate$);
    }),
    cancelPrefetch$,
    activateTab$: command(({ get, set }, signal: AbortSignal) => {
      const tab = get(selectedTab$);
      const target = get(prefetchTarget$);
      if (target && target !== tab) {
        set(cancelPrefetch$);
      }
      set(tab.activate$, signal);
      const active = get(tab.activation$);
      if (tab.filter.collection === "all" && active) {
        detach(
          active.run((owned) => {
            return set(prefetchFavorites$, tab, owned, signal);
          }, signal),
          Reason.Deferred,
          "prefetch favorites for the current artifact category",
        );
      }
    }),
  };
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.queryIdentity$.result.query<Promise>.library.activation$
function createActiveCatalogView(
  selectedTab$: Computed<ReturnType<typeof createCatalogTab>>,
) {
  return {
    catalog$: computed((get) => {
      return get(get(selectedTab$).view.catalog$);
    }),
    content$: computed((get) => {
      return get(get(selectedTab$).view.content$);
    }),
    contentCollection$: computed((get) => {
      return get(get(selectedTab$).view.contentCollection$);
    }),
    // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return<Promise>.query<Promise>.library.activation$
    contentIdentity$: computed((get) => {
      return get(get(selectedTab$).view.contentIdentity$);
    }),
    // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.query<Promise>.library.activation$
    queryIdentity$: computed((get) => {
      return get(get(selectedTab$).view.queryIdentity$);
    }),
    artifacts$: computed((get) => {
      return get(get(selectedTab$).view.artifacts$);
    }),
    libraryResults$: computed(async (get) => {
      const tab = get(selectedTab$);
      return {
        artifacts: await get(tab.view.artifacts$),
        contentRef$: tab.contentRef$,
        contentCommitted$: tab.contentCommitted$,
      };
    }),
    pagingState$: computed((get) => {
      return get(get(selectedTab$).view.pagingState$);
    }),
    loadMore$: command(({ get, set }, signal: AbortSignal) => {
      const tab = get(selectedTab$);
      const active = get(tab.activation$);
      return active
        ? active.run((owned) => {
            return set(tab.view.loadMore$, owned);
          }, signal)
        : Promise.resolve();
    }),
    loadThroughArtifact$: command(
      ({ get, set }, artifactId: string, signal: AbortSignal) => {
        const tab = get(selectedTab$);
        const active = get(tab.activation$);
        return active
          ? active.run((owned) => {
              return set(tab.view.loadThroughArtifact$, artifactId, owned);
            }, signal)
          : Promise.resolve();
      },
    ),
  };
}

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.queryIdentity$.result.query<Promise>.library.activation$
export function createArtifactCatalogSignals(): ArtifactCatalogSignals {
  const library = createArtifactLibraryQuerySignals();
  const source = {
    library,
    kind$: state<ArtifactCatalogKind | null>(null),
    category$: state<ArtifactCatalogCategory | null>(null),
    reloadVersion$: state(0),
  };
  const selection = createCatalogSelectionSignals(libraryArtifactId$, source);
  const { selectedTab$, activateTab$, deactivateTab$, cancelPrefetch$ } =
    createCatalogTabs(source, library);
  const view = createActiveCatalogView(selectedTab$);
  const searchQueryIdentity$ = state<CatalogIdentity | null>(null);
  const reloadCatalog$ = createCatalogReload$(
    source,
    selection.refreshArtifactPreviews$,
  );
  const setCategory$ = command(
    ({ get, set }, category: ArtifactCatalogCategory | null) => {
      if (get(source.category$) === category && get(source.kind$) === null) {
        return;
      }
      set(deactivateTab$);
      set(source.category$, category);
      set(source.kind$, null);
      set(activateTab$, get(pageSignal$));
    },
  );
  const setSearch$ = command(
    async (
      { get, set },
      search: string,
      signal: AbortSignal,
    ): Promise<void> => {
      signal.throwIfAborted();
      if (get(library.search$) === search) {
        return;
      }
      set(deactivateTab$);
      const update = set(library.setSearch$, search, signal);
      set(activateTab$, signal);
      set(
        searchQueryIdentity$,
        search.trim() ? get(view.queryIdentity$) : null,
      );
      await update;
    },
  );
  const setDirection$ = command(
    ({ get, set }, direction: ArtifactCatalogDirection) => {
      if (get(library.direction$) === direction) {
        return;
      }
      set(deactivateTab$);
      set(library.setDirection$, direction);
      set(library.restartRequests$, get(pageSignal$));
      set(activateTab$, get(pageSignal$));
    },
  );
  return {
    ...selection,
    ...view,
    collection$: library.collection$,
    setCollection$: command(
      ({ get, set }, collection: ArtifactLibraryCollection) => {
        if (get(library.collection$) === collection) {
          return;
        }
        set(deactivateTab$);
        set(library.setCollection$, collection);
        set(source.kind$, null);
        set(activateTab$, get(pageSignal$));
      },
    ),
    selectedCategory$: computed((get) => {
      return get(source.category$);
    }),
    setCategory$,
    selectedKind$: computed((get) => {
      return get(source.kind$);
    }),
    search$: library.search$,
    // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return<Promise>.identity.query<Promise>.library.activation$
    firstPage$: computed((get) => {
      return get(get(selectedTab$).firstPage$);
    }),
    isSearchQuery$: computed((get) => {
      // Sorts and filters can retain the keyword while replacing the request.
      const searchQuery = get(searchQueryIdentity$);
      return searchQuery !== null && searchQuery === get(view.queryIdentity$);
    }),
    setSearch$,
    direction$: library.direction$,
    setDirection$,
    initializeQuery$: command(
      ({ get, set }, query: ArtifactCatalogQuery, signal: AbortSignal) => {
        set(deactivateTab$);
        set(source.kind$, query.kind);
        set(source.category$, query.category);
        set(library.initialize$, query, signal);
        set(reloadCatalog$);
        set(activateTab$, signal);
        set(
          searchQueryIdentity$,
          query.search.trim() ? get(view.queryIdentity$) : null,
        );
      },
    ),
    cancelQuery$: command(({ set }) => {
      set(deactivateTab$);
      set(cancelPrefetch$);
      set(library.cancel$);
      set(searchQueryIdentity$, null);
    }),
    reload$: command(({ get, set }) => {
      set(deactivateTab$);
      set(library.restartRequests$, get(pageSignal$));
      set(reloadCatalog$);
      set(activateTab$, get(pageSignal$));
    }),
  };
}

/** Each consumer owns its request cache, cursor and selection. */
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.queryIdentity$.result.query<Promise>.library.activation$
function threadCatalog(
  chatThreadId: string,
  selectedId$: Computed<string | null> | State<string | null>,
) {
  const source = {
    ...createCatalogSource(
      // ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return<Promise>.library.activation$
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
  const reload$ = createCatalogReload$(
    source,
    resetPages$,
    view.refreshArtifactPreviews$,
  );
  return { ...view, reload$ };
}
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.queryIdentity$.result.query<Promise>.library.activation$
export function createThreadGallery(chatThreadId: string) {
  return threadCatalog(chatThreadId, threadArtifactId(chatThreadId));
}
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.copyId$
export function createThreadResourceCatalog(chatThreadId: string) {
  const copyId$ = state<string | null>(null);
  return { ...threadCatalog(chatThreadId, copyId$), copyId$ };
}
