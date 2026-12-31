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
import { reloadCatalog$ } from "./artifact-catalog-reload.ts";
import { resetSignal } from "../utils.ts";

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
  readonly artifact: ArtifactSummary;
  readonly favoritedAt?: string;
  readonly hasFavoriteStatus: boolean;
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

// Each page shares one lazy cover request. Titles and pagination do not wait for it.
function createCatalogCovers(
  page: CatalogPage | Computed<Promise<CatalogPage>>,
): CatalogCovers {
  return computed(async (get) => {
    const { artifacts } = "artifacts" in page ? page : await get(page);
    return readCatalogCovers(get(apiClient$), artifacts);
  });
}

async function readCatalogCovers(
  client: ApiClientFactory,
  entries: readonly CatalogEntry[],
) {
  const covers: { id: string; url: string }[] = [];
  const references: { id: string; url: string }[] = [];
  for (const { id, artifact } of entries) {
    if (!artifact.thumbnail) {
      continue;
    }
    const url = publicAttachmentUrl(artifact.thumbnail.url);
    if (parseArtifactReference(url, location.origin)) {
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
  // A missing cover must not hide its neighbours.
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

function readCatalogPage({
  query,
  collection,
  favoritesEnabled,
  local,
  favorites,
}: ResolvedCatalogQuery): CatalogPage {
  if (collection === "favorites") {
    if (!favorites) {
      return { artifacts: [], nextCursor: null };
    }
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
  readonly covers$: CatalogCovers;
}

interface CatalogList {
  readonly artifacts: readonly CatalogRow[];
  readonly nextCursor: string | null;
}

function withCovers(page: CatalogPage, covers$: CatalogCovers): CatalogList {
  return {
    artifacts: page.artifacts.map((entry) => {
      return { ...entry, covers$ };
    }),
    nextCursor: page.nextCursor,
  };
}

// A query owns just its current rows. A late cursor cannot extend a replacement list.
function createCatalogPaging(request$: Computed<CatalogQuery | null>) {
  const query$ = computed(async (get) => {
    const request = get(request$);
    if (!request) {
      return null;
    }
    const favorites =
      request.collection === "favorites"
        ? await get(localFavorites$)
        : undefined;
    const local = await get(localArtifactRows$);
    return { ...request, local, favorites };
  });
  const appended$ = state<{
    query: ResolvedCatalogQuery;
    list: CatalogList;
  } | null>(null);
  const resetPaging$ = resetSignal();
  const firstPage$ = computed(async (get): Promise<CatalogPage> => {
    const query = await get(query$);
    return query ? readCatalogPage(query) : { artifacts: [], nextCursor: null };
  });
  const firstCovers$ = createCatalogCovers(firstPage$);
  const pages$ = computed(async (get) => {
    const appended = get(appended$);
    return appended && appended.query === (await get(query$))
      ? appended.list
      : withCovers(await get(firstPage$), firstCovers$);
  });
  const loadMore$ = command(async ({ get, set }, parent: AbortSignal) => {
    const signal = set(resetPaging$, parent);
    const current = get(query$);
    const [query, list] = await Promise.all([current, get(pages$)]);
    signal.throwIfAborted();
    if (!query || !list.nextCursor || get(query$) !== current) {
      return;
    }
    const page = readCatalogPage({
      ...query,
      query: { ...query.query, cursor: list.nextCursor },
    });
    const next = withCovers(page, createCatalogCovers(page));
    set(appended$, {
      query,
      list: {
        artifacts: [...list.artifacts, ...next.artifacts],
        nextCursor: page.nextCursor,
      },
    });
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
        return row.threadId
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
  keyword$: Computed<string>,
  filters: {
    readonly category$: Computed<string | null>;
    readonly kind$: Computed<string | null>;
    readonly ascending$: Computed<boolean>;
    readonly favorites$: Computed<boolean>;
  },
) {
  const query$ = computed((get): CatalogQuery | null => {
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
      search: get(keyword$),
    });
  });
  const { list$, loadMore$ } = createCatalogPaging(query$);
  return { list$, loadMore$ };
}

export function createArtifactCatalogSignals() {
  const filters$ = state<
    (ArtifactCatalogQuery & { readonly owner: string | null }) | null
  >(null);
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
      return get(filters$)?.search ?? "";
    }),
    setSearch$: command(({ get, set }, search: string, signal: AbortSignal) => {
      signal.throwIfAborted();
      const filters = get(filters$);
      if (filters) {
        set(clearPages$);
        set(filters$, { ...filters, search });
      }
    }),
    initializeQuery$: command(({ get, set }, filters: ArtifactCatalogQuery) => {
      set(clearPages$);
      set(filters$, { ...filters, owner: get(authenticatedSessionKey$) });
    }),
    cancelQuery$: command(({ set }) => {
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
        artifacts: artifacts.map(({ artifact, covers$ }) => {
          return { ...artifact, covers$ };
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
