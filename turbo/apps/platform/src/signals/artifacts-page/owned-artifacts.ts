import { command, computed, state } from "ccstate";
import { artifactSyncContract } from "@okouai/api-contracts/client/artifact-sync";
import { artifactChangedTopic } from "@okouai/api-contracts/validators/realtime";
import {
  replayArtifactPage,
  type ArtifactDirectory,
} from "@okouai/core/artifact-replay";
import type {
  ArtifactCatalogListClientQuery,
  ArtifactSummary,
} from "@okouai/api-contracts/contracts/artifact-catalog";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$, clerk$ } from "../auth.ts";
import { canonicalProjectChatThreads$ } from "../chat-page/chat-thread-event-sourcing.ts";
import { artifactLocalSyncEnabled$ } from "../external/feature-switch.ts";
import { artifactCache } from "../external/artifact-idb.ts";
import { setAblyInvalidationLoop$ } from "../realtime.ts";
import { onDomEventFn, resetSignal, detach, Reason } from "../utils.ts";

interface Owner {
  key: string;
  scope: { userId: string; orgId: string };
  cache: ReturnType<typeof artifactCache>;
  signal: AbortSignal;
  directory?: ArtifactDirectory;
}
const current$ = state<Owner | null>(null);
const resetDirectory$ = resetSignal();
const opening$ = state<Promise<void> | null>(null);
const initialRead$ = state<Promise<void> | null>(null);
export const artifactOwner$ = computed((get) => {
  const current = get(current$);
  return current?.key === get(authenticatedSessionKey$) &&
    get(artifactLocalSyncEnabled$)
    ? current
    : null;
});
const supersedeRefresh$ = resetSignal();
const refreshArtifactDirectory$ = command(
  async ({ get, set }, parent: AbortSignal) => {
    const owner = get(artifactOwner$);
    if (!owner) {
      return;
    }
    const signal = set(supersedeRefresh$, parent);
    const client = get(apiClient$)(artifactSyncContract);
    let directory = owner.directory;
    for (;;) {
      signal.throwIfAborted();
      const { body } = await accept(
        client.read({
          query: directory ? { since: directory.throughSeq } : {},
          fetchOptions: { signal },
        }),
        [200],
        signal,
        { showErrorToast: false },
      );
      signal.throwIfAborted();
      if (owner !== get(artifactOwner$)) {
        return;
      }
      if (
        !body.reset &&
        directory?.throughSeq === body.throughSeq &&
        !body.more &&
        !body.upserts.length &&
        !body.deletes.length &&
        owner.directory === directory
      ) {
        return;
      }
      directory = replayArtifactPage(owner.scope, directory, body);
      if (!body.more) {
        break;
      }
    }
    const saved = await owner.cache.save(owner.directory, directory);
    signal.throwIfAborted();
    if (get(artifactOwner$) === owner) {
      set(current$, { ...owner, directory: saved });
    }
  },
);

export const reconcileDirectory$ = command(({ get, set }) => {
  const owner = get(artifactOwner$);
  if (owner) {
    const read = set(refreshArtifactDirectory$, owner.signal);
    if (!owner.directory) {
      set(initialRead$, read);
    }
    detach(read, Reason.Daemon, "refresh artifact directory");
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
  const cache = artifactCache(scope, signal);
  signal.addEventListener(
    "abort",
    onDomEventFn(async () => {
      if (get(current$)?.cache === cache) {
        await cache.close();
      }
    }),
    { once: true },
  );
  const stored = await cache.read();
  signal.throwIfAborted();
  if (key !== get(authenticatedSessionKey$)) {
    return;
  }
  set(current$, {
    scope,
    key,
    cache,
    signal,
    directory: stored,
  });
  // Reconcile also covers online and visibility changes before Ably attaches.
  set(
    setAblyInvalidationLoop$,
    {
      scope: "member",
      topic: artifactChangedTopic,
      invalidations: [reconcileDirectory$],
      reconcile: true,
    },
    signal,
  );
  set(reconcileDirectory$);
});

export const startArtifactDirectory$ = command(
  ({ get, set }, parent: AbortSignal) => {
    parent.throwIfAborted();
    const enabled = get(artifactLocalSyncEnabled$);
    if (enabled === Boolean(get(opening$))) {
      return;
    }
    const signal = set(resetDirectory$, parent);
    set(current$, null);
    set(initialRead$, null);
    const opening = enabled ? set(openDirectory$, signal) : null;
    set(opening$, opening);
    return opening;
  },
);

// Null selects the old endpoints. A cold or empty personal directory never does.
export const localArtifacts$ = computed(async (get) => {
  if (!get(artifactLocalSyncEnabled$)) {
    return null;
  }
  if (!get(artifactOwner$)?.directory) {
    await get(opening$);
    await get(initialRead$);
  }
  const directory = get(artifactOwner$)?.directory;
  if (!directory) {
    return [];
  }
  const threads = new Map(
    get(canonicalProjectChatThreads$).map((thread) => {
      return [thread.id, thread];
    }),
  );
  return directory.rows
    .map(({ artifact, threadId }) => {
      const source = threadId ? threads.get(threadId) : undefined;
      const summary: ArtifactSummary = source
        ? {
            ...artifact,
            sourceChatThread: { id: source.id, title: source.title ?? "" },
            ...(artifact.kind === "shared-thread"
              ? {}
              : { chatReference: { projectId: source.projectId ?? null } }),
          }
        : artifact;
      return { artifact: summary, threadId };
    })
    .sort((a, b) => {
      return (
        b.artifact.createdAt.localeCompare(a.artifact.createdAt) ||
        b.artifact.id.localeCompare(a.artifact.id)
      );
    });
});

export function localArtifactPage(
  rows: readonly { artifact: ArtifactSummary; threadId: string | null }[],
  query: ArtifactCatalogListClientQuery,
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
  const end = offset + Number(query.limit ?? 60);
  return {
    artifacts: matches.slice(offset, end).map((row) => {
      return row.artifact;
    }),
    nextCursor: end < matches.length ? String(end) : null,
  };
}
