import { workflowsCollectionContract } from "@okouai/api-contracts/client/workflows";
import { sessionTokenExpired } from "../api-client-base.ts";
import { appApiClient$ } from "../api-client.ts";
import { command, computed, state } from "ccstate";
import { clerkResourceVersion$ } from "../auth.ts";
import { setupRecentWorkflowSync$ } from "./recent-workflows.ts";
import { accept } from "../../lib/accept.ts";
import { workflowReloadVersion$ } from "../workflows-page/workflow-reload.ts";

export const composerWorkflows$ = computed(async (get) => {
  get(workflowReloadVersion$);
  const result = await accept(
    get(appApiClient$)(workflowsCollectionContract).composer({ query: {} }),
    [200],
    undefined,
    {
      onUnauthorized(response) {
        if (sessionTokenExpired(response)) {
          get(clerkResourceVersion$);
        }
      },
    },
  );
  return result.body;
});

// Install one lazy history request per application store. An editor may ask
// for it but unmounting that editor must not cancel a sibling's pending read.
function createHistoryRequest(signal: AbortSignal) {
  return command(({ set }) => {
    return set(setupRecentWorkflowSync$, signal);
  });
}

const historyRequest$ = state<ReturnType<typeof createHistoryRequest> | null>(
  null,
);

export const setupComposerWorkflows$ = command(
  ({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(historyRequest$, createHistoryRequest(signal));
  },
);

export const syncComposerWorkflowHistory$ = command(({ get, set }) => {
  const request$ = get(historyRequest$);
  if (!request$) {
    throw new Error("Workflow history requires application setup");
  }
  return set(request$);
});
