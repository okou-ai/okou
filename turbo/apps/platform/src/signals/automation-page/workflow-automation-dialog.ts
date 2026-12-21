import { command, computed, state } from "ccstate";
import { CREATE_WORKFLOW_WITH_CHAT_PROMPT } from "../chat-page/workflow-prompt-action.ts";
import { ROUTES } from "../route-paths.ts";
import { detachedNavigateTo$ } from "../route.ts";

const internalCreateWorkflowDialogOpen$ = state(false);

export const createWorkflowDialogOpen$ = computed((get) => {
  return get(internalCreateWorkflowDialogOpen$);
});

export const setCreateWorkflowDialogOpen$ = command(
  ({ set }, open: boolean) => {
    set(internalCreateWorkflowDialogOpen$, open);
  },
);

export const startCreateWorkflowWithChat$ = command(({ set }) => {
  set(internalCreateWorkflowDialogOpen$, false);
  set(detachedNavigateTo$, ROUTES.home, {
    searchParams: new URLSearchParams({
      prompt: CREATE_WORKFLOW_WITH_CHAT_PROMPT,
    }),
  });
});
