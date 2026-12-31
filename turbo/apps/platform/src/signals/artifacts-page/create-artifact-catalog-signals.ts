import { artifactChangedPayloadSchema } from "@okouai/api-contracts/validators/realtime";
import {
  localArtifactRows$,
  artifactWithSource$,
  localArtifactPage,
  localFavorites$,
} from "./owned-artifacts.ts";
import { threadArtifactId } from "./artifact-location.ts";
import { artifactLibraryPreviewsContract } from "@okouai/api-contracts/client/artifact-library-previews";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import {
  attachmentThumbnailUrl,
  readAttachmentThumbnail,
} from "../attachment-resource-url.ts";
import { command, computed, state, type Command, type Computed } from "ccstate";
import { artifactCatalogContract } from "@okouai/api-contracts/client/artifact-catalog";
import { artifactFavoritesContract } from "@okouai/api-contracts/client/artifact-favorites";
import type {
  ArtifactCatalogCategory,
  ArtifactCatalogDirection,
  ArtifactCatalogKind,
  ArtifactCatalogListClientQuery,
  ArtifactDetail,
  ArtifactSummary,
} from "@okouai/api-contracts/contracts/artifact-catalog";

import { accept } from "../../lib/accept.ts";
import { publicAttachmentUrl } from "../../views/okou-page/attachment-url.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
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
export const ARTIFACT_CATALOG_SEARCH_DEBOUNCE_MS = 300;
const COVER_SIZE = { width: 640 } as const;

export type ArtifactLibraryCollection = "all" | "favorites";
export type CatalogArtifactDetail = ArtifactDetail & {
  readonly isOwner?: boolean;
};

type CatalogCovers = Computed<Promise<Readonly<Record<string, string>>>>;

export type CatalogArtifact = ArtifactSummary & {
  readonly covers$: CatalogCovers;
};

export interface ArtifactCatalogPage {
  readonly artifacts: readonly CatalogArtifact[];
  readonly nextCursor: string | null;
}

interface CatalogEntry {
  readonly threadId?: string | null;
  readonly id: string;
  readonly artifact: ArtifactSummary | null;
  readonly favoritedAt?: string;
  readonly hasFavoriteStatus: boolean;
  readonly legacyFavorite?: boolean;
}

interface CatalogQuery {
  readonly query: ArtifactCatalogListClientQuery;
  readonly collection: ArtifactLibraryCollection;
  readonly favoritesEnabled: boolean;
}

interface ResolvedCatalogQuery extends CatalogQuery {
  readonly local: Parameters<typeof localArtifactPage>[0];
  readonly favorites?: ReadonlyMap<string, string>;
}

interface CatalogPage {
  readonly artifacts: readonly CatalogEntry[];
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

export interface ArtifactCatalogSelection {
  readonly invalidateDetail$: Command<boolean, [unknown]>;
  readonly selectedArtifactDetail$: Computed<
    Promise<CatalogArtifactDetail | null>
  >;
}

export interface ArtifactCatalogViewSignals extends ArtifactCatalogSelection {
  readonly reload$: Command<void, []>;
  readonly catalog$: Computed<Promise<ArtifactCatalogPage>>;
  readonly loadMore$: Command<Promise<void>, [AbortSignal]>;
}

// A cursor page shares two lazy reads. Titles and pagination wait for neither.
function createCatalogBatch(
  page: CatalogPage | Computed<Promise<CatalogPage>>,
) {
  const statuses$ = computed(
    async (get): Promise<Readonly<Record<string, boolean>>> => {
      const { artifacts } = "artifacts" in page ? page : await get(page);
      if (!artifacts[0]?.hasFavoriteStatus || artifacts[0].favoritedAt) {
        return {};
      }
      const favorites = await get(localFavorites$);
      if (favorites) {
        return Object.fromEntries(
          artifacts.map(({ id }) => {
            return [id, favorites.has(id)];
          }),
        );
      }
      // Drop the Web status and list reads once directory-only APIs are
      // neither serving traffic nor retained for production rollback.
      get(artifactCatalogReload$);
      get(artifactFavoritesReload$);
      const result = await accept(
        get(apiClient$)(artifactFavoritesContract).status({
          query: {
            artifactIds: artifacts
              .map(({ id }) => {
                return id;
              })
              .join(","),
          },
        }),
        [200],
      );
      return result.body.favorites;
    },
  );
  const covers$: CatalogCovers = computed(async (get) => {
    const { artifacts } = "artifacts" in page ? page : await get(page);
    return readCatalogCovers(get(apiClient$), artifacts);
  });
  return { statuses$, covers$ };
}

async function readCatalogCovers(
  client: ApiClientFactory,
  entries: readonly CatalogEntry[],
) {
  const covers: { id: string; url: string }[] = [];
  const references: { id: string; url: string }[] = [];
  for (const { id, artifact, legacyFavorite } of entries) {
    if (!artifact?.thumbnail) {
      continue;
    }
    const url = publicAttachmentUrl(artifact.thumbnail.url);
    if (!legacyFavorite && parseArtifactReference(url, location.origin)) {
      references.push({ id, url: artifact.thumbnail.url });
      // A stale snapshot must never resolve a newer cover through the old reference.
      continue;
    }
    covers.push({ id, url });
  }
  const urls: Record<string, string> = {};
  if (references.length) {
    const result = await accept(
      client(artifactLibraryPreviewsContract).resolve({
        body: {
          artifactIds: references.map(({ id }) => {
            return id;
          }),
          expected: references,
        },
      }),
      [200],
      undefined,
      { showErrorToast: false },
    );
    for (const preview of result.body.previews) {
      urls[preview.artifactId] = attachmentThumbnailUrl(preview, COVER_SIZE);
    }
  }
  // A missing cover must not hide its neighbours, including shared favorites.
  await Promise.allSettled(
    covers
      .filter(({ id }) => {
        return !urls[id];
      })
      .map(async ({ id, url }) => {
        urls[id] = await readAttachmentThumbnail(client, url, COVER_SIZE);
      }),
  );
  return urls;
}

async function readCatalogPage(
  client: ApiClientFactory,
  {
    query,
    collection,
    favoritesEnabled,
    local,
    favorites,
  }: ResolvedCatalogQuery,
  signal?: AbortSignal,
): Promise<CatalogPage> {
  if (favorites) {
    // The product list only contains owned artifacts in this workspace. A
    // favorite cannot supply missing or revoked metadata, even when offline.
    const owned = local
      .filter(({ artifact }) => {
        return favorites.has(artifact.id);
      })
      .sort((a, b) => {
        return (
          favorites
            .get(b.artifact.id)!
            .localeCompare(favorites.get(a.artifact.id)!) ||
          b.artifact.id.localeCompare(a.artifact.id)
        );
      });
    const body = localArtifactPage(owned, { ...query, direction: "desc" });
    return {
      artifacts: body.rows.map(({ artifact, threadId }) => {
        return {
          id: artifact.id,
          artifact,
          threadId,
          favoritedAt: favorites.get(artifact.id),
          hasFavoriteStatus: true,
        };
      }),
      nextCursor: body.nextCursor,
    };
  }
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
          artifact,
          favoritedAt: createdAt,
          legacyFavorite: true,
          hasFavoriteStatus: true,
        };
      }),
      nextCursor: body.nextCursor,
    };
  }
  const body = localArtifactPage(local, query);
  return {
    artifacts: body.rows.map(({ artifact, threadId }) => {
      return {
        id: artifact.id,
        artifact,
        threadId,
        hasFavoriteStatus: favoritesEnabled,
      };
    }),
    nextCursor: body.nextCursor,
  };
}

export interface CatalogRow extends CatalogEntry {
  readonly batch: ReturnType<typeof createCatalogBatch>;
}

interface CatalogList {
  readonly artifacts: readonly CatalogRow[];
  readonly nextCursor: string | null;
}

function withBatch(page: CatalogPage, batch: CatalogRow["batch"]): CatalogList {
  return {
    artifacts: page.artifacts.map((entry) => {
      return { ...entry, batch };
    }),
    nextCursor: page.nextCursor,
  };
}

// A query owns just its current rows. A late cursor cannot extend a replacement list.
function createCatalogPaging(
  request$: Computed<CatalogQuery | null | Promise<CatalogQuery | null>>,
) {
  const query$ = computed(async (get) => {
    const request = await get(request$);
    if (!request) {
      return null;
    }
    const favorites =
      request.collection === "favorites"
        ? await get(localFavorites$)
        : undefined;
    // Realtime already replays both streams. A star change must not discard
    // additional pages or replace an open row action in the personal list.
    if (request.collection === "favorites" && !favorites) {
      get(artifactCatalogReload$);
      get(artifactFavoritesReload$);
    }
    const local =
      request.collection === "favorites" && !favorites
        ? []
        : await get(localArtifactRows$);
    return { ...request, local, favorites };
  });
  const appended$ = state<{
    query: ResolvedCatalogQuery;
    list: CatalogList;
  } | null>(null);
  const resetPaging$ = resetSignal();
  const firstPage$ = computed(async (get): Promise<CatalogPage> => {
    // Opening the checkpoint may have replaced this request before it can start a legacy read.
    const current = get(query$);
    const query = await current;
    if (
      !query ||
      (query.collection === "favorites" &&
        !query.favorites &&
        get(query$) !== current)
    ) {
      return { artifacts: [], nextCursor: null };
    }
    return readCatalogPage(get(apiClient$), query);
  });
  const firstBatch = createCatalogBatch(firstPage$);
  const pages$ = computed(async (get) => {
    const appended = get(appended$);
    return appended && appended.query === (await get(query$))
      ? appended.list
      : withBatch(await get(firstPage$), firstBatch);
  });
  const loadMore$ = command(async ({ get, set }, parent: AbortSignal) => {
    const signal = set(resetPaging$, parent);
    const current = get(query$);
    const [query, list] = await Promise.all([current, get(pages$)]);
    signal.throwIfAborted();
    if (!query || !list.nextCursor || get(query$) !== current) {
      return;
    }
    const page = await readCatalogPage(
      get(apiClient$),
      {
        ...query,
        query: { ...query.query, cursor: list.nextCursor },
      },
      signal,
    );
    signal.throwIfAborted();
    if (get(query$) === current) {
      const next = withBatch(page, createCatalogBatch(page));
      set(appended$, {
        query,
        list: {
          artifacts: [...list.artifacts, ...next.artifacts],
          nextCursor: page.nextCursor,
        },
      });
    }
  });
  const clearPages$ = command(({ set }) => {
    set(resetPaging$);
    set(appended$, null);
  });
  const list$ = computed(async (get) => {
    const pages = await get(pages$);
    return {
      ...pages,
      artifacts: pages.artifacts.map((row) => {
        return row.threadId && row.artifact
          ? {
              ...row,
              artifact: get(artifactWithSource$)(row.artifact, row.threadId),
            }
          : row;
      }),
    };
  });
  return { firstPage$, list$, loadMore$, clearPages$ };
}

export async function readCatalogDetail(
  client: ApiClientFactory,
  artifactId: string,
  chatThreadId?: string,
) {
  const result = await accept(
    client(artifactCatalogContract).get({
      params: { artifactId },
      query: chatThreadId ? { chatThreadId } : {},
      fetchOptions: { cache: "no-store" },
    }),
    [200, 404],
  );
  return result.status === 404 ? null : result.body;
}

export function createCatalogSelectionSignals(
  selectedId$: Computed<string | null>,
  {
    chatThreadId,
    favoritePreview$,
  }: {
    chatThreadId?: string;
    favoritePreview$?: Computed<boolean>;
  },
): ArtifactCatalogSelection {
  const detailVersion$ = state(0);
  const invalidateDetail$ = command(({ get, set }, payload: unknown) => {
    const change = artifactChangedPayloadSchema.safeParse(payload);
    if (!change.success || change.data.artifactId !== get(selectedId$)) {
      return false;
    }
    set(detailVersion$, (version) => {
      return version + 1;
    });
    return true;
  });
  const selectedArtifactDetail$ = computed(
    async (get): Promise<CatalogArtifactDetail | null> => {
      const artifactId = get(selectedId$);
      if (!artifactId || !get(authenticatedSessionKey$)) {
        return null;
      }
      get(detailVersion$);
      if (favoritePreview$ && get(favoritePreview$)) {
        const result = await accept(
          get(apiClient$)(artifactFavoritesContract).get({
            params: { artifactId },
            fetchOptions: { cache: "no-store" },
          }),
          [200, 404],
        );
        return result.status === 404 ? null : result.body;
      }
      return readCatalogDetail(get(apiClient$), artifactId, chatThreadId);
    },
  );

  return {
    selectedArtifactDetail$,
    invalidateDetail$,
  };
}

function catalogRequest(filters: ArtifactCatalogQuery): CatalogQuery {
  const { kind, category, direction, collection = "all" } = filters;
  const keyword = filters.search.trim();
  return {
    collection,
    favoritesEnabled: filters.favoritesEnabled,
    query: {
      limit: ARTIFACT_CATALOG_PAGE_SIZE,
      ...(kind ? { kind } : {}),
      ...(category ? { category } : {}),
      direction,
      ...(keyword ? { keyword } : {}),
    },
  };
}

// A directory consumes cursor pages only. Its query comes from the URL and
// its lifetime never owns the Library's cards, viewport, or filter controls.
export function createArtifactDirectory(
  keyword$: Computed<Promise<string>>,
  filters: {
    readonly category$: Computed<string | null>;
    readonly kind$: Computed<string | null>;
    readonly ascending$: Computed<boolean>;
    readonly favorites$: Computed<boolean>;
  },
) {
  const query$ = computed(async (get): Promise<CatalogQuery | null> => {
    if (!get(authenticatedSessionKey$)) {
      return null;
    }
    const favorites = get(filters.favorites$);
    const category = get(filters.category$);
    const kind = get(filters.kind$);
    const selectedCategory = catalogCategories.find((item) => {
      return item === category;
    });
    const selectedKind = catalogKinds.find((item) => {
      return item === kind;
    });
    return catalogRequest({
      collection: favorites ? "favorites" : "all",
      favoritesEnabled: true,
      category: selectedCategory ?? null,
      kind: selectedCategory ? null : (selectedKind ?? null),
      direction: get(filters.ascending$) ? "asc" : "desc",
      search: await get(keyword$),
    });
  });
  const { list$, loadMore$ } = createCatalogPaging(query$);
  return { list$, loadMore$ };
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
    return catalogRequest(filters);
  });
  const { firstPage$, list$, loadMore$, clearPages$ } =
    createCatalogPaging(query$);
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
    mountedDetails$: layout.mountedDetails$,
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
      async ({ get, set }, search: string, parent: AbortSignal) => {
        const signal = set(resetSearch$, parent);
        set(search$, search);
        if (search.trim() && get(filters$)?.collection === "favorites") {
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

export function createThreadResourceCatalog(chatThreadId: string) {
  const reloadVersion$ = state(0);
  const query$ = computed((get): CatalogQuery => {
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
  return {
    chatThreadId,
    catalog$: computed(async (get) => {
      const { artifacts, nextCursor } = await get(list$);
      return {
        artifacts: artifacts.flatMap(({ artifact, batch }) => {
          return artifact ? [{ ...artifact, covers$: batch.covers$ }] : [];
        }),
        nextCursor,
      };
    }),
    loadMore$,
    reload$: command(({ set }) => {
      set(clearPages$);
      set(reloadVersion$, (version) => {
        return version + 1;
      });
    }),
  };
}

export function createThreadGallery(
  chatThreadId: string,
): ArtifactCatalogViewSignals {
  return {
    ...createThreadResourceCatalog(chatThreadId),
    ...createCatalogSelectionSignals(threadArtifactId(chatThreadId), {
      chatThreadId,
    }),
  };
}
