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
import { artifactCache } from "../external/artifact-idb.ts";
import { waitAblyInvalidationLoopUntil$ } from "../realtime.ts";
import {
  onDomEventFn,
  resetSignal,
  detach,
  Reason,
  throttleCommand,
} from "../utils.ts";

interface Owner {
  key: string;
  scope: { userId: string; orgId: string };
  cache: ReturnType<typeof artifactCache>;
  signal: AbortSignal;
  directory?: ArtifactDirectory;
}
const current$ = state<Owner | null>(null);
const resetDirectory$ = resetSignal();
const opening$ = state<{
  member: Promise<boolean>;
  parent: AbortSignal;
  read: Promise<void>;
} | null>(null);
const initialRead$ = state<Promise<void> | null>(null);
const artifactOwner$ = computed((get) => {
  const current = get(current$);
  return current?.key === get(authenticatedSessionKey$) ? current : null;
});
const refreshArtifactDirectory$ = command(
  async ({ get, set }, key: string, signal: AbortSignal) => {
    const owner = get(artifactOwner$);
    if (!owner || owner.key !== key) {
      return;
    }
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

// An invalidation during the first snapshot must not cancel readers waiting
// on it. Collapse changes during a sync into a single follow-up delta.
const syncDirectory$ = throttleCommand(refreshArtifactDirectory$, 0, (key) => {
  return key;
});

export const reconcileDirectory$ = command(({ get, set }) => {
  const owner = get(artifactOwner$);
  if (!owner) {
    return;
  }
  const read = set(syncDirectory$, owner.key, owner.signal);
  if (!owner.directory) {
    set(initialRead$, read);
  }
  detach(read, Reason.Daemon, "refresh artifact directory");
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
  try {
    const stored = await cache.read();
    signal.throwIfAborted();
    if (key !== get(authenticatedSessionKey$)) {
      return;
    }
    set(current$, { scope, key, cache, signal, directory: stored });
  } finally {
    if (get(current$)?.cache !== cache) {
      await cache.close();
    }
  }
  set(reconcileDirectory$);
});

export const runArtifactDirectory$ = command(
  async ({ get, set }, member: Promise<boolean>, parent: AbortSignal) => {
    const authenticated = await member;
    parent.throwIfAborted();
    if (!authenticated) {
      return;
    }
    const signal = set(resetDirectory$, parent);
    set(current$, null);
    set(initialRead$, null);
    const opening = set(openDirectory$, signal);
    set(opening$, { member, parent, read: opening });
    await opening;
    signal.throwIfAborted();
    if (!get(artifactOwner$)) {
      return;
    }
    // Reconcile also covers online and visibility changes before Ably attaches.
    await set(
      waitAblyInvalidationLoopUntil$,
      {
        scope: "member",
        topic: artifactChangedTopic,
        invalidations: [reconcileDirectory$],
        reconcile: true,
      },
      signal,
    );
  },
);

// A failed IndexedDB read never installed an owner for reconciliation.
export const retryDirectory$ = command(async ({ get, set }) => {
  if (get(artifactOwner$)) {
    set(reconcileDirectory$);
    return;
  }
  const opening = get(opening$);
  if (opening && !opening.parent.aborted) {
    await set(runArtifactDirectory$, opening.member, opening.parent);
  }
});

export const localArtifacts$ = computed(async (get) => {
  if (!get(artifactOwner$)?.directory) {
    await get(opening$)?.read;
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
