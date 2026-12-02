import { artifactLibraryPreviewsContract } from "@okouai/api-contracts/client/artifact-library-previews";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import {
  createAttachmentPreviewRegistry,
  createAttachmentPreviewSignals,
  shouldRefreshArtifactPreview,
  type AttachmentPreviewSignals,
} from "../attachment-resource-url.ts";
import { command, computed, state, type Command, type Computed } from "ccstate";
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
import { publicAttachmentUrl } from "../../views/okou-page/attachment-url.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import {
  createImageLoadSignals,
  type ImageLoadSignals,
} from "../image-load.ts";
import { artifactDetailPreview } from "./artifact-catalog-preview.ts";
import { artifactCatalogRevision$ } from "../artifact-deletion.ts";
import { pageSignal$ } from "../page-signal.ts";
import {
  artifactFavoritesEnabled$,
  artifactFavoritesRevision$,
} from "../artifact-favorites.ts";
import { debounceCommand, onRef, resetSignal } from "../utils.ts";

// Every page uses the same query and page size for its cursor session.
const ARTIFACT_CATALOG_PAGE_SIZE = 60;
const ARTIFACT_CATALOG_SEARCH_DEBOUNCE_MS = 300;
const ARTIFACT_CARD_THUMBNAIL_WIDTH_PX = 640;

export type ArtifactLibraryCollection = "all" | "favorites";
export type CatalogArtifactDetail = ArtifactDetail & {
  readonly isOwner?: boolean;
};

export type CatalogArtifact = ArtifactSummary & {
  readonly favorited?: boolean;
  readonly favoritedAt?: string;
  readonly favoriteStatus$?: Computed<Promise<boolean | undefined>>;
  readonly retryFavoriteStatus$?: Command<void, []>;
  /**
   * Load state of the thumbnail, created when the page's data arrives. A
   * reload replaces the page and its signals; an already-broken thumbnail
   * then reports its state again on the image's next load cycle.
   */
  readonly thumbnailLoad: ImageLoadSignals;
  readonly thumbnailUrl$: Computed<Promise<string | null>>;
};

export interface CatalogFavorite {
  readonly artifactId: string;
  readonly createdAt: string;
  readonly artifact: CatalogArtifact | null;
}

export interface ArtifactCatalogPage {
  readonly artifacts: readonly CatalogArtifact[];
  readonly nextCursor: string | null;
  readonly favorites?: readonly CatalogFavorite[];
}

interface CatalogThumbnailPreview {
  readonly artifactId: string;
  readonly url: string | null;
  readonly expiresAt?: string;
  readonly contentType?: string;
}

interface CatalogPageResponse extends ArtifactCatalogListResponse {
  readonly favorites?: readonly ArtifactFavorite[];
  readonly favoriteStatuses?: Readonly<Record<string, boolean>>;
  readonly requestFavoriteStatuses?: () => Promise<
    Readonly<Record<string, boolean>>
  >;
  readonly thumbnailPreviews$?: Computed<
    Promise<readonly CatalogThumbnailPreview[]>
  >;
}

export interface ArtifactCatalogQuery {
  readonly category: ArtifactCatalogCategory | null;
  readonly kind: ArtifactCatalogKind | null;
  readonly search: string;
  readonly direction: ArtifactCatalogDirection;
  readonly collection?: ArtifactLibraryCollection;
}

type FavoriteDetailRequest = (
  createClient: ApiClientFactory,
  artifactId: string,
) => Promise<CatalogArtifactDetail | null>;

type CatalogPreviewRequest = (
  createClient: ApiClientFactory,
  query: ArtifactCatalogListClientQuery,
  artifactIds: string[],
) => Promise<readonly CatalogThumbnailPreview[]>;

interface CatalogPreviewRequests {
  readonly initial$: Computed<CatalogPreviewRequest | null>;
  readonly current$: Computed<CatalogPreviewRequest | null>;
}

interface CatalogPageRequestOptions {
  readonly favoritesEnabled: boolean;
  readonly collection: ArtifactLibraryCollection;
  readonly initialPreviewRequest?: CatalogPreviewRequest | null;
  readonly previewRequest$?: Computed<CatalogPreviewRequest | null>;
}

type CatalogPageRequest = (
  createClient: ApiClientFactory,
  query: ArtifactCatalogListClientQuery,
  options: CatalogPageRequestOptions,
  signal?: AbortSignal,
) => Promise<CatalogPageResponse>;

interface CatalogQuerySnapshot {
  readonly query: ArtifactCatalogListClientQuery;
  readonly request: CatalogPageRequest | null;
  readonly favoritesEnabled: boolean;
  readonly collection: ArtifactLibraryCollection;
  readonly initialPreviewRequest?: CatalogPreviewRequest | null;
  readonly previewRequest$?: Computed<CatalogPreviewRequest | null>;
}

interface CatalogIdentity {
  readonly owner: string | null;
  readonly revision: number;
  readonly reloadVersion: number;
  readonly query: Promise<CatalogQuerySnapshot>;
}

interface LoadedArtifactCatalogPage extends ArtifactCatalogPage {
  readonly identity: CatalogIdentity;
}

interface CatalogPagingOperation {
  readonly identity: CatalogIdentity;
  readonly request: Promise<void>;
  readonly result: PromiseSettledResult<void> | null;
}

function withThumbnailLoad(
  page: CatalogPageResponse,
  identity: CatalogIdentity,
): LoadedArtifactCatalogPage {
  const requestFavoriteStatuses = page.requestFavoriteStatuses;
  const favoriteStatusVersion$ = state(0);
  const favoriteStatuses$ = requestFavoriteStatuses
    ? computed((get) => {
        get(artifactFavoritesRevision$);
        get(favoriteStatusVersion$);
        return requestFavoriteStatuses();
      })
    : undefined;
  const retryFavoriteStatus$ = command(({ set }) => {
    set(favoriteStatusVersion$, (version) => {
      return version + 1;
    });
  });
  const artifacts = page.artifacts.map((artifact): CatalogArtifact => {
    const thumbnailPreview = artifact.thumbnail
      ? createAttachmentPreviewSignals(artifact.thumbnail.url, {
          thumbnailSize: { width: ARTIFACT_CARD_THUMBNAIL_WIDTH_PX },
        })
      : null;
    return {
      ...artifact,
      favorited: page.favoriteStatuses?.[artifact.id],
      ...(favoriteStatuses$
        ? {
            favoriteStatus$: computed(async (get) => {
              return (await get(favoriteStatuses$))[artifact.id];
            }),
            retryFavoriteStatus$,
          }
        : {}),
      favoritedAt: page.favorites?.find((favorite) => {
        return favorite.artifactId === artifact.id;
      })?.createdAt,
      thumbnailLoad: createImageLoadSignals(),
      thumbnailUrl$: computed(async (get) => {
        if (!thumbnailPreview || !artifact.thumbnail) {
          return null;
        }
        const previews =
          page.thumbnailPreviews$ &&
          (page.favorites ||
            parseArtifactReference(
              publicAttachmentUrl(artifact.thumbnail.url),
              location.origin,
            ))
            ? await get(page.thumbnailPreviews$)
            : [];
        const preview = previews.find(({ artifactId }) => {
          return artifactId === artifact.id;
        });
        if (preview) {
          if (preview.url === null) {
            return null;
          }
          const resolved = createAttachmentPreviewSignals(preview.url, {
            thumbnailSize: { width: ARTIFACT_CARD_THUMBNAIL_WIDTH_PX },
            ...(preview.expiresAt
              ? {
                  resolvedToken: {
                    token: preview.url,
                    expiresAt: preview.expiresAt,
                    contentType: preview.contentType,
                    publicUrl: null,
                  },
                }
              : {}),
          });
          return await get(resolved.thumbnailUrl$);
        }
        // Public covers and share aliases keep their existing resolver.
        return await get(thumbnailPreview.thumbnailUrl$);
      }),
    };
  });
  return {
    identity,
    artifacts,
    nextCursor: page.nextCursor,
    ...(page.favorites
      ? {
          favorites: page.favorites.map((favorite) => {
            return {
              artifactId: favorite.artifactId,
              createdAt: favorite.createdAt,
              artifact:
                artifacts.find((artifact) => {
                  return artifact.id === favorite.artifactId;
                }) ?? null,
            };
          }),
        }
      : {}),
  };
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
  readonly pagingState$: Computed<"idle" | "loading" | "error">;
  readonly loadMore$: Command<Promise<void>, [AbortSignal]>;
  readonly loadThroughArtifact$: Command<Promise<void>, [string, AbortSignal]>;
}

export interface ArtifactCatalogSignals extends ArtifactCatalogViewSignals {
  readonly contentRef$: Computed<
    Command<(() => void) | undefined, [HTMLDivElement | null]>
  >;
  readonly collection$: Computed<ArtifactLibraryCollection>;
  readonly setCollection$: Command<void, [ArtifactLibraryCollection]>;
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

async function loadFavoritesPage(
  createClient: ApiClientFactory,
  query: ArtifactCatalogListClientQuery,
  signal: AbortSignal,
) {
  const result = await accept(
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
  );
  return result.body;
}

function favoriteThumbnailPreviews(
  favorites: readonly ArtifactFavorite[],
): readonly CatalogThumbnailPreview[] {
  return favorites.map((favorite) => {
    return {
      artifactId: favorite.artifactId,
      url: favorite.artifact?.thumbnail?.url ?? null,
    };
  });
}

function artifactLibraryPageRequest(
  ownerSignal: AbortSignal,
): CatalogPageRequest {
  return async (createClient, query, options, signal) => {
    const { favoritesEnabled, collection, previewRequest$ } = options;
    const requestSignal = signal
      ? AbortSignal.any([ownerSignal, signal])
      : ownerSignal;
    requestSignal.throwIfAborted();
    if (favoritesEnabled && collection === "favorites") {
      const result = await loadFavoritesPage(
        createClient,
        query,
        requestSignal,
      );
      const initialPreviews = favoriteThumbnailPreviews(result.favorites);
      return {
        artifacts: result.favorites.flatMap((favorite) => {
          return favorite.artifact ? [favorite.artifact] : [];
        }),
        nextCursor: result.nextCursor,
        favorites: result.favorites,
        thumbnailPreviews$: previewRequest$
          ? computed((get) => {
              const request = get(previewRequest$);
              if (!request) {
                throw new DOMException(
                  "The artifact tab is inactive",
                  "AbortError",
                );
              }
              return request === options.initialPreviewRequest
                ? Promise.resolve(initialPreviews)
                : request(
                    createClient,
                    query,
                    result.favorites.map((favorite) => {
                      return favorite.artifactId;
                    }),
                  );
            })
          : undefined,
        favoriteStatuses: Object.fromEntries(
          result.favorites.map((favorite) => {
            return [favorite.artifactId, true];
          }),
        ),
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
    const page: CatalogPageResponse = favoritesEnabled
      ? {
          ...result.body,
          requestFavoriteStatuses: () => {
            return loadFavoriteStatuses(createClient, result.body, ownerSignal);
          },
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
    const requestPreviews: CatalogPreviewRequest = (
      createClient,
      _query,
      ids,
    ) => {
      return loadLibraryPreviews(createClient, ids, ownerSignal);
    };
    return {
      ...page,
      // Covers belong to the visible tab, independently of its cached list.
      thumbnailPreviews$: computed((get) => {
        const request = previewRequest$
          ? get(previewRequest$)
          : requestPreviews;
        if (!request) {
          throw new DOMException("The artifact tab is inactive", "AbortError");
        }
        return artifactIds.length === 0
          ? Promise.resolve([])
          : request(createClient, query, artifactIds);
      }),
    };
  };
}

function createArtifactLibraryQuerySignals(
  enabled$: Computed<Promise<boolean>>,
) {
  const internalCollection$ = state<ArtifactLibraryCollection>("all");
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

interface ArtifactCatalogTab {
  readonly kind: ArtifactCatalogKind | null;
  readonly category: ArtifactCatalogCategory | null;
  readonly collection: ArtifactLibraryCollection;
}

function createCatalogSource(
  chatThreadId?: string,
  driveAccountRevision$?: Computed<string>,
  library?: ReturnType<typeof createArtifactLibraryQuerySignals>,
  tab?: ArtifactCatalogTab,
  previews?: CatalogPreviewRequests,
) {
  const kind$ = state<ArtifactCatalogKind | null>(tab?.kind ?? null);
  const category$ = state<ArtifactCatalogCategory | null>(
    tab?.category ?? null,
  );
  const collection$ = tab
    ? computed(() => {
        return tab.collection;
      })
    : library?.collection$;
  const reloadVersion$ = state(0);
  const query$ = computed(async (get): Promise<CatalogQuerySnapshot> => {
    const kind = get(kind$);
    const category = get(category$);
    const enabled = library ? get(library.enabled$) : false;
    const keyword = library ? get(library.keyword$) : "";
    const direction = library ? get(library.direction$) : null;
    const request = library ? get(library.request$) : null;
    const favoritesEnabled = library ? get(artifactFavoritesEnabled$) : false;
    const collection = collection$ ? get(collection$) : "all";
    const libraryEnabled = await enabled;
    const trimmedKeyword = libraryEnabled ? (await keyword).trim() : "";
    return {
      query: {
        limit: ARTIFACT_CATALOG_PAGE_SIZE,
        ...(kind ? { kind } : {}),
        ...(libraryEnabled && category ? { category } : {}),
        ...(chatThreadId ? { chatThreadId } : {}),
        ...(libraryEnabled && direction ? { direction } : {}),
        ...(trimmedKeyword ? { keyword: trimmedKeyword } : {}),
      },
      request,
      favoritesEnabled: await favoritesEnabled,
      collection,
      initialPreviewRequest: previews ? get(previews.initial$) : undefined,
      previewRequest$: previews?.current$,
    };
  });
  const identity$ = computed((get): CatalogIdentity => {
    return {
      owner: get(authenticatedSessionKey$),
      revision: get(artifactCatalogRevision$),
      reloadVersion:
        get(reloadVersion$) +
        (collection$ && get(collection$) === "favorites"
          ? get(artifactFavoritesRevision$)
          : 0),
      query: get(query$),
    };
  });
  const firstPage$ = computed(
    async (get): Promise<LoadedArtifactCatalogPage> => {
      const identity = get(identity$);
      const {
        query,
        request,
        favoritesEnabled,
        collection,
        initialPreviewRequest,
        previewRequest$,
      } = await identity.query;
      const createClient = get(apiClient$);
      if (library) {
        // Route setup installs the request owner before mounting this catalog.
        const page = request
          ? await request(createClient, query, {
              favoritesEnabled,
              collection,
              initialPreviewRequest,
              previewRequest$,
            })
          : { artifacts: [], nextCursor: null };
        return withThumbnailLoad(page, identity);
      }
      const result = await accept(
        createClient(artifactCatalogContract).list({ query }),
        [200],
      );
      return withThumbnailLoad(result.body, identity);
    },
  );
  return {
    chatThreadId,
    driveAccountRevision$,
    library,
    kind$,
    category$,
    reloadVersion$,
    identity$,
    firstPage$,
  };
}

type CatalogSource = ReturnType<typeof createCatalogSource>;

function mergeCatalogPages(
  firstPage: ArtifactCatalogPage,
  appendedPages: readonly ArtifactCatalogPage[],
): ArtifactCatalogPage {
  const pages = [firstPage, ...appendedPages];
  return {
    artifacts: pages.flatMap((page) => {
      return page.artifacts;
    }),
    nextCursor: (appendedPages.at(-1) ?? firstPage).nextCursor,
    ...(firstPage.favorites
      ? {
          favorites: pages.flatMap((page) => {
            return page.favorites ?? [];
          }),
        }
      : {}),
  };
}

function createCatalogPagingSignals({ identity$, firstPage$ }: CatalogSource) {
  const pages$ = state<readonly LoadedArtifactCatalogPage[]>([]);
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
    set(pages$, []);
  });

  /**
   * Everything loaded so far, in server order. Reading this triggers the first
   * page fetch; `loadMore$` appends the rest.
   */
  const catalog$ = computed(async (get): Promise<ArtifactCatalogPage> => {
    const firstPage = await get(firstPage$);
    const appendedPages = get(pages$).filter((page) => {
      return page.identity === firstPage.identity;
    });
    return mergeCatalogPages(firstPage, appendedPages);
  });

  const loadPage$ = command(
    async (
      { get, set },
      identity: CatalogIdentity,
      signal: AbortSignal,
    ): Promise<void> => {
      const pages = get(pages$);
      const loaded = await get(catalog$);
      signal.throwIfAborted();
      if (get(identity$) !== identity || get(pages$) !== pages) {
        return;
      }
      const cursor = loaded.nextCursor;
      if (!cursor) {
        return;
      }
      const snapshot = await identity.query;
      signal.throwIfAborted();
      if (get(identity$) !== identity || get(pages$) !== pages) {
        return;
      }
      const query = { ...snapshot.query, cursor };
      const createClient = get(apiClient$);
      const page = snapshot.request
        ? await snapshot.request(
            createClient,
            query,
            {
              favoritesEnabled: snapshot.favoritesEnabled,
              collection: snapshot.collection,
              initialPreviewRequest: snapshot.previewRequest$
                ? get(snapshot.previewRequest$)
                : snapshot.initialPreviewRequest,
              previewRequest$: snapshot.previewRequest$,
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
      const loadedPage = withThumbnailLoad(page, identity);
      if (get(identity$) !== identity || get(pages$) !== pages) {
        return;
      }
      set(pages$, [
        ...pages.filter((page) => {
          return page.identity === identity;
        }),
        loadedPage,
      ]);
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

  return { catalog$, pagingState$, loadMore$, resetPages$ };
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
  const { catalog$, pagingState$, loadMore$, resetPages$ } =
    createCatalogPagingSignals(source);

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

function createCatalogContentRef() {
  const scrollTop$ = state(0);
  const positionedTarget$ = state<string | null>(null);
  return onRef(
    command(({ get, set }, content: HTMLDivElement, signal: AbortSignal) => {
      const viewport = content.closest<HTMLElement>(
        '[data-slot="scroll-area-viewport"]',
      );
      if (!viewport) {
        throw new Error("Artifact catalog content is missing its viewport");
      }
      const targetId = content.dataset.artifactScrollTarget;
      const target =
        targetId && targetId !== get(positionedTarget$)
          ? content.querySelector<HTMLElement>(
              `[data-artifact-id="${CSS.escape(targetId)}"]`,
            )
          : null;
      if (target && targetId) {
        target.scrollIntoView({ block: "center" });
        set(positionedTarget$, targetId);
      } else {
        viewport.scrollTop = get(scrollTop$);
      }
      const rememberScroll = () => {
        set(scrollTop$, viewport.scrollTop);
      };
      viewport.addEventListener("scroll", rememberScroll, { signal });
      signal.addEventListener("abort", rememberScroll, { once: true });
    }),
  );
}

interface CatalogTabRequests {
  readonly previews: CatalogPreviewRequest;
  readonly run: (
    operation: (signal: AbortSignal) => Promise<void>,
    signal: AbortSignal,
  ) => Promise<void>;
}

function createCatalogTabSignals(
  library: ReturnType<typeof createArtifactLibraryQuerySignals>,
  tab: ArtifactCatalogTab,
) {
  const requests$ = state<CatalogTabRequests | null>(null);
  const initialPreviewRequest$ = state<CatalogPreviewRequest | null>(null);
  const previewRequest$ = computed((get) => {
    return get(requests$)?.previews ?? null;
  });
  const view = createCatalogPagingView(
    createCatalogSource(undefined, undefined, library, tab, {
      initial$: computed((get) => {
        return get(initialPreviewRequest$);
      }),
      current$: previewRequest$,
    }),
  );
  const resetActive$ = resetSignal();
  return {
    ...tab,
    view,
    activate$: command(({ get, set }, parentSignal: AbortSignal) => {
      const signal = set(resetActive$, parentSignal);
      const requests: CatalogTabRequests = {
        previews: async (createClient, query, ids) => {
          if (tab.collection === "favorites") {
            const page = await loadFavoritesPage(createClient, query, signal);
            return favoriteThumbnailPreviews(page.favorites);
          }
          return await loadLibraryPreviews(createClient, ids, signal);
        },
        run: (operation, callerSignal) => {
          return operation(AbortSignal.any([signal, callerSignal]));
        },
      };
      if (!get(initialPreviewRequest$)) {
        set(initialPreviewRequest$, () => {
          return requests.previews;
        });
      }
      set(requests$, requests);
    }),
    deactivate$: command(({ set }) => {
      set(resetActive$);
      set(requests$, null);
    }),
    loadMore$: command(({ get, set }, signal: AbortSignal) => {
      const requests = get(requests$);
      return requests
        ? requests.run((ownedSignal) => {
            return set(view.loadMore$, ownedSignal);
          }, signal)
        : Promise.resolve();
    }),
    loadThroughArtifact$: command(
      ({ get, set }, artifactId: string, signal: AbortSignal) => {
        const requests = get(requests$);
        return requests
          ? requests.run((ownedSignal) => {
              return set(view.loadThroughArtifact$, artifactId, ownedSignal);
            }, signal)
          : Promise.resolve();
      },
    ),
    contentRef$: createCatalogContentRef(),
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

function createCatalogTabCache(
  source: CatalogSource,
  library: ReturnType<typeof createArtifactLibraryQuerySignals>,
) {
  // Only this finite tab family is retained for one page/query lifetime. Each
  // tab's computed first page stays lazy and memoized across tab switches.
  const tabs$ = computed((get) => {
    get(authenticatedSessionKey$);
    const request = get(library.request$);
    if (!request) {
      return [];
    }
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
    const filters: readonly Omit<ArtifactCatalogTab, "collection">[] = [
      { kind: null, category: null },
      ...categories.map((category) => {
        return {
          kind: null,
          category,
        };
      }),
      ...kinds.map((kind) => {
        return { kind, category: null };
      }),
    ];
    const collections: readonly ArtifactLibraryCollection[] = [
      "all",
      "favorites",
    ];
    return filters.flatMap((filter) => {
      return collections.map((collection) => {
        const tab = { ...filter, collection };
        return createCatalogTabSignals(tabLibrary, tab);
      });
    });
  });
  const selectedTab$ = computed((get) => {
    const kind = get(source.kind$);
    const category = get(source.category$);
    const collection = get(library.collection$);
    return get(tabs$).find((tab) => {
      return (
        tab.kind === kind &&
        tab.category === category &&
        tab.collection === collection
      );
    });
  });
  const deactivateTab$ = command(({ get, set }) => {
    const tab = get(selectedTab$);
    if (tab) {
      set(tab.deactivate$);
    }
  });
  const activateTab$ = command(({ get, set }, signal: AbortSignal) => {
    const tab = get(selectedTab$);
    if (tab) {
      set(tab.activate$, signal);
    }
  });
  return { selectedTab$, deactivateTab$, activateTab$ };
}

function createCatalogFilter$(
  source: CatalogSource,
  deactivateTab$: Command<void, []>,
  activateTab$: Command<void, [AbortSignal]>,
) {
  return command(
    ({ get, set }, filter: Omit<ArtifactCatalogTab, "collection">) => {
      if (
        get(source.kind$) === filter.kind &&
        get(source.category$) === filter.category
      ) {
        return;
      }
      set(deactivateTab$);
      set(source.kind$, filter.kind);
      set(source.category$, filter.category);
      set(activateTab$, get(pageSignal$));
    },
  );
}

export function createArtifactCatalogSignals(
  libraryEnabled$: Computed<Promise<boolean>>,
): ArtifactCatalogSignals {
  const library = createArtifactLibraryQuerySignals(libraryEnabled$);
  const source = createCatalogSource(undefined, undefined, library);
  const selection = createCatalogSelectionSignals(source);
  const { selectedTab$, deactivateTab$, activateTab$ } = createCatalogTabCache(
    source,
    library,
  );
  const emptyContentRef$ = onRef(command(() => {}));
  const reloadCatalog$ = createCatalogReload$(
    source,
    selection.refreshArtifactPreviews$,
  );
  const setFilter$ = createCatalogFilter$(source, deactivateTab$, activateTab$);
  const setKind$ = command(({ set }, kind: ArtifactCatalogKind | null) => {
    set(setFilter$, { kind, category: null });
  });
  const setCategory$ = command(
    ({ set }, category: ArtifactCatalogCategory | null) => {
      set(setFilter$, { kind: null, category });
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
    catalog$: computed((get) => {
      const tab = get(selectedTab$);
      return tab ? get(tab.view.catalog$) : get(source.firstPage$);
    }),
    pagingState$: computed((get) => {
      const tab = get(selectedTab$);
      return tab ? get(tab.view.pagingState$) : "idle";
    }),
    loadMore$: command(({ get, set }, signal: AbortSignal) => {
      signal.throwIfAborted();
      const tab = get(selectedTab$);
      return tab ? set(tab.loadMore$, signal) : Promise.resolve();
    }),
    loadThroughArtifact$: command(
      ({ get, set }, artifactId: string, signal: AbortSignal) => {
        signal.throwIfAborted();
        const tab = get(selectedTab$);
        return tab
          ? set(tab.loadThroughArtifact$, artifactId, signal)
          : Promise.resolve();
      },
    ),
    contentRef$: computed((get) => {
      return get(selectedTab$)?.contentRef$ ?? emptyContentRef$;
    }),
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
