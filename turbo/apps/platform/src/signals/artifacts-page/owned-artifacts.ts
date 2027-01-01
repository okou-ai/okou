import { command, computed, state } from "ccstate";
import { array, number, object, string } from "zod";
import type {
  ArtifactDirectoryRow,
  UserArtifactPage,
} from "@okouai/api-contracts/contracts/artifact-sync";
import { artifactSyncContract } from "@okouai/api-contracts/client/artifact-sync";
import type { SyncFrontierStream } from "@okouai/api-contracts/contracts/sync-frontier";
import { artifactChangedTopic } from "@okouai/api-contracts/validators/realtime";
import {
  replayArtifactPage,
  type ArtifactDirectory,
} from "@okouai/core/artifact-replay";
import type {
  ArtifactCatalogCategory,
  ArtifactCatalogDirection,
  ArtifactCatalogKind,
  ArtifactSummary,
} from "@okouai/api-contracts/contracts/artifact-catalog";
import { accept } from "../../lib/accept.ts";
import { fetchStartupResource } from "../../lib/resource-fetch.ts";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$, clerk$ } from "../auth.ts";
import { canonicalProjectChatThreads$ } from "../chat-page/chat-thread-event-sourcing.ts";
import {
  openArtifactCache,
  type FavoriteCheckpoint,
} from "../external/artifact-idb.ts";
import { waitAblyInvalidationLoopUntil$ } from "../realtime.ts";
import {
  createDeferredPromise,
  type DeferredPromise,
  onDomEventFn,
  resetSignal,
  detach,
  Reason,
  throttleCommand,
  throwIfAbort,
} from "../utils.ts";

interface Owner {
  id: symbol;
  key: string;
  scope: { userId: string; orgId: string };
  cache: Awaited<ReturnType<typeof openArtifactCache>>;
  signal: AbortSignal;
  directory?: ArtifactDirectory;
  favorites?: FavoriteCheckpoint;
  pendingInitial?: DeferredPromise<void>;
}

function resolvePendingInitial(owner: Owner, read?: Promise<void>): void {
  if (owner.pendingInitial && !owner.pendingInitial.settled()) {
    owner.pendingInitial.resolve(read);
  }
}

function rejectPendingInitial(owner: Owner, error: unknown): void {
  if (owner.pendingInitial && !owner.pendingInitial.settled()) {
    owner.pendingInitial.reject(error);
  }
}

const r2ArtifactSnapshotSchema = object({
  userId: string(),
  orgId: string(),
  throughSeq: number().int().nonnegative(),
  rows: array(
    object({
      threadId: string().nullable(),
      artifact: object({
        id: string(),
        title: string(),
        createdAt: string(),
      }).loose(),
    }),
  ),
});

const current$ = state<Owner | null>(null);
const resetDirectory$ = resetSignal();
const opening$ = state<{
  key: string | null;
  parent: AbortSignal;
  read: Promise<void>;
} | null>(null);
const initialRead$ = state<Promise<void> | null>(null);
const activeDirectoryId$ = computed((get) => {
  const current = get(current$);
  return current && current.key === get(authenticatedSessionKey$)
    ? current.id
    : null;
});

export function replayFavorites(
  current: FavoriteCheckpoint | undefined,
  page: UserArtifactPage,
) {
  if (!page.reset) {
    if (!current || page.throughSeq < current.throughSeq) {
      throw new Error("Invalid favorite cursor");
    }
    if (page.throughSeq === current.throughSeq) {
      if (page.more || page.upserts.length || page.deletes.length) {
        throw new Error("Non-advancing favorite cursor");
      }
      return current;
    }
  }
  const rows = new Map(page.reset ? [] : current?.rows);
  for (const id of page.deletes) {
    rows.delete(id);
  }
  for (const { artifactId, createdAt } of page.upserts) {
    rows.set(artifactId, createdAt);
  }
  return { throughSeq: page.throughSeq, rows };
}

const refreshArtifactDirectory$ = command(
  async ({ get, set }, id: symbol, signal: AbortSignal) => {
    const owner = get(current$);
    if (!owner || get(activeDirectoryId$) !== id) {
      return;
    }
    const client = get(apiClient$)(artifactSyncContract);
    let directory = owner.directory;
    let favorites = owner.favorites;
    for (;;) {
      signal.throwIfAborted();
      const { body } = await accept(
        client.read({
          query: {
            since: directory?.throughSeq,
            favoritesSince: favorites?.throughSeq ?? -1,
          },
          fetchOptions: { signal },
        }),
        [200],
        signal,
        { showErrorToast: false },
      );
      signal.throwIfAborted();
      if (get(activeDirectoryId$) !== id) {
        return;
      }
      directory = replayArtifactPage(owner.scope, directory, body);
      if (!body.favorites) {
        throw new Error("Missing personal favorites page");
      }
      favorites = replayFavorites(favorites, body.favorites);
      if (!body.more && !body.favorites.more) {
        break;
      }
    }
    if (directory === owner.directory && favorites === owner.favorites) {
      return;
    }
    const saved =
      directory !== owner.directory
        ? await owner.cache.save(owner.directory, directory)
        : directory;
    signal.throwIfAborted();
    const savedFavorites =
      favorites !== owner.favorites
        ? await owner.cache.saveFavorites(owner.favorites, favorites)
        : favorites;
    signal.throwIfAborted();
    if (get(activeDirectoryId$) === id) {
      set(current$, { ...owner, directory: saved, favorites: savedFavorites });
    }
  },
);

// An invalidation during the first snapshot must not cancel readers waiting
// on it. Collapse changes during a sync into a single follow-up delta.
const syncDirectory$ = throttleCommand(refreshArtifactDirectory$, 0, (id) => {
  return id;
});

export const reconcileDirectory$ = command(({ get, set }) => {
  const owner = get(current$);
  if (!owner || owner.id !== get(activeDirectoryId$)) {
    return;
  }
  const read = set(syncDirectory$, owner.id, owner.signal);
  if (!owner.directory || owner.favorites === undefined) {
    set(initialRead$, read);
    resolvePendingInitial(owner, read);
  }
  detach(read, Reason.Daemon, "refresh artifact directory");
});

export const failArtifactInitialRead$ = command(({ get }, error: unknown) => {
  const owner = get(current$);
  if (owner && owner.id === get(activeDirectoryId$)) {
    rejectPendingInitial(owner, error);
  }
});

export const retireArtifactDirectory$ = command(({ get, set }) => {
  const owner = get(current$);
  set(opening$, null);
  set(initialRead$, null);
  set(current$, null);
  set(resetDirectory$);
  if (owner) {
    detach(owner.cache.retire(), Reason.Daemon, "retire artifact cache");
  }
});

const openDirectory$ = command(async ({ get, set }, signal: AbortSignal) => {
  const clerk = await get(clerk$);
  signal.throwIfAborted();
  const key = get(authenticatedSessionKey$);
  if (!key || !clerk.user || !clerk.organization) {
    return;
  }
  const scope = { userId: clerk.user.id, orgId: clerk.organization.id };
  const cache = await openArtifactCache(scope, signal);
  // Release the database if initialization fails before the owner takes over.
  using _opening = {
    [Symbol.dispose]() {
      if (get(current$)?.cache !== cache) {
        cache.close();
      }
    },
  };
  const [stored, favorites] = await Promise.all([
    cache.read(),
    cache.readFavorites(),
  ]);
  signal.throwIfAborted();
  if (key !== get(authenticatedSessionKey$)) {
    return;
  }
  signal.addEventListener(
    "abort",
    onDomEventFn(() => {
      if (get(current$)?.cache === cache) {
        cache.close();
      }
    }),
    { once: true },
  );
  const pendingInitial =
    !stored || favorites === undefined
      ? createDeferredPromise<void>({ rejection: "owner" }, signal)
      : undefined;
  set(current$, {
    // A reopened directory must not join a trailing refresh from its previous lifetime.
    id: Symbol(),
    scope,
    key,
    cache,
    signal,
    directory: stored,
    favorites,
    pendingInitial,
  });
  if (pendingInitial) {
    set(initialRead$, pendingInitial.promise);
  }
});

export const openArtifactDirectory$ = command(
  async (
    { get, set },
    parent: AbortSignal,
  ): Promise<{
    readonly artifacts?: number;
    readonly artifactFavorites?: number;
  }> => {
    const existing = get(current$);
    if (existing && existing.id === get(activeDirectoryId$)) {
      return {
        artifacts: existing.directory?.throughSeq,
        artifactFavorites: existing.favorites?.throughSeq,
      };
    }
    const signal = set(resetDirectory$, parent);
    set(current$, null);
    set(initialRead$, null);
    const opening = set(openDirectory$, signal);
    set(opening$, {
      key: get(authenticatedSessionKey$),
      parent,
      read: opening,
    });
    await opening;
    signal.throwIfAborted();
    const owner = get(current$);
    if (!owner || owner.id !== get(activeDirectoryId$)) {
      return {};
    }
    return {
      artifacts: owner.directory?.throughSeq,
      artifactFavorites: owner.favorites?.throughSeq,
    };
  },
);

const installArtifactSnapshotFromUrl$ = command(
  async (
    { get, set },
    url: string,
    expectedThroughSeq: number | undefined,
    signal: AbortSignal,
  ) => {
    const owner = get(current$);
    if (!owner || owner.id !== get(activeDirectoryId$)) {
      return;
    }
    const response = await fetchStartupResource(
      url,
      { resource: "snapshot", operation: "artifacts" },
      signal,
    );
    if (!response.ok) {
      throw new Error(`Artifact snapshot fetch failed: ${response.status}`);
    }
    const parsed = r2ArtifactSnapshotSchema.parse(await response.json());
    signal.throwIfAborted();
    if (
      parsed.userId !== owner.scope.userId ||
      parsed.orgId !== owner.scope.orgId ||
      (expectedThroughSeq !== undefined &&
        parsed.throughSeq !== expectedThroughSeq)
    ) {
      throw new Error("Mismatched artifact snapshot");
    }
    const snapshot: ArtifactDirectory = {
      userId: parsed.userId,
      orgId: parsed.orgId,
      throughSeq: parsed.throughSeq,
      rows: parsed.rows as unknown as ArtifactDirectoryRow[],
    };
    const saved = await owner.cache.save(owner.directory, snapshot);
    signal.throwIfAborted();
    const latest = get(current$);
    if (latest && latest.id === owner.id) {
      set(current$, { ...latest, directory: saved });
    }
  },
);

export const applyArtifactFrontier$ = command(
  async (
    { get, set },
    frontier: {
      readonly artifacts: SyncFrontierStream;
      readonly artifactFavorites: SyncFrontierStream;
    },
    signal: AbortSignal,
  ) => {
    const owner = get(current$);
    if (!owner || owner.id !== get(activeDirectoryId$)) {
      return;
    }
    const { artifacts, artifactFavorites } = frontier;
    if (
      artifacts.action === "upToDate" &&
      artifactFavorites.action === "upToDate" &&
      owner.directory &&
      owner.favorites !== undefined
    ) {
      resolvePendingInitial(owner);
      return;
    }
    if (artifacts.action === "snapshot" && artifacts.url) {
      const read = set(
        installArtifactSnapshotFromUrl$,
        artifacts.url,
        artifacts.throughSeq,
        signal,
      );
      if (!owner.directory) {
        set(initialRead$, read);
      }
      // eslint-disable-next-line no-restricted-syntax -- settle pendingInitial before rethrowing
      try {
        await read;
      } catch (error) {
        throwIfAbort(error);
        rejectPendingInitial(owner, error);
        throw error;
      }
      signal.throwIfAborted();
      const refreshed = get(current$);
      if (
        !artifacts.hasTail &&
        artifactFavorites.action === "upToDate" &&
        refreshed?.favorites !== undefined
      ) {
        resolvePendingInitial(owner);
        return;
      }
    }
    set(reconcileDirectory$);
  },
);

export const subscribeArtifactDirectory$ = command(
  async ({ set }, member: Promise<boolean>, parent: AbortSignal) => {
    const authenticated = await member;
    parent.throwIfAborted();
    if (!authenticated) {
      return;
    }
    await set(
      waitAblyInvalidationLoopUntil$,
      {
        scope: "member",
        topic: artifactChangedTopic,
        invalidations: [reconcileDirectory$],
      },
      parent,
    );
  },
);

// A failed IndexedDB read never installed an owner for reconciliation.
export const retryDirectory$ = command(({ get, set }) => {
  if (get(activeDirectoryId$)) {
    set(reconcileDirectory$);
    return;
  }
  const opening = get(opening$);
  if (
    opening &&
    opening.key === get(authenticatedSessionKey$) &&
    !opening.parent.aborted
  ) {
    detach(
      (async () => {
        await set(openArtifactDirectory$, opening.parent);
        set(reconcileDirectory$);
      })(),
      Reason.Daemon,
      "reopen artifact directory",
    );
  }
});

const favorites$ = computed((get) => {
  return get(activeDirectoryId$) ? get(current$)?.favorites : undefined;
});
export const localFavorites$ = computed(async (get) => {
  if (get(favorites$) === undefined) {
    await get(opening$)?.read;
    await get(initialRead$);
  }
  return get(favorites$)?.rows;
});

// A relation-only delta updates stars without discarding loaded catalog pages.
const directory$ = computed((get) => {
  return get(activeDirectoryId$) ? get(current$)?.directory : undefined;
});
// Headers can name an artifact from the current workspace before its preview loads.
export const artifactTitles$ = computed((get) => {
  return new Map(
    get(directory$)?.rows.map(({ artifact }) => {
      return [artifact.id, artifact.title];
    }),
  );
});

export const localArtifactRows$ = computed(async (get) => {
  if (!get(directory$)) {
    await get(opening$)?.read;
    await get(initialRead$);
  }
  const directory = get(directory$);
  if (!directory) {
    return [];
  }
  return [...directory.rows].sort((a, b) => {
    return (
      b.artifact.createdAt.localeCompare(a.artifact.createdAt) ||
      b.artifact.id.localeCompare(a.artifact.id)
    );
  });
});

// Chat changes affect labels and mention ranking, never cursor membership.
export const artifactWithSource$ = computed((get) => {
  const threads = new Map(
    get(canonicalProjectChatThreads$).map((thread) => {
      return [thread.id, thread];
    }),
  );
  return (
    artifact: ArtifactSummary,
    threadId: string | null,
  ): ArtifactSummary => {
    const source = threadId ? threads.get(threadId) : undefined;
    return source
      ? {
          ...artifact,
          sourceChatThread: { id: source.id, title: source.title ?? "" },
          ...(artifact.kind === "shared-thread"
            ? {}
            : { chatReference: { projectId: source.projectId ?? null } }),
        }
      : artifact;
  };
});

export const localArtifacts$ = computed(async (get) => {
  const rows = await get(localArtifactRows$);
  const withSource = get(artifactWithSource$);
  return rows.map(({ artifact, threadId }) => {
    return { artifact: withSource(artifact, threadId), threadId };
  });
});

export interface LocalArtifactQuery {
  readonly limit: number;
  readonly cursor?: string;
  readonly chatThreadId?: string;
  readonly kind?: ArtifactCatalogKind;
  readonly category?: ArtifactCatalogCategory;
  readonly keyword?: string;
  readonly direction?: ArtifactCatalogDirection;
}

export function localArtifactPage(
  rows: readonly { artifact: ArtifactSummary; threadId: string | null }[],
  query: LocalArtifactQuery,
) {
  const keyword = query.keyword?.toLowerCase();
  const matches = rows.filter(({ artifact, threadId }) => {
    return (
      (!query.chatThreadId || threadId === query.chatThreadId) &&
      (!query.kind || artifact.kind === query.kind) &&
      (!query.category || artifact.category === query.category) &&
      (!keyword || artifact.title.toLowerCase().includes(keyword))
    );
  });
  if (query.direction === "asc") {
    matches.reverse();
  }
  const offset = Number(query.cursor ?? 0);
  const end = offset + query.limit;
  return {
    rows: matches.slice(offset, end),
    nextCursor: end < matches.length ? String(end) : null,
  };
}
