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
import { monotonicNow, now } from "../../lib/time.ts";
import { publicAttachmentUrl } from "../../views/okou-page/attachment-url.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import {
  createImageLoadSignals,
  type ImageLoadSignals,
} from "../image-load.ts";
import { artifactDetailPreview } from "./artifact-catalog-preview.ts";
import { createArtifactLibraryViewport } from "./artifact-library-viewport.ts";
import { artifactCatalogRevision$ } from "../artifact-deletion.ts";
import { canonicalProjectChatThreads$ } from "../chat-page/chat-thread-event-sourcing.ts";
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

// Every page uses the same query and page size for its cursor session.
const ARTIFACT_CATALOG_PAGE_SIZE = 60;
const ARTIFACT_CATALOG_SEARCH_DEBOUNCE_MS = 300;
const MAX_CACHED_ARTIFACT_PROJECTS = 4;
const ARTIFACT_CARD_THUMBNAIL_WIDTH_PX = 640;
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
  readonly projectId?: string | null;
}

type FavoriteDetailRequest = (
  createClient: ApiClientFactory,
  artifactId: string,
) => Promise<CatalogArtifactDetail | null>;

type CatalogPageRequest = (
  createClient: ApiClientFactory,
  query: ArtifactCatalogListClientQuery,
  options: {
    readonly favoritesEnabled: boolean;
    readonly collection: ArtifactLibraryCollection;
    readonly activation$?: Computed<CatalogTabActivation | null>;
    readonly prefetch?: boolean;
  },
  signal?: AbortSignal,
) => Promise<CatalogPageResponse>;

interface CatalogTabFilter {
  readonly projectId: string | null;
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
  readonly request: CatalogPageRequest | null;
  readonly favoritesEnabled: boolean;
  readonly collection: ArtifactLibraryCollection;
  readonly activation$?: Computed<CatalogTabActivation | null>;
}

/** One catalog query; a new identity means the list is refetched. */
export interface CatalogIdentity {
  readonly projectId: string | null;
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
    ? createAttachmentPreviewSignals(artifact.thumbnail.url, {
        thumbnailSize: { width: ARTIFACT_CARD_THUMBNAIL_WIDTH_PX },
      })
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
              createAttachmentPreviewSignals(cover, {
                thumbnailSize: { width: ARTIFACT_CARD_THUMBNAIL_WIDTH_PX },
              }).thumbnailUrl$,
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
            thumbnailSize: { width: ARTIFACT_CARD_THUMBNAIL_WIDTH_PX },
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
  mountedDetails$?: Computed<ReadonlySet<string> | null>,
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
        return mountedDetails$ ? (get(mountedDetails$)?.has(id) ?? true) : true;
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

interface ArtifactCatalogSelection {
  readonly refreshArtifactPreviews$: Command<void, []>;
  readonly selectArtifact$: Command<void, [string | null]>;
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
  readonly projectId$: Computed<string | null>;
  readonly setProject$: Command<void, [string | null]>;
  readonly invalidateProject$: Command<void, [string?]>;
  readonly selectedCategory$: Computed<ArtifactCatalogCategory | null>;
  readonly setCategory$: Command<void, [ArtifactCatalogCategory | null]>;
  readonly selectedKind$: Computed<ArtifactCatalogKind | null>;
  readonly setKind$: Command<void, [ArtifactCatalogKind | null]>;
  readonly search$: Computed<string>;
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

function createCatalogPreviewRequest(
  createClient: ApiClientFactory,
  artifactIds: string[],
  cacheProjectPreviews: boolean,
) {
  let projectPreviews: readonly ArtifactLibraryPreview[] | undefined;
  return async (signal: AbortSignal) => {
    signal.throwIfAborted();
    if (
      projectPreviews?.every(({ expiresAt }) => {
        return Date.parse(expiresAt) > now();
      })
    ) {
      return projectPreviews;
    }
    const previews = await loadLibraryPreviews(
      createClient,
      artifactIds,
      signal,
    );
    signal.throwIfAborted();
    if (cacheProjectPreviews && previews.length === artifactIds.length) {
      projectPreviews = previews;
    }
    return previews;
  };
}

function createScopedFavoritesRead(
  createClient: ApiClientFactory,
  query: ArtifactCatalogListClientQuery,
) {
  return async (signal: AbortSignal, showErrorToast = true) => {
    const response = await accept(
      createClient(artifactFavoritesContract).list({
        query: {
          limit: 50,
          ...(query.cursor ? { cursor: query.cursor } : {}),
          ...(query.projectId ? { projectId: query.projectId } : {}),
          ...(query.category ? { category: query.category } : {}),
          ...(query.keyword ? { keyword: query.keyword } : {}),
        },
        fetchOptions: { signal },
      }),
      [200],
      signal,
      { showErrorToast },
    );
    if (query.projectId && response.body.projectId !== query.projectId) {
      throw new Error("The API did not apply the artifact project filter");
    }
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
      active: CatalogTabActivation | undefined,
      request: (signal: AbortSignal) => Promise<T>,
    ) => {
      return active ? active.run(request, ownerSignal) : request(requestSignal);
    };
    if (favoritesEnabled && collection === "favorites") {
      const readFavorites = createScopedFavoritesRead(createClient, query);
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
        favoriteCovers$: activation$
          ? computed(async (get) => {
              const active = get(activation$);
              if (!active) {
                return new Map();
              }
              // The initial response already contains viewer-authorized covers.
              const page =
                active.startedAt <= requestedAt
                  ? result
                  : await runForTab(active, readFavorites);
              return new Map(
                page.favorites.map((favorite) => {
                  return [
                    favorite.artifactId,
                    favorite.artifact?.thumbnail?.url ?? null,
                  ];
                }),
              );
            })
          : undefined,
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
    // Older API deployments may ignore the optional query parameter.
    if (query.projectId && result.body.projectId !== query.projectId) {
      throw new Error("The API did not apply the artifact project filter");
    }
    const requestFavoriteStatuses = (signal: AbortSignal) => {
      return loadFavoriteStatuses(createClient, result.body, signal);
    };
    const page: CatalogPageResponse = favoritesEnabled
      ? {
          ...result.body,
          requestFavoriteStatuses$: computed((get) => {
            get(artifactFavoritesRevision$);
            const active = activation$ ? get(activation$) : undefined;
            return active === null
              ? Promise.resolve({})
              : runForTab(active, requestFavoriteStatuses);
          }),
        }
      : result.body;
    if (query.direction === undefined) {
      return page;
    }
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
    const requestPreviews = createCatalogPreviewRequest(
      createClient,
      artifactIds,
      Boolean(query.projectId),
    );
    return {
      ...page,
      // A cached page keeps its metadata and resolves covers for the visible tab.
      thumbnailPreviews$: computed((get) => {
        const active = activation$ ? get(activation$) : undefined;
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

function createArtifactLibraryQuerySignals(
  enabled$: Computed<Promise<boolean>>,
) {
  const internalCollection$ = state<ArtifactLibraryCollection>("all");
  const internalProjectId$ = state<string | null>(null);
  const internalSearch$ = state("");
  const internalKeyword$ = state(Promise.resolve(""));
  const internalDirection$ = state<ArtifactCatalogDirection>("desc");
  const internalRequest$ = state<CatalogPageRequest | null>(null);
  const internalDetailRequest$ = state<FavoriteDetailRequest | null>(null);
  const resetRequests$ = resetSignal();
  const resetSearch$ = resetSignal();
  const restartRequests$ = command(({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const requestSignal = set(resetRequests$, signal);
    set(internalRequest$, () => {
      return artifactLibraryPageRequest(requestSignal);
    });
    set(internalDetailRequest$, () => {
      return async (createClient: ApiClientFactory, artifactId: string) => {
        const result = await accept(
          createClient(artifactFavoritesContract).get({
            params: { artifactId },
            fetchOptions: { signal: requestSignal },
          }),
          [200, 404],
          requestSignal,
        );
        return result.status === 404 ? null : result.body;
      };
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
      set(internalProjectId$, query.projectId ?? null);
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
    set(internalDetailRequest$, null);
    set(internalKeyword$, Promise.resolve(get(internalSearch$).trim()));
  });
  return {
    enabled$,
    collection$: computed((get) => {
      return get(internalCollection$);
    }),
    setCollection$: command(
      ({ set }, collection: ArtifactLibraryCollection) => {
        set(internalCollection$, collection);
      },
    ),
    projectId$: computed((get) => {
      return get(internalProjectId$);
    }),
    setProject$: command(({ set }, projectId: string | null) => {
      set(internalProjectId$, projectId);
    }),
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
    detailRequest$: computed((get) => {
      return get(internalDetailRequest$);
    }),
    setSearch$,
    setDirection$,
    initialize$,
    restartRequests$,
    cancel$,
  };
}

function catalogFirstPageReader(
  identity: CatalogIdentity,
  createClient: ApiClientFactory,
  inLibrary: boolean,
  mountedDetails$?: Computed<ReadonlySet<string> | null>,
) {
  return async (
    signal?: AbortSignal,
    prefetch = false,
  ): Promise<CatalogList> => {
    const { query, request, ...options } = await identity.query;
    signal?.throwIfAborted();
    // Route setup installs the request owner before mounting this catalog.
    const page = !inLibrary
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
      : request
        ? await request(createClient, query, { ...options, prefetch }, signal)
        : { artifacts: [], nextCursor: null };
    return {
      identity,
      artifacts: createCatalogArtifacts(page, mountedDetails$),
      nextCursor: page.nextCursor,
    };
  };
}

function createCatalogSource(
  chatThreadId?: string,
  driveAccountRevision$?: Computed<string>,
  library?: ReturnType<typeof createArtifactLibraryQuerySignals>,
  tab?: CatalogTabFilter & {
    readonly activation$: Computed<CatalogTabActivation | null>;
    readonly mountedDetails$: Computed<ReadonlySet<string> | null>;
    readonly readFirstPage: (
      read: ReturnType<typeof catalogFirstPageReader>,
    ) => Promise<CatalogList>;
  },
) {
  const {
    readFirstPage,
    activation$,
    mountedDetails$,
    ...filter
  }: Partial<NonNullable<typeof tab>> = tab ?? {};
  const kind$ = state<ArtifactCatalogKind | null>(null);
  const category$ = state<ArtifactCatalogCategory | null>(null);
  const reloadVersion$ = state(0);
  const query$ = computed(async (get): Promise<CatalogQuerySnapshot> => {
    const kind = filter.kind === undefined ? get(kind$) : filter.kind;
    const category =
      filter.category === undefined ? get(category$) : filter.category;
    const enabled = library ? get(library.enabled$) : false;
    const keyword = library ? get(library.keyword$) : "";
    const direction = library ? get(library.direction$) : null;
    const request = library ? get(library.request$) : null;
    const favoritesEnabled = library ? get(artifactFavoritesEnabled$) : false;
    const collection =
      filter.collection ?? (library ? get(library.collection$) : "all");
    const libraryEnabled = await enabled;
    const trimmedKeyword = libraryEnabled ? (await keyword).trim() : "";
    return {
      query: {
        limit: ARTIFACT_CATALOG_PAGE_SIZE,
        ...(kind ? { kind } : {}),
        ...(libraryEnabled && category ? { category } : {}),
        ...(libraryEnabled && filter.projectId
          ? { projectId: filter.projectId }
          : {}),
        ...(chatThreadId ? { chatThreadId } : {}),
        ...(libraryEnabled && direction ? { direction } : {}),
        ...(trimmedKeyword ? { keyword: trimmedKeyword } : {}),
      },
      request,
      favoritesEnabled: await favoritesEnabled,
      collection,
      activation$,
    };
  });
  const membership$ = filter.projectId
    ? computed((get) => {
        return get(canonicalProjectChatThreads$)
          .filter((thread) => {
            return thread.projectId === filter.projectId;
          })
          .map(({ id }) => {
            return id;
          })
          .sort()
          .join(",");
      })
    : undefined;
  const identity$ = computed((get): CatalogIdentity => {
    if (membership$) {
      get(membership$);
    }
    return {
      projectId: filter.projectId ?? null,
      revision: get(artifactCatalogRevision$),
      reloadVersion:
        get(reloadVersion$) +
        ((filter.collection ?? (library && get(library.collection$))) ===
        "favorites"
          ? get(artifactFavoritesRevision$)
          : 0),
      query: get(query$),
    };
  });
  const firstPage$ = computed((get): Promise<CatalogList> => {
    const read = catalogFirstPageReader(
      get(identity$),
      get(apiClient$),
      Boolean(library),
      mountedDetails$,
    );
    return readFirstPage ? readFirstPage(read) : read();
  });
  return {
    chatThreadId,
    driveAccountRevision$,
    library,
    kind$,
    category$,
    reloadVersion$,
    identity$,
    firstPage$,
    mountedDetails$,
  };
}

type CatalogSource = ReturnType<typeof createCatalogSource>;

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
    contentCollection$: computed(
      async (get): Promise<ArtifactLibraryCollection> => {
        const list = await get(list$);
        return (await list.identity.query).collection;
      },
    ),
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
      const page = snapshot.request
        ? await snapshot.request(createClient, query, snapshot, signal)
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

function createCatalogSelectionSignals({
  reloadVersion$,
  chatThreadId,
  driveAccountRevision$,
  library,
}: CatalogSource): ArtifactCatalogSelection {
  const previews = createAttachmentPreviewRegistry();
  const internalDetailVersion$ = state(0);
  const reloadSelectedArtifactDetail$ = command(({ set }) => {
    set(previews.refresh$);
    set(internalDetailVersion$, (version) => {
      return version + 1;
    });
  });
  const internalSelectedArtifactId$ = state<string | null>(null);
  const internalSelectedArtifactPreview$ =
    state<AttachmentPreviewSignals | null>(null);

  const selectArtifact$ = command(({ get, set }, artifactId: string | null) => {
    if (get(internalSelectedArtifactId$) === artifactId) {
      return;
    }
    set(internalSelectedArtifactId$, artifactId);
    set(internalSelectedArtifactPreview$, null);
  });

  const selectedArtifactDetail$ = computed(
    async (get): Promise<CatalogArtifactDetail | null> => {
      get(reloadVersion$);
      get(artifactCatalogRevision$);
      get(internalDetailVersion$);
      if (driveAccountRevision$) {
        get(driveAccountRevision$);
      }
      const artifactId = get(internalSelectedArtifactId$);
      if (!artifactId) {
        return null;
      }
      const favoritesEnabled = library
        ? await get(artifactFavoritesEnabled$)
        : false;
      if (
        favoritesEnabled &&
        library &&
        get(library.collection$) === "favorites"
      ) {
        const request = get(library.detailRequest$);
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
      if (get(internalSelectedArtifactId$) !== artifactId) {
        return null;
      }
      const detail = await get(selectedArtifactDetail$);
      signal.throwIfAborted();
      if (get(internalSelectedArtifactId$) !== artifactId) {
        return null;
      }
      if (!detail) {
        set(internalSelectedArtifactPreview$, null);
        return null;
      }
      const source = artifactDetailPreview(detail);
      const registered = set(previews.register$, {
        url: source.url,
        contentType: source.contentType,
        refreshOnArtifactChange: shouldRefreshArtifactPreview(source.kind),
      });
      if (get(internalSelectedArtifactId$) === artifactId) {
        set(internalSelectedArtifactPreview$, registered);
      }
      return registered;
    },
  );

  return {
    refreshArtifactPreviews$: previews.refresh$,
    selectArtifact$,
    ensureSelectedArtifactPreview$,
    selectedArtifactDetail$,
    reloadSelectedArtifactDetail$,
    selectedArtifactPreview$: computed((get) => {
      return get(internalSelectedArtifactPreview$);
    }),
  };
}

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

function createCatalogView(source: CatalogSource) {
  return {
    ...createCatalogPagingView(source),
    ...createCatalogSelectionSignals(source),
  };
}

/** Re-read the first page, discard old cursors, and refresh mutable previews. */
function createCatalogReload$(
  { reloadVersion$ }: CatalogSource,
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

function createCatalogTab(
  library: ReturnType<typeof createArtifactLibraryQuerySignals>,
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
  const source = createCatalogSource(undefined, undefined, library, {
    ...filter,
    mountedDetails$: layout.mountedDetails$,
    activation$: computed((get) => {
      return get(activation$);
    }),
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
    contentRef$: createCatalogContentRef(layout),
    contentCommitted$: layout.contentCommitted$,
    invalidate$: command(({ set }) => {
      set(source.reloadVersion$, (version) => {
        return version + 1;
      });
    }),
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

function createCatalogTabCache(
  library: ReturnType<typeof createArtifactLibraryQuerySignals>,
) {
  // The finite set of tabs belongs to one page, search, sort, and account.
  return computed((get) => {
    get(authenticatedSessionKey$);
    const request = get(library.request$);
    const keyword = get(library.keyword$);
    const direction = get(library.direction$);
    const tabLibrary = {
      ...library,
      request$: computed(() => {
        return request;
      }),
      keyword$: computed(() => {
        return keyword;
      }),
      direction$: computed(() => {
        return direction;
      }),
    };
    const categories: readonly ArtifactCatalogCategory[] = [
      "document",
      "presentation",
      "website",
      "spreadsheet",
      "image",
      "video",
      "audio",
      "other",
    ];
    const kinds: readonly ArtifactCatalogKind[] = [
      "file",
      "hosted-site",
      "image",
      "avatar",
      "presentation",
      "shared-thread",
    ];
    const filters = [
      { kind: null, category: null },
      ...categories.map((category) => {
        return { kind: null, category };
      }),
      ...kinds.map((kind) => {
        return { kind, category: null };
      }),
    ];
    const collections: readonly ArtifactLibraryCollection[] = [
      "all",
      "favorites",
    ];
    const createTabs = (projectId: string | null) => {
      return collections.flatMap((collection) => {
        return filters.map((filter) => {
          return createCatalogTab(tabLibrary, {
            ...filter,
            collection,
            projectId,
          });
        });
      });
    };
    const all = createTabs(null);
    const projects = new Map<string, typeof all>();
    const tabSet = (projectId: string | null) => {
      if (!projectId) {
        return all;
      }
      // A separate paging view is retained per visited scope. Opening the
      // project menu does not create a view or request data for every project.
      const retained = projects.get(projectId) ?? createTabs(projectId);
      projects.delete(projectId);
      projects.set(projectId, retained);
      if (projects.size > MAX_CACHED_ARTIFACT_PROJECTS) {
        const oldest = projects.keys().next().value;
        if (oldest !== undefined) {
          projects.delete(oldest);
        }
      }
      return retained;
    };
    return { tabSet, projects };
  });
}

function createCatalogTabs(
  source: CatalogSource,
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
  const selectedTab$ = computed((get) => {
    const kind = get(source.kind$);
    const category = get(source.category$);
    const collection = get(library.collection$);
    const tabs = get(tabs$).tabSet(get(library.projectId$));
    const tab = tabs.find(({ filter }) => {
      return (
        filter.kind === kind &&
        filter.category === category &&
        filter.collection === collection
      );
    });
    if (!tab) {
      throw new Error("Unsupported artifact catalog tab");
    }
    return tab;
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
      const favorites = get(tabs$)
        .tabSet(tab.filter.projectId)
        .find(({ filter }) => {
          return (
            filter.collection === "favorites" &&
            filter.kind === null &&
            filter.category === tab.filter.category
          );
        });
      if (!favorites) {
        return;
      }
      set(prefetchTarget$, favorites);
      await set(favorites.prefetch$, set(resetPrefetch$, page));
    },
  );
  return {
    selectedTab$,
    invalidateProject$: command(({ get, set }, projectId?: string) => {
      if (!get(library.request$)) {
        return;
      }
      const { projects } = get(tabs$);
      for (const [id, tabs] of projects) {
        if (projectId === undefined || id === projectId) {
          for (const tab of tabs) {
            set(tab.invalidate$);
          }
        }
      }
    }),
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
          "prefetch the current artifact scope's favorites",
        );
      }
    }),
  };
}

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
    contentIdentity$: computed((get) => {
      return get(get(selectedTab$).view.contentIdentity$);
    }),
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

export function createArtifactCatalogSignals(
  libraryEnabled$: Computed<Promise<boolean>>,
): ArtifactCatalogSignals {
  const library = createArtifactLibraryQuerySignals(libraryEnabled$);
  const source = createCatalogSource(undefined, undefined, library);
  const selection = createCatalogSelectionSignals(source);
  const {
    selectedTab$,
    activateTab$,
    deactivateTab$,
    cancelPrefetch$,
    invalidateProject$,
  } = createCatalogTabs(source, library);
  const reloadCatalog$ = createCatalogReload$(
    source,
    selection.refreshArtifactPreviews$,
  );
  const setKind$ = command(({ get, set }, kind: ArtifactCatalogKind | null) => {
    if (get(source.kind$) === kind && get(source.category$) === null) {
      return;
    }
    set(deactivateTab$);
    set(source.kind$, kind);
    set(source.category$, null);
    set(activateTab$, get(pageSignal$));
  });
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
    ...createActiveCatalogView(selectedTab$),
    collection$: library.collection$,
    projectId$: library.projectId$,
    invalidateProject$,
    setProject$: command(({ get, set }, projectId: string | null) => {
      if (get(library.projectId$) === projectId) {
        return;
      }
      set(deactivateTab$);
      set(library.setProject$, projectId);
      set(activateTab$, get(pageSignal$));
    }),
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
    setKind$,
    search$: library.search$,
    setSearch$,
    direction$: library.direction$,
    setDirection$,
    initializeQuery$: command(
      ({ set }, query: ArtifactCatalogQuery, signal: AbortSignal) => {
        set(deactivateTab$);
        set(source.kind$, query.kind);
        set(source.category$, query.category);
        set(library.initialize$, query, signal);
        set(reloadCatalog$);
        set(activateTab$, signal);
      },
    ),
    cancelQuery$: command(({ set }) => {
      set(deactivateTab$);
      set(cancelPrefetch$);
      set(library.cancel$);
    }),
    reload$: command(({ get, set }) => {
      set(deactivateTab$);
      set(library.restartRequests$, get(pageSignal$));
      set(reloadCatalog$);
      set(activateTab$, get(pageSignal$));
    }),
  };
}

/** Each chat shares one unfiltered first page. Each view owns its cursor and selection. */
export function createThreadArtifactCatalogs(
  chatThreadId: string,
  driveAccountRevision$: Computed<string>,
): {
  readonly gallery: ArtifactCatalogViewSignals;
  readonly resources: ArtifactCatalogViewSignals;
} {
  const source = createCatalogSource(chatThreadId, driveAccountRevision$);
  const { resetPages$: resetGallery$, ...gallery } = createCatalogView(source);
  const { resetPages$: resetResources$, ...resources } =
    createCatalogView(source);
  const reload$ = createCatalogReload$(
    source,
    resetGallery$,
    resetResources$,
    gallery.refreshArtifactPreviews$,
    resources.refreshArtifactPreviews$,
  );
  return {
    gallery: { ...gallery, reload$ },
    resources: { ...resources, reload$ },
  };
}
