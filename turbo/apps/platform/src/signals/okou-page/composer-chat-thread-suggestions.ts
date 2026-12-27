import type { EventDrivenChatThread } from "@okouai/core/chat-thread-event-replay";
import { remoteDeviceDirectory$ } from "../remote-devices.ts";
import { artifactMentionCandidatesContract } from "@okouai/api-contracts/client/artifact-mention-candidates";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { projects$ } from "../projects/projects.ts";
import { computed, type Computed, type State } from "ccstate";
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
  settledKeyword$: State<string | null>,
) {
  const keyword$ = computed((get) => {
    return get(range$)?.query.trim() ?? null;
  });
  return computed(
    async (get): Promise<ComposerChatThreadSuggestion[] | null> => {
      const keyword = get(keyword$);
      if (keyword === null || keyword.length > 500) {
        return [];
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
  const matches = rankMentionMatches(
    [...result.chatThreads, ...computers, ...artifacts],
    result.query ?? "",
    MAX_MENTION_SUGGESTIONS,
  );
  return [...(result.files ?? []), ...matches].slice(
    0,
    MAX_MENTION_SUGGESTIONS,
  );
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
