import { command, computed, state } from "ccstate";
import { resetSignal } from "../utils.ts";
import { reloadWorkflowData$ } from "../workflows-page/workflow-reload.ts";
import {
  createSkillImportSignals,
  skillImportOwner$,
  type SkillImportProvider,
} from "./skill-import.ts";

export const skillImportDialog = createSkillImportSignals();
const resetDialog$ = resetSignal();
const open$ = state(false);
const promptShown$ = state(false);
const selection$ = state<{
  owner: ReturnType<typeof skillImportOwner$.read>;
  provider: SkillImportProvider;
} | null>(null);
export const skillImportDialogOpen$ = computed((get) => {
  return get(open$) && get(selection$)?.owner === get(skillImportOwner$);
});
export const skillImportDialogProvider$ = computed((get) => {
  const selection = get(selection$);
  return selection?.owner === get(skillImportOwner$)
    ? selection.provider
    : "claudeCode";
});
export const skillImportPromptShown$ = computed((get) => {
  return get(promptShown$);
});
export const setSkillImportPromptShown$ = command(({ set }, shown: boolean) => {
  set(promptShown$, shown);
});

const startDialog$ = command(
  ({ get, set }, provider: SkillImportProvider, parent: AbortSignal) => {
    parent.throwIfAborted();
    const signal = set(resetDialog$, parent);
    set(selection$, { owner: get(skillImportOwner$), provider });
    set(open$, true);
    signal.addEventListener(
      "abort",
      () => {
        set(open$, false);
      },
      { once: true },
    );
    return set(skillImportDialog.start$, provider, undefined, signal);
  },
);
export const openSkillImportDialog$ = command(
  ({ get, set }, signal: AbortSignal) => {
    set(promptShown$, false);
    return set(startDialog$, get(skillImportDialogProvider$), signal);
  },
);
export const closeSkillImportDialog$ = command(({ set }) => {
  set(resetDialog$);
  set(reloadWorkflowData$);
});
export const selectSkillImportProvider$ = command(
  async ({ get, set }, provider: SkillImportProvider, signal: AbortSignal) => {
    if (
      get(skillImportDialogOpen$) &&
      get(skillImportDialogProvider$) !== provider
    ) {
      await set(startDialog$, provider, signal);
    }
  },
);
