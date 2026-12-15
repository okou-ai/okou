import { computersEnabled$ } from "../computers.ts";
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
  readonly scopeKey?: string;
  readonly files?: readonly ComposerChatThreadSuggestion[];
  readonly artifacts?: readonly ComposerChatThreadSuggestion[];
  readonly chatThreads: readonly ComposerChatThreadSuggestion[];
  /** The query's Project artifacts are still to be searched for. */
  readonly artifactsPending?: boolean;
}

function* titledChatThreads(
  threads: Iterable<{ readonly id: string; readonly title?: string | null }>,
): Generator<ComposerChatThreadSuggestion> {
  for (const thread of threads) {
    if (thread.title) {
      yield { id: thread.id, title: thread.title };
    }
  }
}

// Directory failures must not take project or chat mentions down with them.
export function createComputerSuggestions(
  range$: Computed<ChatThreadSuggestionRange | null>,
) {
  return computed(async (get): Promise<ComposerChatThreadSuggestion[]> => {
    const range = get(range$);
    if (!range || !(await get(computersEnabled$))) {
      return [];
    }
    const computers = (await get(remoteDeviceDirectory$))
      .filter((device) => {
        return (
          !device.sharedWithMe &&
          device.connections.some((connection) => {
            return connection.kind === "desktop";
          })
        );
      })
      .map((device): ComposerChatThreadSuggestion => {
        return {
          kind: "remote_device",
          id: device.id,
          title: device.displayName,
        };
      });
    return rankMentionMatches(computers, range.query, SUGGESTIONS_PER_SOURCE);
  });
}

export function mergeMentionSuggestions(
  result: ComposerChatThreadSuggestionResult,
  computers: readonly ComposerChatThreadSuggestion[],
) {
  const matches = rankMentionMatches(
    [...result.chatThreads, ...computers, ...(result.artifacts ?? [])],
    result.query ?? "",
    MAX_MENTION_SUGGESTIONS,
  );
  return [...(result.files ?? []), ...matches].slice(
    0,
    MAX_MENTION_SUGGESTIONS,
  );
}

/** The best project and chat matches, each source ranked on its own. */
export function createComposerChatThreadSuggestions(
  activeRange$: Computed<ChatThreadSuggestionRange | null>,
): Computed<Promise<ComposerChatThreadSuggestionResult>> {
  return computed((get): Promise<ComposerChatThreadSuggestionResult> => {
    const range = get(activeRange$);
    if (!range) {
      return Promise.resolve({ query: null, chatThreads: [] });
    }

    const projects = get(projects$).map((p): ComposerChatThreadSuggestion => {
      return { id: p.id, title: p.name, project: true };
    });
    const chatThreads = [
      ...rankMentionMatches(projects, range.query, SUGGESTIONS_PER_SOURCE),
      ...rankMentionMatches(
        titledChatThreads(get(eventDrivenChatThreads$)),
        range.query,
        SUGGESTIONS_PER_SOURCE,
      ),
    ];

    return Promise.resolve({ query: range.query, chatThreads });
  });
}
