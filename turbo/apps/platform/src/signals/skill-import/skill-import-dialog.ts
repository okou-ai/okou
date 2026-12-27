import { resetSignal } from "../utils.ts";
/** The dialog retains one session across close/reopen for the same identity. */
import { command, computed, state } from "ccstate";
import { authenticatedSessionKey$ } from "../auth.ts";
import { rootVersion$ } from "../root-signal.ts";
import { reloadWorkflowData$ } from "../workflows-page/workflow-reload.ts";
import {
  createSkillImportSignals,
  type SkillImportProvider,
} from "./skill-import.ts";

function createSkillImportDialog() {
  const open$ = state(false);
  const provider$ = state<SkillImportProvider>("claudeCode");
  const promptShown$ = state(false);
  const signals$ = computed((get) => {
    const provider = get(provider$);
    return createSkillImportSignals({ provider });
  });
  const resetWatch$ = resetSignal();
  const startWatch$ = command(({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const owner = set(resetWatch$, signal);
    set(open$, true);
    owner.addEventListener(
      "abort",
      () => {
        set(open$, false);
      },
      { once: true },
    );
    return set(get(signals$).watch$, owner);
  });
  return {
    signals$,
    isOpen$: computed((get) => {
      return get(open$);
    }),
    provider$: computed((get) => {
      return get(provider$);
    }),
    promptShown$: computed((get) => {
      return get(promptShown$);
    }),
    open$: command(({ set }, signal: AbortSignal) => {
      set(promptShown$, false);
      return set(startWatch$, signal);
    }),
    close$: command(({ set }) => {
      set(resetWatch$);
      set(reloadWorkflowData$);
    }),
    selectProvider$: command(
      ({ get, set }, provider: SkillImportProvider, signal: AbortSignal) => {
        if (!get(open$) || get(provider$) === provider) {
          return Promise.resolve();
        }
        set(provider$, provider);
        return set(startWatch$, signal);
      },
    ),
    setPromptShown$: command(({ set }, shown: boolean) => {
      set(promptShown$, shown);
    }),
  };
}

const dialog$ = computed((get) => {
  get(authenticatedSessionKey$);
  get(rootVersion$);
  return createSkillImportDialog();
});

export const skillImportDialogOpen$ = computed((get) => {
  return get(get(dialog$).isOpen$);
});
export const skillImportDialogProvider$ = computed((get) => {
  return get(get(dialog$).provider$);
});
export const skillImportPromptShown$ = computed((get) => {
  return get(get(dialog$).promptShown$);
});
export const skillImportDialogSignals$ = computed((get) => {
  return get(get(dialog$).signals$);
});

export const openSkillImportDialog$ = command(
  ({ get, set }, signal: AbortSignal) => {
    return set(get(dialog$).open$, signal);
  },
);

export const closeSkillImportDialog$ = command(({ get, set }) => {
  set(get(dialog$).close$);
});

export const selectSkillImportProvider$ = command(
  ({ get, set }, provider: SkillImportProvider, signal: AbortSignal) => {
    return set(get(dialog$).selectProvider$, provider, signal);
  },
);

export const setSkillImportPromptShown$ = command(
  ({ get, set }, shown: boolean) => {
    set(get(dialog$).setPromptShown$, shown);
  },
);
