import type { Project } from "@okouai/api-contracts/validators/projects";
import { command, computed, state, type Computed } from "ccstate";
import { searchNodeWorkspaceFiles$ } from "../node-tunnel-transport.ts";
import { debounceCommand, resetSignal } from "../utils.ts";
import type {
  ChatThreadSuggestionRange,
  ComposerChatThreadSuggestion,
} from "./chat-thread-suggestion-domain.ts";

const WORKSPACE_FILE_SEARCH_LIMIT = 8;

export function createComposerWorkspaceFileSuggestions(
  localProject$: Computed<Project | null>,
) {
  const result$ = state<readonly ComposerChatThreadSuggestion[]>([]);
  const resetQuery$ = resetSignal();

  const executeSearch$ = command(
    async (
      { set },
      params: {
        readonly deviceId: string;
        readonly projectId: string;
        readonly projectPath: string;
        readonly query: string;
      },
      signal: AbortSignal,
    ): Promise<void> => {
      const tunneled = await set(
        searchNodeWorkspaceFiles$,
        {
          deviceId: params.deviceId,
          workspacePath: params.projectPath,
          query: params.query,
          limit: WORKSPACE_FILE_SEARCH_LIMIT,
        },
        signal,
      );
      signal.throwIfAborted();
      const response = tunneled.kind === "ok" ? tunneled.value : null;
      if (!response) {
        set(result$, []);
        return;
      }
      set(
        result$,
        response.items.map((item) => {
          return {
            kind: "workspace_file" as const,
            id: `${params.projectId}:${item.path}`,
            title: item.path,
            workspaceId: params.projectId,
            path: item.path,
            entryKind: item.kind,
          };
        }),
      );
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
        set(result$, []);
        return;
      }
      const project = get(localProject$);
      if (!project?.deviceId || !project.path) {
        set(result$, []);
        return;
      }
      await set(
        searchAfterPause$,
        {
          deviceId: project.deviceId,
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
      return get(result$);
    }),
    onRangeChange$,
  };
}
