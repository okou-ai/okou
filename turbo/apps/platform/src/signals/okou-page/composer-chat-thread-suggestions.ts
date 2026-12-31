import { agentNames, agentSearchText, localAgents$ } from "../agent-catalog.ts";
import type { EventDrivenChatThread } from "@okouai/core/chat-thread-event-replay";
import type { Project } from "@okouai/api-contracts/validators/projects";
import { localArtifacts$ } from "../artifacts-page/owned-artifacts.ts";
import { artifactMentionRanking$ } from "../external/feature-switch.ts";
import { remoteDeviceDirectory$ } from "../remote-devices.ts";
import { projects$ } from "../projects/projects.ts";
import { computed, type Computed } from "ccstate";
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

export function createArtifactSuggestions(
  range$: Computed<ChatThreadSuggestionRange | null>,
  activeProject$: Computed<Project | null>,
  threadId: string | undefined,
) {
  // Keep the order stable across keystrokes within the same chat and project.
  const candidates$ = computed(async (get) => {
    const local = await get(localArtifacts$);
    const ranked = get(artifactMentionRanking$);
    const projectId = ranked ? get(activeProject$)?.id : undefined;
    const candidates = local.flatMap(({ artifact }) => {
      const { id, title, sourceChatThread, category, updatedAt } = artifact;
      if (!sourceChatThread || artifact.kind === "shared-thread") {
        return [];
      }
      if (
        ranked &&
        category !== "presentation" &&
        category !== "website" &&
        category !== "document" &&
        category !== "spreadsheet"
      ) {
        return [];
      }
      const scope =
        sourceChatThread.id === threadId
          ? 0
          : projectId && artifact.chatReference?.projectId === projectId
            ? 1
            : 2;
      return [{ id, title, sourceChatThread, scope, updatedAt }];
    });
    if (ranked) {
      candidates.sort((a, b) => {
        return a.scope - b.scope || b.updatedAt.localeCompare(a.updatedAt);
      });
    }
    return candidates;
  });

  return computed(async (get): Promise<ComposerChatThreadSuggestion[]> => {
    const keyword = get(range$)?.query.trim() ?? null;
    if (keyword === null || keyword.length > 500) {
      return [];
    }
    const candidates = await get(candidates$);
    return rankMentionMatches(candidates, keyword, SUGGESTIONS_PER_SOURCE).map(
      ({ id, title, sourceChatThread }) => {
        return { kind: "artifact", id, title, sourceChatThread };
      },
    );
  });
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
