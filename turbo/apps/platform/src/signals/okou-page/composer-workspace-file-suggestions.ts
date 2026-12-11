import type { Project } from "@okouai/api-contracts/validators/projects";
import { command, computed, state, type Computed } from "ccstate";
import { searchLocalWorkspaceFiles$ } from "../desktop-local-transport.ts";
import { searchNodeWorkspaceFiles$ } from "../node-tunnel-transport.ts";
import { debounceCommand, resetSignal } from "../utils.ts";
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
  localProject$: Computed<Project | null>,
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
        readonly projectId: string;
        readonly projectPath: string;
        readonly query: string;
      },
      signal: AbortSignal,
    ): Promise<void> => {
      const tunneled = await set(
        searchNodeWorkspaceFiles$,
        {
          connectionId: params.connectionId,
          workspacePath: params.projectPath,
          query: params.query,
          limit: WORKSPACE_FILE_SEARCH_LIMIT,
        },
        signal,
      );
      signal.throwIfAborted();
      // N2: remove. A connection that cannot use the tunnel only supports
      // same-machine search through the Desktop loopback server. Surface and
      // gates are on the `unsupported` outcome in node-tunnel-transport.ts.
      const response =
        tunneled.kind === "ok"
          ? tunneled.value
          : tunneled.kind === "unsupported"
            ? await set(
                searchLocalWorkspaceFiles$,
                {
                  connectionId: params.connectionId,
                  workspaceId: params.projectId,
                  query: params.query,
                  limit: WORKSPACE_FILE_SEARCH_LIMIT,
                },
                signal,
              )
            : null;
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
            id: `${params.projectId}:${item.path}`,
            title: item.path,
            workspaceId: params.projectId,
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
      if (!range) {
        set(result$, { query: null, rows: [] });
        return;
      }
      const project = get(localProject$);
      if (!project?.connectionId || !project.path) {
        set(result$, { query: null, rows: [] });
        return;
      }
      await set(
        searchAfterPause$,
        {
          connectionId: project.connectionId,
          projectId: project.id,
          projectPath: project.path,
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
