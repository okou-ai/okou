import { workflowsCollectionContract } from "@okouai/api-contracts/client/workflows";
import { command, state } from "ccstate";
import { setupRecentWorkflowSync$ } from "./recent-workflows.ts";
import { createSessionRead } from "../external/account-reads.ts";
import { workflowReloadVersion$ } from "../workflows-page/workflow-reload.ts";

const catalog = createSessionRead((client, signal) => {
  return client(workflowsCollectionContract).composer({
    query: {},
    fetchOptions: { signal },
  });
}, workflowReloadVersion$);

export const composerWorkflows$ = catalog.data$;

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
    set(catalog.setup$, signal);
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
