import { command, computed, state } from "ccstate";
import { clerkResourceVersion$ } from "../auth.ts";
import { setupRecentWorkflowSync$ } from "./recent-workflows.ts";
import { accountRequests$ } from "../external/account-reads.ts";
import { workflowReloadVersion$ } from "../workflows-page/workflow-reload.ts";

export const composerWorkflows$ = computed((get) => {
  get(workflowReloadVersion$);
  return get(accountRequests$).workflows(() => {
    get(clerkResourceVersion$);
  });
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
