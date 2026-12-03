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
  return state<readonly ProjectArtifactCandidateEntry[]>([]);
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

/** Retain a bounded directory per visited Project, not a second response cache. */
export const retainProjectArtifactCandidates$ = command(
  (
    { get, set },
    scope: { readonly projectId: string; readonly threadId: string },
    signal: AbortSignal,
  ): {
    readonly entry: ProjectArtifactCandidateEntry;
    readonly reused: boolean;
  } => {
    signal.throwIfAborted();
    const entries$ = get(candidateIndex$);
    const entries = get(entries$);
    const existing = entries.find((entry) => {
      return entry.projectId === scope.projectId;
    });
    if (existing) {
      if (entries.at(-1) !== existing) {
        set(entries$, [
          ...entries.filter((entry) => {
            return entry !== existing;
          }),
          existing,
        ]);
      }
      return { entry: existing, reused: true };
    }
    const entry = createProjectArtifactEntry(
      scope.projectId,
      scope.threadId,
      signal,
    );
    set(entry.initialize$);
    const next = [...entries, entry];
    for (const evicted of next.slice(
      0,
      Math.max(0, next.length - MAX_CACHED_PROJECTS),
    )) {
      set(evicted.cancel$);
    }
    set(entries$, next.slice(-MAX_CACHED_PROJECTS));
    return { entry, reused: false };
  },
);

export const invalidateProjectArtifactCandidates$ = command(
  ({ get, set }, threadId?: string) => {
    const projectId = threadId
      ? get(canonicalProjectChatThreads$).find((thread) => {
          return thread.id === threadId;
        })?.projectId
      : undefined;
    if (threadId && !projectId) {
      return;
    }
    for (const entry of get(get(candidateIndex$))) {
      if (projectId === undefined || entry.projectId === projectId) {
        set(entry.invalidate$);
      }
    }
  },
);
