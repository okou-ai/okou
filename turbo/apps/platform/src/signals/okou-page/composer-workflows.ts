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
const requestHistory$ = state<(() => Promise<void>) | undefined>(undefined);

export const setupComposerWorkflows$ = command(
  ({ get, set }, signal: AbortSignal) => {
    set(catalog.setup$, signal);
    const request = () => {
      return set(setupRecentWorkflowSync$, signal);
    };
    set(requestHistory$, () => {
      return request;
    });
    signal.addEventListener(
      "abort",
      () => {
        if (get(requestHistory$) === request) {
          set(requestHistory$, undefined);
        }
      },
      { once: true },
    );
  },
);

export const syncComposerWorkflowHistory$ = command(({ get }) => {
  return get(requestHistory$)?.();
});
