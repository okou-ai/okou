import { workflowsCollectionContract } from "@okouai/api-contracts/client/workflows";
import { createSessionRead } from "../external/account-reads.ts";
import { workflowReloadVersion$ } from "../workflows-page/workflow-reload.ts";

export const { data$: composerWorkflows$, setup$: setupComposerWorkflows$ } =
  createSessionRead((client, signal) => {
    return client(workflowsCollectionContract).composer({
      query: {},
      fetchOptions: { signal },
    });
  }, workflowReloadVersion$);
