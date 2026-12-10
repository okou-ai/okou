import type { ChatThreadWorkspace } from "@okouai/api-contracts/contracts/chat-threads";
import { command, computed, state, type Computed } from "ccstate";
import { searchLocalWorkspaceFiles$ } from "../desktop-local-transport.ts";
import { debounceCommand, resetSignal } from "../utils.ts";
import { resolveWorkspaceByBinding, workspaces$ } from "../workspaces.ts";
import type {
  ChatThreadSuggestionRange,
  ComposerChatThreadSuggestion,
} from "./chat-thread-suggestion-domain.ts";

const WORKSPACE_FILE_SEARCH_LIMIT = 8;

interface WorkspaceFileSuggestionsState {
  readonly query: string | null;
  readonly rows: readonly ComposerChatThreadSuggestion[];
}

export function createComposerWorkspaceFileSuggestions(
  workspace$: Computed<ChatThreadWorkspace | null> | undefined,
) {
  const result$ = state<WorkspaceFileSuggestionsState>({
    query: null,
    rows: [],
  });
  const resetQuery$ = resetSignal();

  const executeSearch$ = command(
    async (
      { set },
      params: {
        readonly connectionId: string;
        readonly workspaceId: string;
        readonly query: string;
      },
      signal: AbortSignal,
    ): Promise<void> => {
      const response = await set(
        searchLocalWorkspaceFiles$,
        {
          connectionId: params.connectionId,
          workspaceId: params.workspaceId,
          query: params.query,
          limit: WORKSPACE_FILE_SEARCH_LIMIT,
        },
        signal,
      );
      signal.throwIfAborted();
      if (!response) {
        set(result$, { query: params.query, rows: [] });
        return;
      }
      set(result$, {
        query: params.query,
        rows: response.items.map((item) => {
          return {
            kind: "workspace_file" as const,
            id: `${params.workspaceId}:${item.path}`,
            title: item.path,
            workspaceId: params.workspaceId,
            path: item.path,
            entryKind: item.kind,
          };
        }),
      });
    },
  );

  const searchAfterPause$ = debounceCommand(executeSearch$, 50);

  const onRangeChange$ = command(
    async (
      { get, set },
      range: ChatThreadSuggestionRange | null,
      signal: AbortSignal,
    ): Promise<void> => {
      const querySignal = set(resetQuery$, signal);
      if (!range || !workspace$) {
        set(result$, { query: null, rows: [] });
        return;
      }
      const binding = get(workspace$);
      if (!binding) {
        set(result$, { query: null, rows: [] });
        return;
      }
      const allWorkspaces = await get(workspaces$);
      signal.throwIfAborted();
      querySignal.throwIfAborted();
      const matched = resolveWorkspaceByBinding(allWorkspaces, binding);
      if (!matched) {
        set(result$, { query: range.query, rows: [] });
        return;
      }
      await set(
        searchAfterPause$,
        {
          connectionId: matched.connectionId,
          workspaceId: matched.id,
          query: range.query,
        },
        querySignal,
      );
    },
  );

  return {
    rows$: computed((get): readonly ComposerChatThreadSuggestion[] => {
      return get(result$).rows;
    }),
    onRangeChange$,
  };
}
