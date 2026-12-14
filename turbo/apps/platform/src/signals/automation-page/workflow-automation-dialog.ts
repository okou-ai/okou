import { command, computed, state } from "ccstate";

const internalCreateWorkflowDialogOpen$ = state(false);

export const createWorkflowDialogOpen$ = computed((get) => {
  return get(internalCreateWorkflowDialogOpen$);
});

export const setCreateWorkflowDialogOpen$ = command(
  ({ set }, open: boolean) => {
    set(internalCreateWorkflowDialogOpen$, open);
  },
);
