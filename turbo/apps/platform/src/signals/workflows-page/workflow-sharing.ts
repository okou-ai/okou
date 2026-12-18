import { workflowVisibilityContract } from "@okouai/api-contracts/client/workflows";
import type { WorkflowAccessUpdate } from "@okouai/api-contracts/contracts/workflows";
import { command, computed } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import {
  currentWorkflowDetail$,
  reloadWorkflows$,
  setWorkflowDemoteConfirmOpen$,
} from "./workflows-signals.ts";
import { workflowReloadVersion$ } from "./workflow-reload.ts";

export const currentWorkflowAccess$ = computed(async (get) => {
  get(workflowReloadVersion$);
  const detail = await get(currentWorkflowDetail$);
  if (!detail || detail.official) {
    return null;
  }
  const client = get(apiClient$)(workflowVisibilityContract);
  const result = await accept(
    client.getAccess({ params: { workflowId: detail.id } }),
    [200],
    undefined,
    { showErrorToast: false },
  );
  return { workflowId: detail.id, ...result.body };
});

export const changeWorkflowAccess$ = command(
  async (
    { get, set },
    input: {
      readonly workflowId: string;
      readonly access: WorkflowAccessUpdate;
    },
    signal: AbortSignal,
  ) => {
    const client = get(apiClient$)(workflowVisibilityContract);
    await accept(
      client.updateAccess({
        params: { workflowId: input.workflowId },
        body: input.access,
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    set(reloadWorkflows$);
    await get(currentWorkflowAccess$);
    signal.throwIfAborted();
  },
);

export const confirmWorkflowPrivateAccess$ = command(
  async ({ set }, workflowId: string, signal: AbortSignal) => {
    signal.throwIfAborted();
    await set(
      changeWorkflowAccess$,
      {
        workflowId,
        access: { visibility: "private", organizationRole: "viewer" },
      },
      signal,
    );
    signal.throwIfAborted();
    set(setWorkflowDemoteConfirmOpen$, false);
  },
);
