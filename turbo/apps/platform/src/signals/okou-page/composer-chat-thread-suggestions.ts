import { agentNames, agentSearchText, localAgents$ } from "../agent-catalog.ts";
import type { EventDrivenChatThread } from "@okouai/core/chat-thread-event-replay";
import { localArtifacts$ } from "../artifacts-page/owned-artifacts.ts";
import { remoteDeviceDirectory$ } from "../remote-devices.ts";
import { artifactMentionCandidatesContract } from "@okouai/api-contracts/client/artifact-mention-candidates";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { projects$ } from "../projects/projects.ts";
import { command, computed, state, type Computed } from "ccstate";
import { debounceCommand } from "../utils.ts";
import { eventDrivenChatThreads$ } from "../chat-page/chat-thread-event-sourcing.ts";
import {
  SUGGESTIONS_PER_SOURCE,
  MAX_MENTION_SUGGESTIONS,
  rankMentionMatches,
  type ChatThreadSuggestionRange,
  type ComposerChatThreadSuggestion,
} from "./chat-thread-suggestion-domain.ts";

export interface ComposerChatThreadSuggestionResult {
  readonly query: string | null;
  readonly files?: readonly ComposerChatThreadSuggestion[];
  readonly agents?: readonly ComposerChatThreadSuggestion[];
  readonly chatThreads: readonly ComposerChatThreadSuggestion[];
}

function* titledChatThreads(threads: Iterable<EventDrivenChatThread>) {
  for (const { id, title, projectId } of threads) {
    if (title) {
      yield { id, title, projectId };
    }
  }
}

export function createArtifactSuggestions() {
  const keyword$ = state<string | null>(null);
  const settledKeyword$ = state<string | null>(null);
  const settle$ = debounceCommand(
    command(({ get, set }, keyword: string, signal: AbortSignal) => {
      signal.throwIfAborted();
      if (get(keyword$) === keyword) {
        set(settledKeyword$, keyword);
      }
    }),
    180,
  );
  const onRangeChange$ = command(
    async (
      { get, set },
      range: ChatThreadSuggestionRange | null,
      signal: AbortSignal,
    ) => {
      const keyword = range?.query.trim() ?? null;
      if (get(keyword$) === keyword) {
        return;
      }
      set(keyword$, keyword);
      set(settledKeyword$, null);
      if (keyword !== null) {
        await set(settle$, keyword, signal);
      }
    },
  );

  const rows$ = computed(
    async (get): Promise<ComposerChatThreadSuggestion[] | null> => {
      const keyword = get(keyword$);
      if (keyword === null || keyword.length > 500) {
        return [];
      }
      const local = await get(localArtifacts$);
      if (local) {
        const term = keyword.trim().toLowerCase();
        return local
          .flatMap(({ artifact }) => {
            if (
              !artifact.sourceChatThread ||
              artifact.kind === "shared-thread" ||
              !artifact.title.toLowerCase().includes(term)
            ) {
              return [];
            }
            return [
              {
                kind: "artifact" as const,
                id: artifact.id,
                title: artifact.title,
                sourceChatThread: artifact.sourceChatThread,
              },
            ];
          })
          .sort((a, b) => {
            return (
              Number(b.title.toLowerCase().startsWith(term)) -
              Number(a.title.toLowerCase().startsWith(term))
            );
          })
          .slice(0, SUGGESTIONS_PER_SOURCE);
      }
      // Hide older rows immediately while the new keyword settles.
      if (get(settledKeyword$) !== keyword) {
        return null;
      }
      const client = get(apiClient$)(artifactMentionCandidatesContract);
      const { body } = await accept(
        client.search({
          query: { keyword },
          fetchOptions: { cache: "no-store" },
        }),
        [200],
      );
      return body.artifacts.map((artifact) => {
        return { kind: "artifact", ...artifact };
      });
    },
  );
  return { onRangeChange$, rows$ };
}

// Index once per catalog update. No catalog read for an inactive @ range.
export const agentReferences$ = computed((get) => {
  return new Map(
    get(localAgents$)
      .filter((row) => {
        return !row.renewing;
      })
      .map((row) => {
        return [
          row.key,
          {
            kind: "local_agent" as const,
            id: row.key,
            title: row.name,
            connectionId: row.host,
            instanceId: row.instanceId,
            computer: row.computer,
            provider: agentNames[row.agent],
            searchText: agentSearchText(row),
          },
        ];
      }),
  );
});

export function createLocalAgentSuggestions(
  range$: Computed<ChatThreadSuggestionRange | null>,
) {
  return computed((get) => {
    const range = get(range$);
    if (!range) {
      return [];
    }
    const agents = get(agentReferences$).values();
    return rankMentionMatches(agents, range.query, SUGGESTIONS_PER_SOURCE);
  });
}

// Device discovery runs independently of chat and artifact suggestions.
export function createComputerSuggestions(
  range$: Computed<ChatThreadSuggestionRange | null>,
) {
  return computed(async (get): Promise<ComposerChatThreadSuggestion[]> => {
    const range = get(range$);
    if (!range) {
      return [];
    }
    const computers = (await get(remoteDeviceDirectory$))
      .filter((device) => {
        return device.connections.length > 0;
      })
      .map((device): ComposerChatThreadSuggestion => {
        return {
          kind: "remote_device",
          id: device.id,
          title: device.displayName,
          deviceKind: device.connections[0]?.kind,
        };
      });
    return rankMentionMatches(computers, range.query, SUGGESTIONS_PER_SOURCE);
  });
}

export function mergeMentionSuggestions(
  result: ComposerChatThreadSuggestionResult,
  computers: readonly ComposerChatThreadSuggestion[],
  artifacts: readonly ComposerChatThreadSuggestion[],
) {
  // Reserve the existing slots for other sources when agents also match.
  const agents = result.agents ?? [];
  const limit = MAX_MENTION_SUGGESTIONS + agents.length;
  const matches = rankMentionMatches(
    [...agents, ...result.chatThreads, ...computers, ...artifacts],
    result.query ?? "",
    limit,
  );
  return [...(result.files ?? []), ...matches].slice(0, limit);
}

/** Project names only disambiguate chats that have the same title. */
export function createComposerChatThreadSuggestions(
  activeRange$: Computed<ChatThreadSuggestionRange | null>,
): Computed<ComposerChatThreadSuggestionResult> {
  return computed((get): ComposerChatThreadSuggestionResult => {
    const range = get(activeRange$);
    if (!range) {
      return { query: null, chatThreads: [] };
    }

    const projects = get(projects$);
    const chats = rankMentionMatches(
      titledChatThreads(get(eventDrivenChatThreads$)),
      range.query,
      SUGGESTIONS_PER_SOURCE,
    );
    const chatThreads = chats.map(({ id, title, projectId }) => {
      const sourceProject = projectId
        ? projects.find((p) => {
            return p.id === projectId;
          })
        : undefined;
      return { id, title, sourceProject };
    });

    return { query: range.query, chatThreads };
  });
}
