import { command, computed, state, type Command, type Computed } from "ccstate";
import { artifactMentionCandidatesContract } from "@okouai/api-contracts/client/artifact-mention-candidates";
import type { ArtifactMentionCandidatesResponse } from "@okouai/api-contracts/contracts/artifact-mention-candidates";
import { accept } from "../../lib/accept.ts";
import { apiClient$, type ApiClientFactory } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { canonicalProjectChatThreads$ } from "../chat-page/chat-thread-event-sourcing.ts";
import { rootVersion$ } from "../root-signal.ts";

const MAX_CACHED_PROJECTS = 10;
const CANDIDATE_PAGE_SIZE = 100;

export type CandidateResult =
  | {
      readonly status: "available";
      readonly data: ArtifactMentionCandidatesResponse;
    }
  | { readonly status: "scope_changed" };

export interface ProjectArtifactCandidateEntry {
  readonly projectId: string;
  readonly candidates$: Computed<Promise<CandidateResult>>;
  readonly search$: Computed<
    Promise<{ readonly keyword: string; readonly result: CandidateResult }>
  >;
  readonly keyword$: Computed<string>;
  readonly setKeyword$: Command<void, [string]>;
  readonly invalidate$: Command<void, []>;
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
      if (next.length > MAX_CACHED_PROJECTS) {
        next.shift();
      }
      set(entries$, next);
    }),
  };
});

async function readCandidates(
  client: ApiClientFactory,
  projectId: string,
  threadId: string,
  keyword?: string,
): Promise<CandidateResult> {
  const response = await accept(
    client(artifactMentionCandidatesContract).list({
      params: { id: threadId },
      query: { limit: CANDIDATE_PAGE_SIZE, ...(keyword ? { keyword } : {}) },
    }),
    [200],
  );

  return response.body.projectId === projectId
    ? { status: "available", data: response.body }
    : { status: "scope_changed" };
}
function createProjectArtifactEntry(
  projectId: string,
  initialThreadId: string,
) {
  const keyword$ = state("");
  const revision$ = state(0);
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
    get(revision$);
    return await readCandidates(get(apiClient$), projectId, anchor);
  });
  const search$ = computed(async (get) => {
    const keyword = get(keyword$);
    get(membership$);
    const anchor = get(anchor$);
    if (!anchor || !keyword) {
      return { keyword, result: await get(candidates$) };
    }
    get(revision$);
    return {
      keyword,
      result: await readCandidates(get(apiClient$), projectId, anchor, keyword),
    };
  });
  return {
    projectId,
    candidates$,
    search$,
    keyword$: computed((get) => {
      return get(keyword$);
    }),
    setKeyword$: command(({ set }, keyword: string) => {
      set(keyword$, keyword);
    }),
    invalidate$: command(({ set }) => {
      set(revision$, (n) => {
        return n + 1;
      });
    }),
  };
}

interface CandidateScope {
  readonly projectId: string;
  readonly threadId: string;
}

/** Retain a bounded directory per visited Project, not a second response cache. */
export const retainProjectArtifactCandidates$ = command(
  (
    { get, set },
    scope: CandidateScope,
  ): {
    readonly entry: ProjectArtifactCandidateEntry;
    readonly reused: boolean;
  } => {
    const index = get(candidateIndex$);
    const existing = get(index.entries$).find((entry) => {
      return entry.projectId === scope.projectId;
    });
    const entry =
      existing ?? createProjectArtifactEntry(scope.projectId, scope.threadId);
    set(index.retain$, entry);
    return { entry, reused: existing !== undefined };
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
