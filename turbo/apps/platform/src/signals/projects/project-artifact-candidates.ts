import { command, computed, state, type Command, type Computed } from "ccstate";
import { artifactMentionCandidatesContract } from "@okouai/api-contracts/client/artifact-mention-candidates";
import type { ArtifactMentionCandidatesResponse } from "@okouai/api-contracts/contracts/artifact-mention-candidates";
import { accept } from "../../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { canonicalProjectChatThreads$ } from "../chat-page/chat-thread-event-sourcing.ts";
import { rootVersion$ } from "../root-signal.ts";
import { resetSignal } from "../utils.ts";

const MAX_CACHED_PROJECTS = 10;
const CANDIDATE_PAGE_SIZE = 100;

export type CandidateResult =
  | {
      readonly status: "available";
      readonly data: ArtifactMentionCandidatesResponse;
    }
  | { readonly status: "scope_changed" };

type CandidateLoader = (
  client: ApiClientFactory,
  threadId: string,
  keyword?: string,
) => Promise<CandidateResult>;

export interface ProjectArtifactCandidateEntry {
  readonly projectId: string;
  readonly candidates$: Computed<Promise<CandidateResult>>;
  readonly search$: Computed<
    Promise<{ readonly keyword: string; readonly result: CandidateResult }>
  >;
  readonly keyword$: Computed<string>;
  readonly setKeyword$: Command<void, [string]>;
  readonly invalidate$: Command<void, []>;
  readonly cancel$: Command<void, []>;
}

const candidateIndex$ = computed((get) => {
  get(authenticatedSessionKey$);
  get(rootVersion$);
  const entries$ = state<readonly ProjectArtifactCandidateEntry[]>([]);
  return {
    entries$: computed((get) => {
      return get(entries$);
    }),
    retain$: command(({ get, set }, entry: ProjectArtifactCandidateEntry) => {
      const entries = get(entries$);
      if (entries.at(-1) === entry) {
        return;
      }
      const next = entries.filter((candidate) => {
        return candidate !== entry;
      });
      next.push(entry);
      const evicted =
        next.length > MAX_CACHED_PROJECTS ? next.shift() : undefined;
      if (evicted) {
        set(evicted.cancel$);
      }
      set(entries$, next);
    }),
  };
});

function candidateLoader(
  projectId: string,
  signal: AbortSignal,
): CandidateLoader {
  return async (client, threadId, keyword) => {
    signal.throwIfAborted();
    const response = await accept(
      client(artifactMentionCandidatesContract).list({
        params: { id: threadId },
        query: { limit: CANDIDATE_PAGE_SIZE, ...(keyword ? { keyword } : {}) },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    return response.body.projectId === projectId
      ? { status: "available", data: response.body }
      : { status: "scope_changed" };
  };
}

function createProjectArtifactEntry(
  projectId: string,
  initialThreadId: string,
  parent: AbortSignal,
) {
  const keyword$ = state("");
  const baseLoader$ = state<CandidateLoader | null>(null);
  const searchLoader$ = state<CandidateLoader | null>(null);
  const resetBase$ = resetSignal();
  const resetSearch$ = resetSignal();
  const membership$ = computed((get) => {
    return get(canonicalProjectChatThreads$)
      .filter((thread) => {
        return thread.projectId === projectId;
      })
      .map((thread) => {
        return thread.id;
      })
      .sort()
      .join(",");
  });
  const anchor$ = computed((get): string | null => {
    const members = get(membership$).split(",").filter(Boolean);
    if (members.includes(initialThreadId)) {
      return initialThreadId;
    }
    if (members[0]) {
      return members[0];
    }
    // A routed Chat can precede the local event inventory during bootstrap.
    return get(canonicalProjectChatThreads$).some((thread) => {
      return thread.id === initialThreadId;
    })
      ? null
      : initialThreadId;
  });
  const candidates$ = computed(async (get): Promise<CandidateResult> => {
    get(membership$);
    const anchor = get(anchor$);
    if (!anchor) {
      return {
        status: "available",
        data: { projectId, artifacts: [], nextCursor: null },
      };
    }
    const load = get(baseLoader$);
    if (!load) {
      throw new Error("Project artifact request owner is not initialized");
    }
    return await load(get(apiClient$), anchor);
  });
  const search$ = computed(async (get) => {
    const keyword = get(keyword$);
    get(membership$);
    const anchor = get(anchor$);
    if (!anchor || !keyword) {
      return { keyword, result: await get(candidates$) };
    }
    const load = get(searchLoader$);
    if (!load) {
      throw new Error("Project artifact search owner is not initialized");
    }
    return { keyword, result: await load(get(apiClient$), anchor, keyword) };
  });
  const bindRequests$ = command(({ set }) => {
    const base = candidateLoader(projectId, set(resetBase$, parent));
    const search = candidateLoader(projectId, set(resetSearch$, parent));
    set(baseLoader$, () => {
      return base;
    });
    set(searchLoader$, () => {
      return search;
    });
  });
  return {
    projectId,
    candidates$,
    search$,
    keyword$: computed((get) => {
      return get(keyword$);
    }),
    initialize$: bindRequests$,
    setKeyword$: command(({ get, set }, keyword: string) => {
      if (get(keyword$) === keyword) {
        return;
      }
      const load = candidateLoader(projectId, set(resetSearch$, parent));
      set(searchLoader$, () => {
        return load;
      });
      set(keyword$, keyword);
    }),
    invalidate$: bindRequests$,
    cancel$: command(({ set }) => {
      set(resetBase$);
      set(resetSearch$);
    }),
  };
}

interface CandidateScope {
  readonly projectId: string;
  readonly threadId: string;
}

// The app owns the directory across editor mounts. Keep lookup lazy so that
// starting the Project event source never fetches a directory by itself.
function createDirectoryLookup(signal: AbortSignal) {
  return (
    entries: readonly ProjectArtifactCandidateEntry[],
    scope: CandidateScope,
  ) => {
    signal.throwIfAborted();
    const existing = entries.find((entry) => {
      return entry.projectId === scope.projectId;
    });
    if (existing) {
      return { entry: existing, reused: true } as const;
    }
    const entry = createProjectArtifactEntry(
      scope.projectId,
      scope.threadId,
      signal,
    );
    return { entry, reused: false } as const;
  };
}

const directoryLookup$ = state<ReturnType<typeof createDirectoryLookup> | null>(
  null,
);

export const setupProjectArtifactCandidates$ = command(
  ({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(directoryLookup$, () => {
      return createDirectoryLookup(signal);
    });
  },
);

/** Retain a bounded directory per visited Project, not a second response cache. */
export const retainProjectArtifactCandidates$ = command(
  (
    { get, set },
    scope: CandidateScope,
  ): {
    readonly entry: ProjectArtifactCandidateEntry;
    readonly reused: boolean;
  } => {
    const lookup = get(directoryLookup$);
    if (!lookup) {
      throw new Error("Project artifact candidates require project setup");
    }
    const index = get(candidateIndex$);
    const directory = lookup(get(index.entries$), scope);
    if (!directory.reused) {
      set(directory.entry.initialize$);
    }
    set(index.retain$, directory.entry);
    return directory;
  },
);

export const invalidateProjectArtifactCandidates$ = command(
  ({ get, set }, projectId: string) => {
    for (const entry of get(get(candidateIndex$).entries$)) {
      if (entry.projectId === projectId) {
        set(entry.invalidate$);
      }
    }
  },
);
